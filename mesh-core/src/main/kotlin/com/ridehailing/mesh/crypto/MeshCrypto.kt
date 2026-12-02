package com.ridehailing.mesh.crypto

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Provider
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.jce.provider.BouncyCastleProvider

/**
 * Stage 1 crypto on pure JDK 17 primitives - with ONE LAZY FALLBACK PROVIDER:
 * identity: Ed25519 signing (origin signatures; signature covers immutable header + payload)
 *  - E2E confidentiality: X25519 ECDH + HKDF-SHA256 + ChaCha20-Poly1305 sealed-box style
 *  - rotating originId: truncated HMAC(deviceSecret, epoch) (default rotation 15 min, admin-config)
 *  - per-hop MAC: HMAC-SHA256(linkKey, hopSection)
 *
 * RFC known-answer tests pin Ed25519 (RFC 8032 test 1) and ChaCha20-Poly1305 (RFC 8439 2.8.2).
 * Decision T-2 (Tink vs libsodium) resolved to JDK built-ins for mesh-core; AMENDED r89 (the
 * run-46780479195 lesson): the API-34 google_apis EMULATOR's default providers expose NO
 * Ed25519 ('NoSuchAlgorithmException: Ed25519 KeyPairGenerator not available' - the gate5
 * cell named it via the r86 verbatim catch-all) and plausibly no X25519 either - the JVM
 * proofs never saw it because the host JDK 17 has every primitive built in. [fallbackProvider]
 * registers BouncyCastle ONCE when a platform probe fails; BC's Ed25519/X25519/ChaCha20-Poly1305
 * are the standard wire formats (RFC 8032/7748/8439), so the host-JDK backend verifies
 * unchanged - the cross-provider interop is pinned by MeshCryptoProviderInteropTest.
 * JVM hosts never load BC (every probe succeeds there); Android loads it lazily on first use.
 */
object MeshCrypto {
    private val ed25519Oid = byteArrayOf(0x2b.toByte(), 0x65, 0x70)
    private val x25519Oid = byteArrayOf(0x2b.toByte(), 0x65, 0x6e.toByte())
    private val random = SecureRandom()

    @Volatile
    private var probed = false

    @Volatile
    private var resolvedProvider: Provider? = null

    /**
     * r89b provider fallback - PROBE THE EXACT PRIMITIVES MESHCRYPTO USES and,
     * when any is missing, use BouncyCastle EXPLICITLY for every one of them.
     *
     * The r89a probe (Signature-only) had a hole the run-46787829356 verdict
     * exposed: the API-34 google_apis emulator's AndroidKeystore workaround
     * provider ANSWERS Signature("Ed25519") (for keystore-held keys only) so
     * the probe passed, BC never registered, and KeyPairGenerator("Ed25519")
     * still threw NoSuchAlgorithmException on-device. Probing every primitive
     * closes that hole; EXPLICIT BC selection (getInstance(alg, bc)) bypasses
     * the keystore-workaround shadowing entirely - the workaround provider
     * would otherwise win the provider search and refuse raw non-keystore keys
     * at initSign. JVM hosts probe-clean everywhere and keep the defaults.
     *
     * Residual honesty note: a platform pairing a general Ed25519 KPG with a
     * keystore-ONLY Signature impl (probe passes, shadowed default) would
     * still fail at initSign - no known Android image has that shape.
     */
    private fun fallbackProvider(): Provider? {
        if (probed) return resolvedProvider
        synchronized(this) {
            if (probed) return resolvedProvider
            val complete = runCatching { KeyPairGenerator.getInstance("Ed25519") }.isSuccess &&
                runCatching { Signature.getInstance("Ed25519") }.isSuccess &&
                runCatching { KeyFactory.getInstance("Ed25519") }.isSuccess &&
                runCatching { KeyPairGenerator.getInstance("X25519") }.isSuccess &&
                runCatching { KeyFactory.getInstance("X25519") }.isSuccess &&
                runCatching { KeyAgreement.getInstance("X25519") }.isSuccess &&
                runCatching { Cipher.getInstance("ChaCha20-Poly1305") }.isSuccess
            resolvedProvider = if (complete) null else {
                val bc = BouncyCastleProvider()
                Security.addProvider(bc)
                bc
            }
            probed = true
            return resolvedProvider
        }
    }

    /** BC-explicit when the fallback engaged, platform default otherwise. */
    private fun kpgEd25519(): KeyPairGenerator = fallbackProvider()
        ?.let { KeyPairGenerator.getInstance("Ed25519", it) }
        ?: KeyPairGenerator.getInstance("Ed25519")

    private fun sigEd25519(): Signature = fallbackProvider()
        ?.let { Signature.getInstance("Ed25519", it) }
        ?: Signature.getInstance("Ed25519")

    private fun kfEd25519(): KeyFactory = fallbackProvider()
        ?.let { KeyFactory.getInstance("Ed25519", it) }
        ?: KeyFactory.getInstance("Ed25519")

    private fun kpgX25519(): KeyPairGenerator = fallbackProvider()
        ?.let { KeyPairGenerator.getInstance("X25519", it) }
        ?: KeyPairGenerator.getInstance("X25519")

    private fun kfX25519(): KeyFactory = fallbackProvider()
        ?.let { KeyFactory.getInstance("X25519", it) }
        ?: KeyFactory.getInstance("X25519")

    private fun kaX25519(): KeyAgreement = fallbackProvider()
        ?.let { KeyAgreement.getInstance("X25519", it) }
        ?: KeyAgreement.getInstance("X25519")

    private fun chacha(): Cipher = fallbackProvider()
        ?.let { Cipher.getInstance("ChaCha20-Poly1305", it) }
        ?: Cipher.getInstance("ChaCha20-Poly1305")

    // ---------- Ed25519 identity ----------

    fun newIdentity(): KeyPair = kpgEd25519().generateKeyPair()

    fun sign(privateKey: PrivateKey, content: ByteArray): ByteArray {
        val s = sigEd25519()
        s.initSign(privateKey)
        s.update(content)
        return s.sign()
    }

    fun verify(publicKey: PublicKey, content: ByteArray, signature: ByteArray): Boolean = try {
        val s = sigEd25519()
        s.initVerify(publicKey)
        s.update(content)
        s.verify(signature)
    } catch (_: Exception) {
        false
    }

    /** Raw 32-byte seed -> PrivateKey (PKCS8-wrapped). */
    fun ed25519PrivateKeyFromSeed(seed: ByteArray): PrivateKey {
        require(seed.size == 32)
        val pkcs8 = ByteArray(16 + 32)
        pkcs8[0] = 0x30; pkcs8[1] = 0x2e.toByte(); pkcs8[2] = 0x02; pkcs8[3] = 0x01; pkcs8[4] = 0x00
        pkcs8[5] = 0x30; pkcs8[6] = 0x05; pkcs8[7] = 0x06; pkcs8[8] = 0x03
        ed25519Oid.copyInto(pkcs8, 9)
        pkcs8[12] = 0x04; pkcs8[13] = 0x22; pkcs8[14] = 0x04; pkcs8[15] = 0x20
        seed.copyInto(pkcs8, 16)
        return kfEd25519().generatePrivate(PKCS8EncodedKeySpec(pkcs8))
    }

    /** Raw 32-byte public key -> PublicKey (X509-wrapped). */
    fun ed25519PublicKeyFromRaw(raw: ByteArray): PublicKey {
        require(raw.size == 32)
        val x509 = ByteArray(12 + 32)
        x509[0] = 0x30; x509[1] = 0x2a.toByte(); x509[2] = 0x30; x509[3] = 0x05; x509[4] = 0x06; x509[5] = 0x03
        ed25519Oid.copyInto(x509, 6)
        x509[9] = 0x03; x509[10] = 0x21; x509[11] = 0x00
        raw.copyInto(x509, 12)
        return kfEd25519().generatePublic(X509EncodedKeySpec(x509))
    }

    // ---------- X25519 + ChaCha20-Poly1305 sealed box ----------

    fun newX25519KeyPair(): KeyPair = kpgX25519().generateKeyPair()

    /** RFC 8410 SPKI for an X25519 raw 32-byte little-endian u coordinate. */
    private fun x25519Spki(raw: ByteArray): ByteArray {
        require(raw.size == 32)
        val x509 = ByteArray(12 + 32)
        x509[0] = 0x30; x509[1] = 0x2a.toByte(); x509[2] = 0x30; x509[3] = 0x05; x509[4] = 0x06; x509[5] = 0x03
        x25519Oid.copyInto(x509, 6)
        x509[9] = 0x03; x509[10] = 0x21; x509[11] = 0x00
        raw.copyInto(x509, 12)
        return x509
    }

    /**
     * r94 (run 46795168703 'build_seal_failed', root-caused ON THE JVM by the
     * BcFallbackInteropTest probe): BC's X25519 KeyFactory REJECTS XECPublicKeySpec
     * (InvalidKeySpecException) - the fallback path must construct keys from the
     * RFC 8410 X509 encoding, which BOTH the JDK and BC accept (the probe proved
     * the encoded form round-trips exactly). The raw wire form rides at offset 12.
     */
    fun x25519PublicFromRaw(raw: ByteArray): PublicKey {
        return kfX25519().generatePublic(X509EncodedKeySpec(x25519Spki(raw)))
    }

    fun x25519PublicFromPrivate(privateKey: PrivateKey): PublicKey {
        // The X25519 base point u = 9 (little-endian raw: 09 00 .. 00).
        val baseRaw = ByteArray(32).also { it[0] = 9 }
        val base = kfX25519().generatePublic(X509EncodedKeySpec(x25519Spki(baseRaw)))
        val u = x25519(privateKey, base)
        // generateSecret() returns the raw 32-byte LITTLE-ENDIAN wire form - exactly
        // what the SPKI carries (the old BigInteger(1, u.reversed()) route fed the
        // XEC spec; the wire bytes are unchanged).
        return kfX25519().generatePublic(X509EncodedKeySpec(x25519Spki(u)))
    }

    fun x25519(privateKey: PrivateKey, peerPublic: PublicKey): ByteArray {
        val ka = kaX25519()
        ka.init(privateKey); ka.doPhase(peerPublic, true)
        return ka.generateSecret()
    }

    /**
     * Sealed-box: [ephemeralPubRaw 32B][nonce 12B][ciphertext+tag 16B]. Sender key material
     * binds via HKDF salt = ephemeralPub || recipientPub; sender authenticity rides on originSig.
     */
    fun seal(recipientPublic: PublicKey, plaintext: ByteArray, rng: SecureRandom = random): ByteArray {
        val eph = newX25519KeyPair()
        val shared = x25519(eph.private, recipientPublic)
        val ephRaw = rawX25519(eph.public)
        val recipientRaw = rawX25519(recipientPublic)
        val okm = hkdfSha256(shared, salt = ephRaw + recipientRaw, info = "mesh-e2e-v1".toByteArray(), length = 44)
        val key = okm.copyOfRange(0, 32)
        val nonce = okm.copyOfRange(32, 44)
        val cipher = chacha()
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        val ct = cipher.doFinal(plaintext)
        val out = ByteArray(32 + 12 + ct.size)
        ephRaw.copyInto(out, 0)
        nonce.copyInto(out, 32)
        ct.copyInto(out, 44)
        return out
    }

    fun open(recipientPrivate: PrivateKey, senderPublic: PublicKey, sealed: ByteArray): ByteArray? = try {
        require(sealed.size > 44)
        val ephRaw = sealed.copyOfRange(0, 32)
        val nonce = sealed.copyOfRange(32, 44)
        val ct = sealed.copyOfRange(44, sealed.size)
        val ephPub = x25519PublicFromRaw(ephRaw)
        val shared = x25519(recipientPrivate, ephPub)
        // salt must match seal(): ephemeralPub || recipientPub (recipient pub derived from own private)
        val recipientRaw = rawX25519(x25519PublicFromPrivate(recipientPrivate))
        val okm = hkdfSha256(shared, salt = ephRaw + recipientRaw, info = "mesh-e2e-v1".toByteArray(), length = 44)
        val cipher = chacha()
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(okm.copyOfRange(0, 32), "ChaCha20"), IvParameterSpec(nonce))
        cipher.doFinal(ct)
    } catch (_: Exception) {
        null
    }

    fun rawX25519(publicKey: PublicKey): ByteArray {
        // r93: same provider-agnostic treatment as rawEd25519 - the RFC 8410 SPKI
        // (44B, raw little-endian u at offset 12) is identical for JDK and BC keys;
        // BC's X25519 keys need not implement the JDK XECPublicKey interface.
        val spki = publicKey.encoded
        if (spki != null && spki.size == 44) return spki.copyOfRange(12, 44)
        // XECPublicKey.getU() -> unsigned big-endian magnitude; wire format is 32B little-endian
        val u = (publicKey as java.security.interfaces.XECPublicKey).u
        val bytes = u.toByteArray()
        val trimmed = if (bytes.size > 32 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        val out = ByteArray(32)
        val rev = trimmed.reversedArray()
        rev.copyInto(out, 32 - rev.size)
        return out
    }

    /** Raw 32-byte little-endian Y (sign bit in MSB) encoding of an Ed25519 public key. */
    fun rawEd25519(publicKey: PublicKey): ByteArray {
        // r93 (run 46792479673, named by the r86 verbatim catch-all): BC-minted keys
        // (BCEdDSAPublicKey) do NOT implement the JDK EdECPublicKey interface - the
        // cast threw ClassCastException once the BC fallback engaged on-device. The
        // RFC 8410 SPKI encoding is IDENTICAL for JDK and BC keys (44 bytes, the raw
        // wire form rides at offset 12) - use it first, keep the point path for
        // providers whose encoded form is absent (keystore-held keys).
        val spki = publicKey.encoded
        if (spki != null && spki.size == 44) return spki.copyOfRange(12, 44)
        val point = (publicKey as java.security.interfaces.EdECPublicKey).point
        val y = point.y.toByteArray()
        val trimmed = if (y.size > 32 && y[0] == 0.toByte()) y.copyOfRange(1, y.size) else y
        val out = ByteArray(32)
        trimmed.reversedArray().copyInto(out, 32 - trimmed.size)
        out[31] = ((out[31].toInt() and 0x7F) or (if (point.isXOdd) 0x80 else 0)).toByte()
        return out
    }

    // ---------- originId rotation + hop MAC ----------

    fun rotatingOriginId(deviceSecret: ByteArray, epoch: Int): ByteArray =
        hmacSha256(deviceSecret, ("mesh-origin-id|$epoch").toByteArray()).copyOfRange(0, 8)

    fun hopMac(linkKey: ByteArray, hopSection: ByteArray): ByteArray =
        hmacSha256(linkKey, hopSection).copyOfRange(0, 16)

    // ---------- primitives ----------

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter.toByte()))
            val n = minOf(32, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
}
