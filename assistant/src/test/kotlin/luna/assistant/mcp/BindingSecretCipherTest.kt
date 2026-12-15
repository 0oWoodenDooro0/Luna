package luna.assistant.mcp

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.GeneralSecurityException
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class BindingSecretCipherTest {
    private val rawMasterKey = "0123456789abcdef0123456789abcdef"

    @Test
    fun `encrypt and decrypt round-trip preserves utf8 payload with random iv`() {
        val cipher = BindingSecretCipher(rawMasterKey)
        val plaintext = """{"authType":"bearer","bearerToken":"super-secret-token-漢字-🔐"}"""

        val first = cipher.encrypt(plaintext)
        val second = cipher.encrypt(plaintext)

        assertNotEquals(first, second, "Each encryption must use a fresh random IV")
        assertFalse(first.contains("super-secret-token"), "Ciphertext must not contain plaintext")
        assertEquals(plaintext, cipher.decrypt(first), "Decryption of first ciphertext must match plaintext")
        assertEquals(plaintext, cipher.decrypt(second), "Decryption of second ciphertext must match plaintext")
    }

    @Test
    fun `supports base64 32-byte master key`() {
        val keyBytes = ByteArray(32) { (it + 1).toByte() }
        val base64Key = Base64.getEncoder().encodeToString(keyBytes)
        val cipher = BindingSecretCipher(base64Key)

        val encrypted = cipher.encrypt("client-secret-value")
        assertEquals("client-secret-value", cipher.decrypt(encrypted), "Base64 32-byte key must round-trip")
    }

    @Test
    fun `decrypt rejects tampered ciphertext, wrong key, and malformed format without leaking secrets`() {
        val cipher = BindingSecretCipher(rawMasterKey)
        val otherCipher = BindingSecretCipher("abcdef0123456789abcdef0123456789")
        val secret = "my-sensitive-oauth-secret"
        val encrypted = cipher.encrypt(secret)

        // Tamper with a byte in the Base64 payload
        val rawPayload = encrypted.removePrefix("v1:")
        val decoded = Base64.getDecoder().decode(rawPayload)
        decoded[decoded.lastIndex] = (decoded[decoded.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = "v1:" + Base64.getEncoder().encodeToString(decoded)

        val tamperEx =
            assertThrows<GeneralSecurityException> {
                cipher.decrypt(tampered)
            }
        assertFalse(
            tamperEx.message.orEmpty().contains(secret),
            "Exception message must never leak plaintext secret",
        )

        assertThrows<GeneralSecurityException> {
            otherCipher.decrypt(encrypted)
        }

        val malformedEx =
            assertThrows<IllegalArgumentException> {
                cipher.decrypt("not-a-valid-payload")
            }
        assertTrue(
            malformedEx.message.orEmpty().isNotBlank(),
            "Malformed payload rejection should include a diagnostic reason",
        )
    }
}
