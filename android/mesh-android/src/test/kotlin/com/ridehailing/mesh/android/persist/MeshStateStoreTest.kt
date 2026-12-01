package com.ridehailing.mesh.android.persist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M-4c: process-death survival - the store + origin identity behave exactly as
 * the spec's persistence clause requires, with corruption regenerating (never
 * crashing) and identity STABLE across restarts when the blob survives.
 */
class MeshStateStoreTest {

    /** In-memory "disk" the store's injected lambdas ride - the Android side swaps in real files. */
    private class Disk {
        val files = HashMap<String, ByteArray>()
    }

    private fun store(disk: Disk) = MeshStateStore(
        read = { name -> disk.files[name] },
        write = { name, bytes -> disk.files[name] = bytes }, // atomic write is the ANDROID impl's concern
        delete = { name -> disk.files.remove(name) },
    )

    private fun xorWrap(): Pair<(ByteArray) -> ByteArray, (ByteArray) -> ByteArray?> {
        val key = 0x5A
        return Pair(
            { plain -> plain.map { (it.toInt() xor key).toByte() }.toByteArray() },
            { wrapped -> wrapped.map { (it.toInt() xor key).toByte() }.toByteArray() },
        )
    }

    @Test
    fun `state survives a restart - save then load on a fresh store instance`() {
        val disk = Disk()
        val state = MeshPersistedState(
            seenKeys = listOf(PersistedSeenKey(ByteArray(8) { 1 }, ByteArray(16) { 2 }, 5L)),
            routes = emptyList(),
            queued = listOf(PersistedQueued("q", ByteArray(32) { 3 }, "nh", 6L, 4L)),
        )
        store(disk).saveState(state)
        val restored = store(disk).loadState() // NEW instance = process restart
        assertNotNull(restored)
        assertEquals(1, restored!!.queued.size)
        assertEquals("q", restored.queued[0].id)
    }

    @Test
    fun `corrupt state file loads as null - start fresh, never crash`() {
        val disk = Disk()
        disk.files[MeshStateStore.STATE_FILE] = ByteArray(50) { 0x11 }
        assertNull(store(disk).loadState())
    }

    @Test
    fun `clear removes the state file`() {
        val disk = Disk()
        val s = store(disk)
        s.saveState(MeshPersistedState.empty())
        assertNotNull(disk.files[MeshStateStore.STATE_FILE])
        s.clearState()
        assertNull(disk.files[MeshStateStore.STATE_FILE])
    }

    @Test
    fun `origin identity is STABLE across restarts`() {
        val disk = Disk()
        val (wrap, unwrap) = xorWrap()
        val first = MeshOriginKeyStore(store(disk), wrap, unwrap).ensureIdentity()
        // simulate process death: brand-new store + key store instances, same disk
        val second = MeshOriginKeyStore(store(disk), wrap, unwrap).ensureIdentity()
        assertTrue(first.public.encoded.contentEquals(second.public.encoded))
        assertTrue(first.private.encoded.contentEquals(second.private.encoded))
        assertTrue(MeshOriginKeyStore(store(disk), wrap, unwrap).hasIdentity())
    }

    @Test
    fun `a corrupted identity blob REGENERATES - new identity, no crash`() {
        val disk = Disk()
        val (wrap, _) = xorWrap()
        val first = MeshOriginKeyStore(store(disk), wrap, unwrap = { null }).ensureIdentity()
        // unwrap now ALWAYS fails (key rotated/tampered) -> regeneration
        val second = MeshOriginKeyStore(store(disk), wrap, unwrap = { null }).ensureIdentity()
        assertTrue(!first.public.encoded.contentEquals(second.public.encoded))
    }

    @Test
    fun `a malformed identity blob length is rejected`() {
        val disk = Disk()
        val (wrap, unwrap) = xorWrap()
        disk.files[MeshStateStore.SEED_FILE] = wrap(ByteArray(13)) // wrong blob length
        val identity = MeshOriginKeyStore(store(disk), wrap, unwrap).ensureIdentity()
        // regenerates into a valid identity
        assertEquals(MeshOriginKeyStore.BLOB_LEN, MeshOriginKeyStore.seedOf(identity).size + 32)
    }

    @Test
    fun `seed and pub extraction match the MeshCrypto encodings`() {
        val kp = com.ridehailing.mesh.crypto.MeshCrypto.newIdentity()
        val seed = MeshOriginKeyStore.seedOf(kp)
        val pub = MeshOriginKeyStore.pubRawOf(kp)
        assertEquals(32, seed.size)
        assertEquals(32, pub.size)
        // the extracted seed rebuilds the SAME private key
        val rebuilt = com.ridehailing.mesh.crypto.MeshCrypto.ed25519PrivateKeyFromSeed(seed)
        assertTrue(kp.private.encoded.contentEquals(rebuilt.encoded))
        // the extracted raw public verifies a signature made by the private key
        val sig = com.ridehailing.mesh.crypto.MeshCrypto.sign(kp.private, ByteArray(32) { 1 })
        assertTrue(com.ridehailing.mesh.crypto.MeshCrypto.verify(com.ridehailing.mesh.crypto.MeshCrypto.ed25519PublicKeyFromRaw(pub), ByteArray(32) { 1 }, sig))
    }

    @Test
    fun `forget wipes the seed file`() {
        val disk = Disk()
        val (wrap, unwrap) = xorWrap()
        val ks = MeshOriginKeyStore(store(disk), wrap, unwrap)
        ks.ensureIdentity()
        assertTrue(disk.files.containsKey(MeshStateStore.SEED_FILE))
        ks.forgetIdentity()
        assertTrue(!disk.files.containsKey(MeshStateStore.SEED_FILE))
    }
}
