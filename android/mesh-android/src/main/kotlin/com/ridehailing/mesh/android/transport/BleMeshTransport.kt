package com.ridehailing.mesh.android.transport

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.Envelope
import com.ridehailing.mesh.protocol.Fragmenter
import com.ridehailing.mesh.protocol.ReassemblyResult
import com.ridehailing.mesh.protocol.Reassembler
import com.ridehailing.mesh.routing.NodeAddress
import com.ridehailing.mesh.transport.MeshTransport
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * M-4b (Stage 4 transport): the REAL-radio BLE transport implementing
 * [MeshTransport] - every DECISION lives in the pure policy classes (CI-pinned:
 * [BleDutyCyclePolicy], [GattMtu], [ReconnectBackoff], [ConnectionPool],
 * [PeerDirectory], [BleMeshIds]); this class is the Android glue that executes
 * them against BluetoothLeScanner / BluetoothLeAdvertiser / GATT.
 *
 * Link protocol (one layer, not two):
 *  - OUTGOING: Codec.encode(envelope) -> Fragmenter.split(msgId, bytes, usableMtu)
 *    -> ONE characteristic write per fragment (write-with-response = the ack a
 *    [MeshTransport.sendTo] hop needs).
 *  - INCOMING: per-peer [Reassembler] (mesh-core, DoS-capped) -> complete envelope
 *    bytes -> Codec.decode -> listener. Decode failures are dropped, never crash
 *    (Stage 1 validator rule).
 *
 * Identity honesty (hard rule): the transport NEVER derives identity from MACs or
 * ADV hints - they are routing hints ([PeerDirectory] KDoc). The `from` address on
 * a received envelope is the link-level hint; the stack dedups/relays on envelope
 * content (SeenCache msgId, signed origin) exactly like the bridge transport.
 *
 * Consent: [consentGranted] is a HARD precondition checked by [start] - the radio
 * never opens without the M-4a ConsentStore toggles (privacy-first by construction).
 *
 * Verification tier (honesty rule): JVM CI tests pin ALL decision classes; this
 * class compiles in the module and its on-device behavior is exercised by the
 * GATE 4 emulator cells (M-4d, over the bridge radio for determinism) and by the
 * Stage 6 physical plan (X-06: NOT claimed until real devices run it).
 */
class BleMeshTransport(
    private val context: Context,
    private val consentGranted: () -> Boolean,
    /** Self logical id (originId hex) for the ADV discovery hint (routing hint only). */
    private val selfId: String,
    private val ackTimeoutMs: Long = 5_000,
) : MeshTransport {

    private val listenerRef = AtomicReference<MeshTransport.Listener?>(null)
    private val started = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "ble-mesh-$selfId") }

    /** Pure decision state (all CI-tested classes). */
    private val peers = PeerDirectory()
    private val pool = ConnectionPool()
    private val backoffs = ConcurrentHashMap<String, ReconnectBackoff>()
    private val reassemblers = ConcurrentHashMap<String, Reassembler>()
    @Volatile var batteryPct: Int? = null
    @Volatile var charging: Boolean = false

    /** Android radio surfaces (null until start() and only when BT is on). */
    private var bluetoothManager: BluetoothManager? = null
    private var gattServer: BluetoothGattServer? = null
    private val serverLock = Any()
    private val links = ConcurrentHashMap<String, GattLink>() // key = MAC

    /** One open GATT client link to a peer MAC. */
    private inner class GattLink(
        val mac: String,
        val logical: String,
    ) {
        @Volatile var gatt: BluetoothGatt? = null
        @Volatile var usableMtu: Int = GattMtu.LEGACY_USABLE
        @Volatile var writeChar: BluetoothGattCharacteristic? = null
        @Volatile var ready: Boolean = false
        @Volatile var pendingLatch: CountDownLatch? = null
        val pendingOk = AtomicBoolean(false)
        val linkLock = Any()
    }

    // ---------------------------------------------------------------- start/stop

    override fun start(listener: MeshTransport.Listener) {
        check(!started.getAndSet(true)) { "BleMeshTransport already started" }
        listenerRef.set(listener)
        if (!consentGranted()) {
            // HARD privacy gate (M-4a ConsentStore): no consent, no radio. The app
            // surfaces the consent card; the transport stays a no-op object.
            started.set(false)
            return
        }
        executor.execute {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            bluetoothManager = manager
            val adapter = manager?.adapter
            if (adapter == null || !adapter.isEnabled) return@execute // honest idle: BT off
            openGattServer(manager)
            startAdvertising(adapter)
            startScanning(adapter)
        }
    }

    override fun stop() {
        if (!started.getAndSet(false)) return
        executor.execute {
            val adapter = bluetoothManager?.adapter
            try { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
            try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
            synchronized(serverLock) {
                try { gattServer?.clearServices(); gattServer?.close() } catch (_: Exception) {}
                gattServer = null
            }
            links.values.forEach { link ->
                try { link.gatt?.disconnect(); link.gatt?.close() } catch (_: Exception) {}
            }
            links.clear()
        }
        listenerRef.set(null)
    }

    // ------------------------------------------------------------------ outbound

    /**
     * Sends [envelope] once to EVERY live neighbor (per-neighbor transmission per
     * the [MeshTransport] contract). Fire-and-forget: broadcast has no ack; the
     * flood layer (mesh-core Flooder) handles retry/re-relay semantics upstream.
     */
    override fun broadcast(envelope: Envelope) {
        if (!started.get()) return
        executor.execute {
            val bytes = Codec.encode(envelope)
            val usable = currentUsable()
            val frags = Fragmenter.split(envelope.msgId, bytes, usable)
            for (logical in peers.allLogical()) {
                val link = peers.resolve(logical, System.currentTimeMillis()) ?: continue
                val gattLink = ensureLink(logical, link.mac) ?: continue
                queueWrite(gattLink, frags)
            }
        }
    }

    /**
     * One source-routed hop to [nextHop]. Blocks up to [ackTimeoutMs] per fragment
     * for the GATT write-with-response ack; true only when EVERY fragment acked
     * (the [MeshTransport] "hop was acked" contract). A link that is still
     * connecting returns false - the flood/retry layer upstream re-drives it.
     */
    override fun sendTo(nextHop: NodeAddress, envelope: Envelope): Boolean {
        if (!started.get()) return false
        val link = peers.resolve(nextHop.value, System.currentTimeMillis()) ?: return false
        val gattLink = links[link.mac]?.takeIf { it.ready } ?: ensureLink(nextHop.value, link.mac)?.takeIf { it.ready } ?: return false
        val bytes = Codec.encode(envelope)
        val frags = Fragmenter.split(envelope.msgId, bytes, gattLink.usableMtu)
        for (frag in frags) {
            if (!writeOneBlocking(gattLink, frag)) return false
        }
        return true
    }

    // ------------------------------------------------------------- link plumbing

    /** Queues fragments on the transport's serialized write pump (broadcast path). */
    private fun queueWrite(link: GattLink, frags: List<ByteArray>) {
        executor.execute {
            frags.forEach { frag -> writeOne(link, frag) }
        }
    }

    /** Non-acknowledged best-effort write (broadcast leg). */
    private fun writeOne(link: GattLink, frag: ByteArray) {
        val gatt = link.gatt ?: return
        val ch = link.writeChar ?: return
        synchronized(link.linkLock) {
            ch.value = frag
            try { gatt.writeCharacteristic(ch) } catch (_: Exception) {}
        }
    }

    /**
     * Blocking write-with-response (sendTo leg). The callback latch is registered
     * BEFORE the write so a fast ack can never be missed (the classic
     * write-then-subscribe race).
     */
    private fun writeOneBlocking(link: GattLink, frag: ByteArray): Boolean {
        val gatt = link.gatt ?: return false
        val ch = link.writeChar ?: return false
        val latch = CountDownLatch(1)
        synchronized(link.linkLock) {
            link.pendingOk.set(false)
            link.pendingLatch = latch
            ch.value = frag
            val accepted = try { gatt.writeCharacteristic(ch) } catch (_: Exception) { false }
            if (!accepted) {
                link.pendingLatch = null
                return false
            }
        }
        val acked = latch.await(ackTimeoutMs, TimeUnit.MILLISECONDS) && link.pendingOk.get()
        link.pendingLatch = null
        return acked
    }

    /**
     * Connect-or-reuse, bounded by [ConnectionPool]. Returns the link ONLY when it
     * is READY (MTU negotiated + characteristics discovered); a fresh connect
     * returns null and the link becomes usable for later calls once
     * [com.ridehailing.mesh.android.transport] callbacks mark it ready.
     */
    private fun ensureLink(logical: String, mac: String): GattLink? {
        links[mac]?.let { existing ->
            pool.touch(mac)
            return existing.takeIf { it.ready }
        }
        val backoff = backoffs.getOrPut(mac) { ReconnectBackoff() }
        if (backoff.isCoolingDown()) return null
        val manager = bluetoothManager ?: return null
        val adapter = manager.adapter ?: return null
        val eviction = pool.admit(mac)
        if (eviction != null) {
            links.remove(eviction.evictedPeer)?.let { dead ->
                try { dead.gatt?.disconnect(); dead.gatt?.close() } catch (_: Exception) {}
            }
        }
        val device = try { adapter.getRemoteDevice(mac) } catch (_: Exception) { null } ?: return null
        val link = GattLink(mac = mac, logical = logical)
        val gatt = try {
            device.connectGatt(context, false, clientCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: Exception) {
            pool.remove(mac)
            return null
        }
        link.gatt = gatt
        links[mac] = link
        return null // readiness arrives via onServicesDiscovered -> ready flag
    }

    private fun currentUsable(): Int =
        (links.values.maxOfOrNull { it.usableMtu } ?: GattMtu.LEGACY_USABLE).coerceAtLeast(GattMtu.LEGACY_USABLE)

    // ------------------------------------------------------------- GATT server

    private fun openGattServer(manager: BluetoothManager) {
        val server = try { manager.openGattServer(context, serverCallback) } catch (_: Exception) { null } ?: return
        val service = BluetoothGattService(BleMeshIds.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val write = BluetoothGattCharacteristic(
            BleMeshIds.CHAR_WRITE_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val notify = BluetoothGattCharacteristic(
            BleMeshIds.CHAR_NOTIFY_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )
        service.addCharacteristic(write)
        service.addCharacteristic(notify)
        server.addService(service)
        synchronized(serverLock) { gattServer = server }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice?,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (device == null || value == null) return
            if (responseNeeded) {
                try { gattServer?.sendResponse(device, requestId, 0, 0, null) } catch (_: Exception) {}
            }
            ingestInbound(mac = device.address, bytes = value)
        }
    }

    /** Fragment -> Reassembler -> Codec -> listener (shared by server writes + client notifies). */
    private fun ingestInbound(mac: String, bytes: ByteArray) {
        val listener = listenerRef.get() ?: return
        val logicalHint = peers.logicalForMac(mac) ?: "ble:$mac"
        val reassembler = reassemblers.getOrPut(mac) { Reassembler() }
        val originCapKey = mac.toByteArray(Charsets.UTF_8) // DoS-cap key ONLY, never identity
        val result = reassembler.add(originCapKey, bytes, System.currentTimeMillis())
        if (result is ReassemblyResult.Complete) {
            links[mac]?.let { pool.touch(it.mac) }
            when (val decoded = Codec.decode(result.payload)) {
                is DecodeResult.Ok -> listener.onEnvelopeReceived(decoded.envelope, NodeAddress(logicalHint))
                else -> Unit // malformed / unknown version: dropped, never crash
            }
        }
    }

    // ------------------------------------------------------------- GATT client

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            val link = gatt?.let { links[it.device.address] } ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                try { gatt.requestMtu(GattMtu.REQUESTED_MTU) } catch (_: Exception) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                // Advance the backoff ladder for this MAC (the pure policy decides
                // when a retry is even worth attempting).
                backoffs.getOrPut(link.mac) { ReconnectBackoff() }.nextDelayMs()
                link.ready = false
                links.remove(link.mac)
                pool.remove(link.mac)
                try { gatt.close() } catch (_: Exception) {}
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            val link = gatt?.let { links[it.device.address] } ?: return
            link.usableMtu = GattMtu.usable(if (status == 0) mtu else null)
            try { gatt.discoverServices() } catch (_: Exception) {}
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            val link = gatt?.let { links[it.device.address] } ?: return
            if (status != 0) return
            val service = gatt.getService(BleMeshIds.SERVICE_UUID) ?: return
            link.writeChar = service.getCharacteristic(BleMeshIds.CHAR_WRITE_UUID)
            val notify = service.getCharacteristic(BleMeshIds.CHAR_NOTIFY_UUID) ?: return
            try {
                gatt.setCharacteristicNotification(notify, true)
                val ccc = notify.getDescriptor(UUID_CCC)
                if (ccc != null) {
                    ccc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(ccc)
                }
            } catch (_: Exception) {}
            link.ready = true
            backoffs.getOrPut(link.mac) { ReconnectBackoff() }.reset()
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int) {
            val link = gatt?.let { links[it.device.address] } ?: return
            if (status == 0) link.pendingOk.set(true)
            link.pendingLatch?.countDown()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            val value = characteristic?.value ?: return
            val link = gatt?.let { links[it.device.address] } ?: return
            ingestInbound(mac = link.mac, bytes = value)
        }
    }

    // ------------------------------------------------------------ scan/advertise

    private fun startScanning(adapter: BluetoothAdapter) {
        val scanner = adapter.bluetoothLeScanner ?: return
        val mode = BleDutyCyclePolicy.mode(batteryPct, charging, activeConnections = pool.size())
        val settings = ScanSettings.Builder()
            .setScanMode(if (mode == BleDutyCyclePolicy.Mode.HIGH) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_LOW_POWER)
            .setLegacy(false)
            .build()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BleMeshIds.SERVICE_UUID)).build()
        try { scanner.startScan(listOf(filter), settings, scanCallback) } catch (_: Exception) {}
        // The window/interval pair rides M-4c's foreground-service scheduler, which
        // re-issues scans per duty cycle; v1 starts the radio in the selected mode.
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val mac = result?.device?.address ?: return
            val hint = BleMeshIds.parseAdvHint(result.scanRecord?.getManufacturerSpecificData(BleMeshIds.MANUFACTURER_ID))
            val logical = hint?.let { BleMeshIds.hex(it) } ?: "ble:$mac"
            peers.hear(logical = logical, mac = mac, rssiDbm = result.rssi, atMs = System.currentTimeMillis())
        }

        override fun onScanFailed(errorCode: Int) {
            // Honest idle: scanning failed (stack refuse / HW missing); the app
            // layer's health card shows OFFLINE_NO_PEERS via the diagnostics path.
        }
    }

    private fun startAdvertising(adapter: BluetoothAdapter) {
        val advertiser = adapter.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(BleMeshIds.SERVICE_UUID))
            .addManufacturerData(BleMeshIds.MANUFACTURER_ID, BleMeshIds.buildAdvHint(selfIdBytes()))
            .setIncludeDeviceName(false) // no device-name identity leak (privacy)
            .build()
        try { advertiser.startAdvertising(settings, data, advertiseCallback) } catch (_: Exception) {}
    }

    /** First 8 bytes of the self logical id (truncation is the discovery hint, not identity). */
    private fun selfIdBytes(): ByteArray {
        val raw = selfId.toByteArray(Charsets.UTF_8)
        return ByteArray(BleMeshIds.ORIGIN_HINT_LEN) { i -> raw.getOrElse(i) { 0 } }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            // Honest idle: advertise failed; the diagnostics path reports no peers.
        }
    }

    companion object {
        /** Client-side CCCD (0x2902) for the notify characteristic. */
        val UUID_CCC: java.util.UUID = java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
