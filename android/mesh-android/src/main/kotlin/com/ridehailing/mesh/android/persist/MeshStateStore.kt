package com.ridehailing.mesh.android.persist

/**
 * M-4c (Stage 4 persistence): file-backed state store with the IO injected as
 * plain lambdas so the whole behavior is JVM-testable (the M-4a ConsentStore
 * pattern). The Android side wires [com.ridehailing.mesh.android.persist.AndroidMeshFiles]
 * which implements ATOMIC writes (temp file + rename) so a process death
 * mid-write can never leave a half-snapshot behind - the previous file either
 * survives whole or not at all, and "not at all" means start fresh.
 */
class MeshStateStore(
    private val read: (String) -> ByteArray?,
    private val write: (String, ByteArray) -> Unit,
    private val delete: (String) -> Unit,
) {
    fun saveState(state: MeshPersistedState) {
        write(STATE_FILE, SnapshotCodec.encode(state))
    }

    /** Null = absent/corrupt/incompatible (caller starts fresh, never crashes). */
    fun loadState(): MeshPersistedState? = SnapshotCodec.decode(read(STATE_FILE))

    fun clearState() {
        delete(STATE_FILE)
    }

    fun saveWrappedSeed(wrapped: ByteArray) {
        write(SEED_FILE, wrapped)
    }

    fun loadWrappedSeed(): ByteArray? = read(SEED_FILE)

    fun clearSeed() {
        delete(SEED_FILE)
    }

    companion object {
        const val STATE_FILE = "mesh-state-v1.bin"
        const val SEED_FILE = "mesh-origin-seed.bin"
    }
}
