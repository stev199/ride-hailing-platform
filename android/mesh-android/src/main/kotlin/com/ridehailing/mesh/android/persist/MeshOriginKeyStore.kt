package com.ridehailing.mesh.android.persist

import com.ridehailing.mesh.crypto.MeshCrypto
import java.security.KeyPair

/**
 * M-4c (Stage 4 persistence): the origin identity survives process death - spec
 * Stage 4 lists "key material (Android Keystore)" among the persisted state.
 *
 * Design (recorded in DECISIONS as D79): mesh identity keys are Ed25519 via JDK
 * built-ins (D32), and AndroidKeyStore does NOT support Ed25519 key generation
 * below API 33 (and not reliably even there) - so the identity material is
 * stored encrypted-at-rest as ONE wrapped blob: [u8 32][seed][u8 32][pubRaw]
 * (the seed rebuilds the PRIVATE key via MeshCrypto.ed25519PrivateKeyFromSeed;
 * the raw public key rides alongside because the JDK cannot derive an Ed25519
 * public from a seed alone). The wrap/unwrap are INJECTED so the decision logic
 * is JVM-testable; AndroidMeshFiles supplies the real AndroidKeyStore AES-GCM
 * pair (API 23+ wrapping key, hardware-backed where available).
 *
 * Corruption policy: an unwrappable/missing/malformed blob REGENERATES the
 * identity. An originId change is honest routing churn (beacons re-announce,
 * paths rebuild in seconds) - strictly better than crashing or pretending the
 * old identity still belongs to this device.
 */
class MeshOriginKeyStore(
    private val store: MeshStateStore,
    private val wrap: (ByteArray) -> ByteArray,
    private val unwrap: (ByteArray) -> ByteArray?,
) {
    /** Loads or creates the identity. Deterministic across restarts when the blob survives. */
    fun ensureIdentity(): KeyPair {
        val restored = store.loadWrappedSeed()?.let { parse(it) }
        if (restored != null) return restored
        val keyPair = MeshCrypto.newIdentity()
        store.saveWrappedSeed(wrap(blobOf(keyPair)))
        return keyPair
    }

    fun forgetIdentity() {
        store.clearSeed()
    }

    /** True when the stored blob unwraps to a usable identity (diagnostics honesty). */
    fun hasIdentity(): Boolean {
        val blob = store.loadWrappedSeed() ?: return false
        return parse(blob) != null
    }

    private fun parse(wrapped: ByteArray): KeyPair? {
        return try {
            val seed = unwrap(wrapped) ?: return null
            if (seed.size != BLOB_LEN) return null
            val privateSeed = seed.copyOfRange(0, SEED_LEN)
            val pubRaw = seed.copyOfRange(SEED_LEN, SEED_LEN + PUB_LEN)
            KeyPair(MeshCrypto.ed25519PublicKeyFromRaw(pubRaw), MeshCrypto.ed25519PrivateKeyFromSeed(privateSeed))
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val SEED_LEN: Int = 32
        const val PUB_LEN: Int = 32
        const val BLOB_LEN: Int = SEED_LEN + PUB_LEN

        /**
         * Seed extraction mirrors MeshCrypto.ed25519PrivateKeyFromSeed's PKCS8
         * construction (seed rides at offset 16..48 of the 48-byte PKCS8 blob) -
         * the inverse of the documented encoding, pinned by round-trip test.
         */
        fun seedOf(keyPair: KeyPair): ByteArray {
            val pkcs8 = keyPair.private.encoded
                ?: throw IllegalStateException("Ed25519 private key not PKCS8-encoded")
            return pkcs8.copyOfRange(16, 16 + SEED_LEN)
        }

        /** Raw 32-byte Ed25519 public key from the X.509 SPKI encoding (12-byte prefix). */
        fun pubRawOf(keyPair: KeyPair): ByteArray {
            val spki = keyPair.public.encoded
                ?: throw IllegalStateException("Ed25519 public key not X.509-encoded")
            return spki.copyOfRange(12, 12 + PUB_LEN)
        }

        /** The persisted plaintext layout: [seed][pubRaw] (before wrapping). */
        fun blobOf(keyPair: KeyPair): ByteArray {
            val seed = seedOf(keyPair)
            val pub = pubRawOf(keyPair)
            val out = ByteArray(BLOB_LEN)
            seed.copyInto(out, 0)
            pub.copyInto(out, SEED_LEN)
            return out
        }
    }
}
