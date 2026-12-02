package com.ridehailing.mesh

import com.ridehailing.mesh.crypto.MeshCrypto
import java.security.KeyPairGenerator
import java.security.Security
import java.security.Signature
import javax.crypto.KeyAgreement
import org.bouncycastle.jce.provider.BouncyCastleProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * r89 (the run-46780479195 lesson): the API-34 google_apis EMULATOR's default
 * providers expose NO Ed25519 - 'NoSuchAlgorithmException: Ed25519 KeyPairGenerator
 * not available' (the gate5 cell named it via the r86 verbatim catch-all) - and
 * plausibly no X25519 either. MeshCrypto.ensurePlatformProviders therefore
 * registers BouncyCastle LAZILY on platforms whose probes fail (JVM hosts never
 * load it - every probe succeeds there).
 *
 * THE WIRE MUST STAY PROVIDER-AGNOSTIC: keys and signatures minted under BC must
 * verify under the host JDK's built-in provider and vice versa - that is exactly
 * the rider-app(BC) <-> backend(JDK) topology once the fallback engages. These
 * tests force BOTH providers explicitly (unlike CryptoTest, which rides the JDK
 * default) so the interop cannot silently rot.
 */
class MeshCryptoProviderInteropTest {

    private fun bc(): BouncyCastleProvider {
        val p = BouncyCastleProvider()
        Security.addProvider(p)
        return p
    }

    @Test
    fun ed25519_bcMintedIdentity_signsUnderBc_andVerifiesUnderJdk() {
        bc()
        val kp = KeyPairGenerator.getInstance("Ed25519", BouncyCastleProvider()).generateKeyPair()
        val content = "interop-ed25519-payload-1".toByteArray()

        val s = Signature.getInstance("Ed25519", BouncyCastleProvider())
        s.initSign(kp.private)
        s.update(content)
        val signature = s.sign()

        // The backend topology: JDK-default verify of a BC-signed origin signature.
        assertTrue(MeshCrypto.verify(kp.public, content, signature), "JDK verify must accept a BC signature")
        val jdk = Signature.getInstance("Ed25519")
        jdk.initVerify(kp.public)
        jdk.update(content)
        assertTrue(jdk.verify(signature), "JDK-default Signature must accept a BC signature")
    }

    @Test
    fun ed25519_bcMintedKey_survivesTheSeedRoundTrip_andResigns() {
        bc()
        val kp = KeyPairGenerator.getInstance("Ed25519", BouncyCastleProvider()).generateKeyPair()

        // MeshOriginKeyStore persists [seed][pubRaw] and rebuilds via these helpers -
        // the rebuilt (seed-derived) key must be the SAME key and verify BC signatures.
        val pkcs8 = kp.private.encoded
        assertNotNull(pkcs8)
        val seed = pkcs8.copyOfRange(16, 48)
        val rebuilt = MeshCrypto.ed25519PrivateKeyFromSeed(seed)
        val content = "interop-seed-round-trip".toByteArray()

        val s = Signature.getInstance("Ed25519", BouncyCastleProvider())
        s.initSign(rebuilt)
        s.update(content)
        assertTrue(MeshCrypto.verify(kp.public, content, s.sign()), "seed-rebuilt key must verify against the original public")
    }

    @Test
    fun x25519_bcAndJdkAgreements_deriveTheSameSecret() {
        bc()
        val a = KeyPairGenerator.getInstance("X25519", BouncyCastleProvider()).generateKeyPair()
        val b = MeshCrypto.newX25519KeyPair() // JDK default provider (host topology)

        val viaBc = KeyAgreement.getInstance("X25519", BouncyCastleProvider()).let {
            it.init(a.private); it.doPhase(b.public, true); it.generateSecret()
        }
        val viaJdk = MeshCrypto.x25519(b.private, a.public)
        assertContentEquals(viaBc, viaJdk, "X25519 shared secret must be provider-agnostic")
    }

    @Test
    fun sealedBox_jdkSeal_opensUnderBcMintedRecipient() {
        bc()
        val recipient = KeyPairGenerator.getInstance("X25519", BouncyCastleProvider()).generateKeyPair()
        val plaintext = "sealed-box-interop-plaintext".toByteArray()

        // seal() rides the host-JDK primitives; the recipient key is BC-minted.
        val sealed = MeshCrypto.seal(recipient.public, plaintext)
        assertEquals(32 + 12 + plaintext.size + 16, sealed.size)
        val opened = MeshCrypto.open(recipient.private, MeshCrypto.x25519PublicFromRaw(MeshCrypto.rawX25519(recipient.public)), sealed)
        assertNotNull(opened, "BC-minted recipient must open a JDK-sealed box")
        assertContentEquals(plaintext, opened)
    }
}
