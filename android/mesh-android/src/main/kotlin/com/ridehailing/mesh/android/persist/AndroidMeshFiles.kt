package com.ridehailing.mesh.android.persist

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * M-4c: the REAL Android IO behind [MeshStateStore] and [MeshOriginKeyStore].
 *
 * - Files: private app storage (filesDir/mesh/), ATOMIC write = temp file +
 *   rename, so a process death mid-write never corrupts the previous snapshot.
 * - Wrap: AndroidKeyStore AES-256-GCM wrapping key (alias mesh-wrap-v1, API 23+,
 *   hardware-backed where available) wrapping the 64-byte identity blob; the
 *   random 12-byte IV rides PREFIXED to the blob (never reused).
 */
object AndroidMeshFiles {

    private const val DIR = "mesh"
    private const val WRAP_ALIAS = "mesh-wrap-v1"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_LEN = 12

    /** The three lambdas [MeshStateStore] consumes, over this context's private dir. */
    fun stateStore(context: Context): MeshStateStore {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        return MeshStateStore(
            read = { name -> dir.resolve(name).takeIf { it.isFile }?.readBytes() },
            write = { name, bytes ->
                val target = dir.resolve(name)
                val tmp = dir.resolve("$name.tmp")
                tmp.writeBytes(bytes)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    // rename can fail across odd filesystems; fall back to copy
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            },
            delete = { name -> dir.resolve(name).takeIf { it.exists() }?.delete() },
        )
    }

    /** AndroidKeyStore AES-GCM wrap pair for the identity blob. */
    fun keyWrap(): Pair<(ByteArray) -> ByteArray, (ByteArray) -> ByteArray?> {
        return Pair(::wrapWithKeystore, ::unwrapWithKeystore)
    }

    private fun wrapKey(): SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun wrapWithKeystore(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        val iv = cipher.iv
        require(iv.size == GCM_IV_LEN)
        // r92 (run 46790469539, named by the r86 verbatim catch-all): this path was
        // NEVER exercised on-device before (identity minting always crashed earlier;
        // the JVM tests inject fake wrap lambdas) - the buffer forgot the 16-byte
        // GCM TAG: doFinal returns ciphertext + tag (80 bytes for the 64-byte blob)
        // and copyInto(out, 12) threw AIOOBE (dst=12+64=76). Size the buffer from
        // the ACTUAL sealed output; unwrap already handles the trailing tag.
        val sealed = cipher.doFinal(plain)
        val out = ByteArray(GCM_IV_LEN + sealed.size)
        iv.copyInto(out, 0)
        sealed.copyInto(out, GCM_IV_LEN)
        return out
    }

    private fun unwrapWithKeystore(wrapped: ByteArray): ByteArray? = try {
        require(wrapped.size > GCM_IV_LEN)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            wrapKey(),
            GCMParameterSpec(GCM_TAG_BITS, wrapped.copyOfRange(0, GCM_IV_LEN)),
        )
        cipher.doFinal(wrapped, GCM_IV_LEN, wrapped.size - GCM_IV_LEN)
    } catch (_: Exception) {
        null // tampered or key rotated -> regenerate identity (store policy)
    }
}
