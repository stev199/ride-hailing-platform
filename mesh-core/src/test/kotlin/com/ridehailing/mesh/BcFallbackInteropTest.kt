package com.ridehailing.mesh

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Security
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * r94 REGRESSION PIN (run 46795168703 'build_seal_failed'): BC's X25519
 * KeyFactory REJECTS XECPublicKeySpec (InvalidKeySpecException - proven by the
 * temporary probe that diagnosed it) but ACCEPTS the RFC 8410 X509EncodedKeySpec;
 * MeshCrypto.x25519PublicFromRaw/x25519PublicFromPrivate now build keys from the
 * SPKI directly (provider-agnostic), so the BC fallback path must stay able to
 * derive publics, agree, and seal/open interop with the JDK - exactly what the
 * on-device fallback does. Removed the probe-only XECPublicKeySpec attempt.
 */
class BcFallbackInteropTest {
    private fun bc(): BouncyCastleProvider {
        val p = BouncyCastleProvider()
        Security.addProvider(p)
        return p
    }

    private fun x25519Spki(raw: ByteArray): ByteArray {
        val x509 = ByteArray(12 + 32)
        x509[0] = 0x30; x509[1] = 0x2a.toByte(); x509[2] = 0x30; x509[3] = 0x05; x509[4] = 0x06; x509[5] = 0x03
        x509[6] = 0x2b.toByte(); x509[7] = 0x65; x509[8] = 0x6e.toByte() // 1.3.101.110 X25519
        x509[9] = 0x03; x509[10] = 0x21; x509[11] = 0x00
        raw.copyInto(x509, 12)
        return x509
    }

    @Test
    fun bcX25519AcceptsRfc8410Spki_agrees_sealsAndInteropsWithJdk() {
        val bc = bc()
        val raw32 = ByteArray(32) { (it + 1).toByte() }

        // 1. BC X25519 KeyFactory accepts the RFC 8410 SPKI and round-trips it exactly.
        val pub = KeyFactory.getInstance("X25519", bc).generatePublic(X509EncodedKeySpec(x25519Spki(raw32)))
        
        assertContentEquals(pub.encoded, x25519Spki(raw32))

        // 2. BC agreement with the X509-derived public.
        val kp = KeyPairGenerator.getInstance("X25519", bc).generateKeyPair()
        val ka = KeyAgreement.getInstance("X25519", bc)
        ka.init(kp.private); ka.doPhase(pub, true)
        

        // 3. The base point u=9 route x25519PublicFromPrivate needs.
        val baseRaw = ByteArray(32); baseRaw[0] = 9
        val base = KeyFactory.getInstance("X25519", bc).generatePublic(X509EncodedKeySpec(x25519Spki(baseRaw)))
        val ka3 = KeyAgreement.getInstance("X25519", bc)
        ka3.init(kp.private); ka3.doPhase(base, true)
        val u = ka3.generateSecret()
        

        // 4. BC ChaCha20-Poly1305 seal/open with IvParameterSpec(12B).
        val cipher = Cipher.getInstance("ChaCha20-Poly1305", bc)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(32), "ChaCha20"), IvParameterSpec(ByteArray(12)))
        val ct = cipher.doFinal(ByteArray(64))
        val cipher2 = Cipher.getInstance("ChaCha20-Poly1305", bc)
        cipher2.init(Cipher.DECRYPT_MODE, SecretKeySpec(ByteArray(32), "ChaCha20"), IvParameterSpec(ByteArray(12)))
        val pt = cipher2.doFinal(ct)
        

        // 5. The JDK opens a BC-sealed box (the backend topology).
        val cipherJ = Cipher.getInstance("ChaCha20-Poly1305")
        cipherJ.init(Cipher.DECRYPT_MODE, SecretKeySpec(ByteArray(32), "ChaCha20"), IvParameterSpec(ByteArray(12)))
        val ptJ = cipherJ.doFinal(ct)
        assertContentEquals(ByteArray(64), ptJ)
        
    }
}
