package luna.assistant.line

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Constant-time verifier for the LINE Messaging API `X-Line-Signature` webhook header.
 *
 * LINE signs each webhook request body with HMAC-SHA256 using the channel secret and sends the
 * digest Base64-encoded. Verification compares the decoded header against a locally computed
 * digest with [MessageDigest.isEqual] so comparison time never leaks signature bytes.
 */
class LineSignatureVerifier(
    private val channelSecret: String,
) {
    init {
        require(channelSecret.isNotBlank()) { "channelSecret must not be blank" }
    }

    /**
     * Returns `true` only when [signatureHeader] is a well-formed Base64 HMAC-SHA256 digest of
     * [rawBody] computed with the configured channel secret. Missing, blank, malformed Base64, or
     * mismatched signatures are all rejected as `false`.
     */
    fun isValid(
        rawBody: ByteArray,
        signatureHeader: String?,
    ): Boolean {
        val signature = signatureHeader?.trim().orEmpty()
        if (signature.isEmpty()) return false
        val providedDigest =
            runCatching { Base64.getDecoder().decode(signature) }.getOrNull() ?: return false
        val expectedDigest = computeDigest(rawBody)
        return MessageDigest.isEqual(expectedDigest, providedDigest)
    }

    private fun computeDigest(body: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(channelSecret.toByteArray(Charsets.UTF_8), HMAC_ALGORITHM))
        return mac.doFinal(body)
    }

    companion object {
        private const val HMAC_ALGORITHM = "HmacSHA256"
    }
}
