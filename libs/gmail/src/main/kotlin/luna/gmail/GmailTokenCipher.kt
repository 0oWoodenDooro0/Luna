package luna.gmail

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM AEAD cipher for encrypting per-owner Gmail OAuth tokens at rest.
 *
 * Uses a fresh random 12-byte IV per encryption and never includes plaintext or raw key material
 * in exception messages. Matches the security posture of the assistant MCP credential cipher.
 */
class GmailTokenCipher(
    masterKey: String,
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    private val secretKey: SecretKey = deriveKey(masterKey)

    /** Encrypts [plaintext] into a versioned `v1:<base64(iv + ciphertext + tag)>` payload. */
    fun encrypt(plaintext: String): String {
        val iv = ByteArray(IV_BYTES)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return VERSION_PREFIX + Base64.getEncoder().encodeToString(combined)
    }

    /** Decrypts and authenticates a [payload] produced by [encrypt]. */
    fun decrypt(payload: String): String {
        if (!payload.startsWith(VERSION_PREFIX)) {
            throw IllegalArgumentException("Unsupported encrypted token payload format")
        }
        val encoded = payload.removePrefix(VERSION_PREFIX)
        val combined =
            try {
                Base64.getDecoder().decode(encoded)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Malformed base64 encrypted token payload", e)
            }

        if (combined.size <= IV_BYTES + TAG_BYTES) {
            throw IllegalArgumentException("Encrypted token payload is truncated")
        }

        val iv = combined.copyOfRange(0, IV_BYTES)
        val ciphertext = combined.copyOfRange(IV_BYTES, combined.size)

        return try {
            val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            throw GeneralSecurityException("Failed to authenticate or decrypt Gmail token payload", e)
        }
    }

    companion object {
        private const val CIPHER_ALGORITHM = "AES/GCM/NoPadding"
        private const val KEY_ALGORITHM = "AES"
        private const val KEY_BYTES = 32
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8
        private const val VERSION_PREFIX = "v1:"

        private fun deriveKey(masterKey: String): SecretKey {
            val trimmed = masterKey.trim()
            require(trimmed.isNotEmpty()) { "masterKey must not be blank" }

            val decoded = runCatching { Base64.getDecoder().decode(trimmed) }.getOrNull()
            val keyBytes =
                if (decoded != null && decoded.size == KEY_BYTES) {
                    decoded
                } else {
                    MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
                }
            return SecretKeySpec(keyBytes, KEY_ALGORITHM)
        }
    }
}
