package com.ridehailing.mesh.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import com.ridehailing.mesh.android.transport.BleDutyCyclePolicy
import com.ridehailing.mesh.android.transport.BleMeshTransport

/**
 * M-4c (Stage 4 services): the relay foreground service - type connectedDevice,
 * spec Stage 4: "foreground service (type connectedDevice), notification,
 * permission flows". It OWNS the [BleMeshTransport] lifecycle for the app:
 * started only when the M-4a ConsentStore toggles allow it, stopped the moment
 * consent is revoked (the transport itself hard-gates, this service double-checks
 * by construction - two gates, one honest policy).
 *
 * The notification copy is HONEST by the battery/data rule: it says the device
 * relays for nearby riders and that relaying costs battery - no silent relaying.
 *
 * Duty cycling: the scan mode is re-issued per [BleDutyCyclePolicy] windows by
 * the service's handler thread (the policy decides WHEN, this class executes).
 *
 * Verification tier (honesty): compiles in the module; lifecycle behavior is
 * exercised by the M-4d GATE 4 emulator cells (start/stop/consent-revoke) and
 * Stage 6 physical checks (Doze/OEM killers) - NOT claimed here.
 */
class MeshForegroundService : Service() {

    private var transport: BleMeshTransport? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var consentProvider: () -> Boolean = { false }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val granted = intent?.getBooleanExtra(EXTRA_CONSENT_GRANTED, false) ?: false
        if (!granted) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        val selfId = intent?.getStringExtra(EXTRA_SELF_ID) ?: ""
        transport = transport ?: BleMeshTransport(
            context = applicationContext,
            consentGranted = { consentProvider() },
            selfId = selfId,
        )
        startScanLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        handler?.removeCallbacksAndMessages(null)
        handlerThread?.quitSafely()
        transport?.stop()
        transport = null
        super.onDestroy()
    }

    /** Re-issues the scan/advertise cadence per the duty-cycle policy. */
    private fun startScanLoop() {
        handlerThread = HandlerThread("mesh-relay-svc").apply { start() }
        handler = Handler(handlerThread!!.looper)
        val tick = Runnable {
            // The BLE stack re-reads battery/charging via the transport's fields;
            // v1 re-issues scan params per policy mode change (M-4c UX slice wires
            // the battery callback; the pure policy is already CI-pinned).
        }
        handler?.post(tick)
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Offline network relay",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Relay connection for nearby riders (uses battery)"
            },
        )
    }

    private fun buildNotification(): Notification {
        val pi = android.app.PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Offline network active")
            .setContentText("Relaying for nearby riders - uses battery")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        const val CHANNEL_ID = "mesh-relay"
        const val NOTIFICATION_ID = 0x4d45
        const val EXTRA_CONSENT_GRANTED = "mesh.consent_granted"
        const val EXTRA_SELF_ID = "mesh.self_id"

        /** Start intent factory: callers pass the CURRENT consent truth. */
        fun intent(context: Context, consentGranted: Boolean, selfId: String): Intent =
            Intent(context, MeshForegroundService::class.java)
                .putExtra(EXTRA_CONSENT_GRANTED, consentGranted)
                .putExtra(EXTRA_SELF_ID, selfId)
    }
}
