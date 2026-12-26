package dev.eclipse.ssh.ssh

import com.google.common.truth.Truth.assertThat
import org.apache.sshd.client.ClientBuilder
import org.apache.sshd.common.kex.BuiltinDHFactories
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.signers.MLDSASigner
import org.junit.Test
import java.security.SecureRandom

/** The hybrid names [withPostQuantumHybridsFirst] moves to the front of the proposal. */
private val POST_QUANTUM_NAMES =
    setOf(
        "sntrup761x25519-sha512",
        "sntrup761x25519-sha512@openssh.com",
        "mlkem768x25519-sha256",
        "mlkem768nistp256-sha256",
        "mlkem1024nistp384-sha384",
    )

/**
 * The post-quantum half of the key exchange story, pinned at the level it can actually regress.
 *
 * [SshConnectionManager] leads its key-exchange proposal with the NIST-standardised hybrids
 * (`mlkem768x25519-sha256` and friends) — but only when the runtime underneath can do the
 * algorithms they are built from, because each entry filters through `OptionalFeature.isSupported`
 * and an unsupported hybrid drops out of the proposal silently. That makes the failure mode of a
 * regressed dependency exactly the wrong shape: nothing throws, the app still connects, and the
 * session quietly negotiates classical cryptography while believing it is offering better. A
 * connection that succeeds proves nothing about the PQC ordering; only these tests do.
 *
 * So this file asserts the two ends the ordering stands on, on the classpath the app actually
 * ships with:
 *
 *  - the SSH-level names resolve to supported factories — [the hybrids are offered], which is
 *    what lets [SshConnectionManager] put them first, and the [round-trip below] is what keeps the
 *    library's claim honest;
 *  - the NIST algorithms themselves round-trip through the bundled Bouncy Castle: ML-KEM-768
 *    (FIPS 203) encapsulates and decapsulates to the same secret, and ML-DSA-65 (FIPS 204) signs
 *    and verifies. These run the primitive directly rather than through SSHD so a signature
 *    regression in either layer — BC mis-citing its own capability, or MINA's `isSupported`
 *    disagreeing with the code it gates — fails here with the layer named in the failure.
 *
 * The app installs the bundled full Bouncy Castle over the platform's stripped copy before any
 * of SSHD's static initializers run (see `EclipseApp.replacePlatformBouncyCastle`), so what these
 * tests exercise on the JVM classpath is the same implementation the device session uses.
 */
class PqcReadinessTest {
    @Test
    fun `the ML-KEM hybrid key exchanges are supported and therefore offered first`() {
        // The two hybrids the app leads with. If either stops resolving to supported here, the app
        // has silently fallen back to classical-only key exchange on every host, which is exactly
        // the regression this file exists to fail the build for.
        assertThat(BuiltinDHFactories.mlkem768x25519.isSupported()).isTrue()
        assertThat(BuiltinDHFactories.mlkem768nistp256.isSupported()).isTrue()
        assertThat(BuiltinDHFactories.mlkem1024nistp384.isSupported()).isTrue()
        assertThat(BuiltinDHFactories.sntrup761x25519.isSupported()).isTrue()
    }

    @Test
    fun `a default client proposes the post-quantum hybrids ahead of the classical exchanges`() {
        // The ordering rule in withPostQuantumHybridsFirst, applied to a real client's own factory
        // list — the same list SshConnectionManager re-orders before any session exists. A hybrid
        // must come out ahead of curve25519, and a classical entry must not have been dropped or
        // duplicated by the reordering: the client's order is the preference order, so this is
        // what decides which algorithm a PQC-capable server actually negotiates.
        val factories = ClientBuilder.setUpDefaultKeyExchanges(true)
        val ordered = withPostQuantumHybridsFirst(factories)

        assertThat(ordered).hasSize(factories.size)
        assertThat(ordered).containsExactlyElementsIn(factories)
        val hybridNames = ordered.takeWhile { it.name in POST_QUANTUM_NAMES }
        assertThat(hybridNames).isNotEmpty()
        assertThat(ordered.indexOfFirst { it.name == "mlkem768x25519-sha256" })
            .isLessThan(ordered.indexOfFirst { it.name == "curve25519-sha256" })
    }

    @Test
    fun `ML-KEM-768 encapsulation and decapsulation round-trip to the same secret`() {
        // FIPS 203 (ML-KEM-768) through the bundled Bouncy Castle: the party holding the private
        // key must recover exactly the secret the encapsulating party derived from the public one,
        // because that equality is the entire contract of a KEM - and of the SSH key exchange built
        // on it, where the shared secret feeds the session key derivation.
        val random = SecureRandom()
        val keyPairGenerator = MLKEMKeyPairGenerator()
        keyPairGenerator.init(MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_768))
        val keyPair: AsymmetricCipherKeyPair = keyPairGenerator.generateKeyPair()

        val encapsulated =
            MLKEMGenerator(random)
                .generateEncapsulated(keyPair.public)
        val secret = encapsulated.secret
        val ciphertext = encapsulated.encapsulation

        val recovered = MLKEMExtractor(keyPair.private as MLKEMPrivateKeyParameters).extractSecret(ciphertext)
        assertThat(recovered).isEqualTo(secret)
    }

    @Test
    fun `ML-DSA-65 signs a message that its public key then verifies`() {
        // FIPS 204 (ML-DSA-65) through the bundled Bouncy Castle. This is the layer a *host key*
        // algorithm would be built on when SSHD grows one, and it is exercised here for the same
        // reason as ML-KEM above: the primitive, not the plumbing, is what cannot be allowed to
        // regress unnoticed. A tampered message must fail verification, or the test proves only
        // that two errors can cancel.
        val random = SecureRandom()
        val keyPairGenerator = MLDSAKeyPairGenerator()
        keyPairGenerator.init(MLDSAKeyGenerationParameters(random, MLDSAParameters.ml_dsa_65))
        val keyPair: AsymmetricCipherKeyPair = keyPairGenerator.generateKeyPair()

        val signer = MLDSASigner()
        signer.init(true, keyPair.private)
        val message = "eclipse-pqc-readiness".toByteArray()
        signer.update(message, 0, message.size)
        val signature = signer.generateSignature()

        val verifier = MLDSASigner()
        verifier.init(false, keyPair.public)
        verifier.update(message, 0, message.size)
        assertThat(verifier.verifySignature(signature)).isTrue()

        val broken = signature.copyOf(signature.size)
        broken[broken.size - 1] = (broken.last().toInt() xor 0x01).toByte()
        val rejecting = MLDSASigner()
        rejecting.init(false, keyPair.public)
        rejecting.update(message, 0, message.size)
        assertThat(rejecting.verifySignature(broken)).isFalse()
    }
}
