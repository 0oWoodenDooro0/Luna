package luna.gmail

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.GeneralSecurityException
import java.security.SecureRandom

class GmailTokenCipherTest {
    private val masterKey = "test-master-key-please-do-not-use-in-prod"
    private val cipher = GmailTokenCipher(masterKey)

    @Test
    fun `encrypts and decrypts a token round trip`() {
        val plaintext = "ya29.a0AcB5c-token-refresh-value"
        val payload = cipher.encrypt(plaintext)
        val decrypted = cipher.decrypt(payload)
        assertEquals(plaintext, decrypted, "Decrypted token must match the original plaintext")
    }

    @Test
    fun `produces versioned v1 payload format`() {
        val payload = cipher.encrypt("some-token")
        assertTrue(payload.startsWith("v1:"), "Cipher payload must carry the v1: version prefix, got '$payload'")
    }

    @Test
    fun `uses a fresh random IV so identical plaintexts produce different ciphertexts`() {
        val first = cipher.encrypt("same-token")
        val second = cipher.encrypt("same-token")
        assertNotEquals(first, second, "Each encryption must use a fresh random IV producing distinct ciphertext")
        assertEquals("same-token", cipher.decrypt(first), "First ciphertext must still decrypt correctly")
        assertEquals("same-token", cipher.decrypt(second), "Second ciphertext must still decrypt correctly")
    }

    @Test
    fun `rejects tampered ciphertext`() {
        val payload = cipher.encrypt("secret-token")
        val encoded = payload.removePrefix("v1:")
        val bytes =
            java.util.Base64
                .getDecoder()
                .decode(encoded)
        // Flip a bit in the ciphertext region (after the 12-byte IV)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        val tampered =
            "v1:" +
                java.util.Base64
                    .getEncoder()
                    .encodeToString(bytes)

        assertThrows(GeneralSecurityException::class.java) {
            cipher.decrypt(tampered)
        }
    }

    @Test
    fun `rejects truncated payload`() {
        val payload = cipher.encrypt("secret-token")
        val truncated = payload.substring(0, payload.length / 2)
        assertThrows(IllegalArgumentException::class.java) {
            cipher.decrypt(truncated)
        }
    }

    @Test
    fun `rejects malformed base64 payload`() {
        assertThrows(IllegalArgumentException::class.java) {
            cipher.decrypt("v1:!!!not-base64!!!")
        }
    }

    @Test
    fun `rejects payload without version prefix`() {
        assertThrows(IllegalArgumentException::class.java) {
            cipher.decrypt("no-prefix-payload")
        }
    }

    @Test
    fun `rejects decryption with a different key`() {
        val payload = cipher.encrypt("secret-token")
        val otherCipher = GmailTokenCipher("a-completely-different-master-key")
        assertThrows(GeneralSecurityException::class.java) {
            otherCipher.decrypt(payload)
        }
    }

    @Test
    fun `rejects blank master key at construction`() {
        assertThrows(IllegalArgumentException::class.java) {
            GmailTokenCipher("   ")
        }
    }

    @Test
    fun `accepts raw 32-byte base64 key without hashing`() {
        val random = SecureRandom()
        val keyBytes = ByteArray(32).also { random.nextBytes(it) }
        val base64Key =
            java.util.Base64
                .getEncoder()
                .encodeToString(keyBytes)
        val keyCipher = GmailTokenCipher(base64Key)
        val payload = keyCipher.encrypt("token-under-raw-key")
        assertEquals("token-under-raw-key", keyCipher.decrypt(payload), "Raw 32-byte Base64 key must round trip")
    }

    @Test
    fun `never leaks plaintext or key material in exception messages`() {
        val secretPlaintext = "super-secret-refresh-token-value"
        val payload = cipher.encrypt(secretPlaintext)
        val tampered = payload.dropLast(4) + "AAAA"

        val exception =
            assertThrows(GeneralSecurityException::class.java) {
                cipher.decrypt(tampered)
            }
        val message = exception.message.orEmpty()
        assertTrue(
            !message.contains(secretPlaintext),
            "Exception message must not leak plaintext token: '$message'",
        )
        assertTrue(
            !message.contains(masterKey),
            "Exception message must not leak the master key: '$message'",
        )
    }
}
