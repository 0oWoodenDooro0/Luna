package luna.assistant.line

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LineSignatureVerifierTest {
    private val secret = "test-channel-secret"
    private val verifier = LineSignatureVerifier(secret)

    @Test
    fun `valid base64 HMAC SHA256 signature is accepted`() {
        // Known-answer vector produced independently via openssl dgst -sha256 -hmac.
        val body = "hello=line webhook".toByteArray(Charsets.UTF_8)
        val signature = "kZvJ/CSrNNECJMf65IC1uCl0j/PRKAdspWh1eIBN+AI="
        assertTrue(
            verifier.isValid(body, signature),
            "Verifier must accept the canonical Base64 HMAC-SHA256 signature for the body",
        )
    }

    @Test
    fun `signature computed with the same secret matches for arbitrary bodies`() {
        val body = """{"events":[{"type":"message"}]}""".toByteArray(Charsets.UTF_8)
        val signature = hmacBase64(secret, body)
        assertTrue(
            verifier.isValid(body, signature),
            "Verifier must accept a correctly computed HMAC-SHA256 signature",
        )
    }

    @Test
    fun `missing blank and malformed signatures are rejected`() {
        val body = "payload".toByteArray(Charsets.UTF_8)
        assertFalse(verifier.isValid(body, null), "Missing signature header must be rejected")
        assertFalse(verifier.isValid(body, ""), "Empty signature must be rejected")
        assertFalse(verifier.isValid(body, "   "), "Blank signature must be rejected")
        assertFalse(
            verifier.isValid(body, "not*valid*base64!!"),
            "Malformed Base64 signature must be rejected without throwing",
        )
    }

    @Test
    fun `signature computed with wrong secret or tampered body is rejected`() {
        val body = "payload".toByteArray(Charsets.UTF_8)
        val wrongSecretSignature = hmacBase64("wrong-channel-secret", body)
        assertFalse(
            verifier.isValid(body, wrongSecretSignature),
            "Signature from a different channel secret must be rejected",
        )

        val tamperedBody = "payload-tampered".toByteArray(Charsets.UTF_8)
        val validSignature = hmacBase64(secret, body)
        assertFalse(
            verifier.isValid(tamperedBody, validSignature),
            "Signature over a different body must be rejected",
        )
    }

    @Test
    fun `well formed base64 of wrong length is rejected as mismatch`() {
        val body = "payload".toByteArray(Charsets.UTF_8)
        val shortSignature = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        assertFalse(
            verifier.isValid(body, shortSignature),
            "Base64 signature that does not match the HMAC digest length must be rejected",
        )
    }

    @Test
    fun `blank channel secret fails fast at construction`() {
        assertThrows<IllegalArgumentException>(
            "Blank channel secret must be rejected at construction",
        ) {
            LineSignatureVerifier("  ")
        }
    }

    private fun hmacBase64(
        secret: String,
        body: ByteArray,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(body))
    }
}
