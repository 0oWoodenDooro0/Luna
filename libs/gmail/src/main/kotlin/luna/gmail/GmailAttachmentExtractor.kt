package luna.gmail

import kotlinx.coroutines.CancellationException
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.slf4j.LoggerFactory
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/** Maximum raw attachment size accepted for text extraction (5 MB), enforced before download/decode. */
const val MAX_ATTACHMENT_BYTES = 5 * 1024 * 1024

/** Maximum extracted attachment text length, in characters. */
const val MAX_EXTRACTED_CHARS = 12_000

private const val PDF_MIME = "application/pdf"
private const val ATTACHMENT_TRUNCATION_MARKER = "\n[... extracted text truncated at 12000 characters ...]"
private const val MAX_ATTACHMENT_MB = MAX_ATTACHMENT_BYTES / (1024 * 1024)

/**
 * Extracts readable text from allowlisted Gmail attachments with bounded memory and bounded output.
 *
 * The MIME allowlist covers the `text` MIME family, `application/json`, `application/xml`, and
 * `application/pdf`; anything else gets a structured `supported = false` notice without decoding.
 * PDF text is extracted with PDFBox 3; a corrupt PDF degrades to a notice plus a WARN log
 * (`status=DEGRADED`) instead of failing the call. Extracted text is capped at 12,000 characters.
 */
class GmailAttachmentExtractor {
    private val logger = LoggerFactory.getLogger(GmailAttachmentExtractor::class.java)

    /** Reports whether the attachment's declared MIME type is on the text-extraction allowlist. */
    fun isSupportedMimeType(mimeType: String?): Boolean = isSupportedNormalizedMimeType(normalizeMimeType(mimeType))

    /**
     * Builds the structured unsupported-format result for [metadata] without downloading or
     * decoding any bytes. The declared MIME type is not echoed into the notice because it is
     * sender-controlled; the untrusted-content rendering carries it inside the delimiter fence.
     */
    fun unsupportedResult(metadata: GmailAttachmentMetadata): GmailAttachmentExtraction {
        val normalizedMime = normalizeMimeType(metadata.mimeType)
        return GmailAttachmentExtraction(
            attachmentId = metadata.attachmentId,
            filename = metadata.filename,
            mimeType = normalizedMime,
            sizeBytes = metadata.sizeBytes,
            supported = false,
            notice = "Unsupported attachment format; binary content was not decoded. Download it from Gmail directly.",
        )
    }

    /** Extracts text from [rawBytes] for the given attachment metadata, enforcing the 5 MB cap first. */
    fun extract(
        metadata: GmailAttachmentMetadata,
        rawBytes: ByteArray,
    ): GmailAttachmentExtraction {
        if (metadata.sizeBytes > MAX_ATTACHMENT_BYTES) {
            throw GmailAttachmentTooLargeException(
                "Attachment '${metadata.filename}' declares ${metadata.sizeBytes} bytes, exceeding the " +
                    "$MAX_ATTACHMENT_MB MB cap; refusing to download or decode it",
            )
        }
        if (rawBytes.size > MAX_ATTACHMENT_BYTES) {
            throw GmailAttachmentTooLargeException(
                "Attachment '${metadata.filename}' payload is ${rawBytes.size} bytes, exceeding the " +
                    "$MAX_ATTACHMENT_MB MB cap; refusing to decode it",
            )
        }
        val normalizedMime = normalizeMimeType(metadata.mimeType)
        if (!isSupportedNormalizedMimeType(normalizedMime)) {
            return unsupportedResult(metadata)
        }
        return if (normalizedMime == PDF_MIME) extractPdf(metadata, rawBytes, normalizedMime) else extractText(metadata, rawBytes)
    }

    private fun extractText(
        metadata: GmailAttachmentMetadata,
        rawBytes: ByteArray,
    ): GmailAttachmentExtraction {
        val charset = charsetFromMimeParameter(metadata.mimeType) ?: StandardCharsets.UTF_8
        val (capped, truncated) = capExtractedText(String(rawBytes, charset))
        return GmailAttachmentExtraction(
            attachmentId = metadata.attachmentId,
            filename = metadata.filename,
            mimeType = normalizeMimeType(metadata.mimeType),
            sizeBytes = metadata.sizeBytes,
            supported = true,
            truncated = truncated,
            text = capped,
        )
    }

    private fun extractPdf(
        metadata: GmailAttachmentMetadata,
        rawBytes: ByteArray,
        normalizedMime: String,
    ): GmailAttachmentExtraction =
        try {
            Loader.loadPDF(rawBytes).use { document ->
                val text = PDFTextStripper().getText(document)
                val (capped, truncated) = capExtractedText(text)
                GmailAttachmentExtraction(
                    attachmentId = metadata.attachmentId,
                    filename = metadata.filename,
                    mimeType = normalizedMime,
                    sizeBytes = metadata.sizeBytes,
                    supported = true,
                    truncated = truncated,
                    text = capped,
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            logger.warn(
                "Gmail PDF attachment extraction failed status=DEGRADED attachmentId={} filename={} cause={}",
                metadata.attachmentId,
                metadata.filename,
                exception.message,
                exception,
            )
            GmailAttachmentExtraction(
                attachmentId = metadata.attachmentId,
                filename = metadata.filename,
                mimeType = normalizedMime,
                sizeBytes = metadata.sizeBytes,
                supported = false,
                notice =
                    "PDF attachment could not be parsed (malformed or corrupted file); no text was extracted: " +
                        (exception.message ?: exception.javaClass.simpleName),
            )
        }

    private fun capExtractedText(text: String): Pair<String, Boolean> {
        if (text.length <= MAX_EXTRACTED_CHARS) return text to false
        val keep = MAX_EXTRACTED_CHARS - ATTACHMENT_TRUNCATION_MARKER.length
        return text.take(keep) + ATTACHMENT_TRUNCATION_MARKER to true
    }

    private fun charsetFromMimeParameter(mimeType: String?): Charset? {
        if (mimeType == null || !mimeType.contains(';')) return null
        val charsetName =
            mimeType
                .substringAfter(';')
                .split(';')
                .firstOrNull { it.trim().lowercase().startsWith("charset=") }
                ?.substringAfter('=')
                ?.trim()
                ?.trim('"')
                ?: return null
        return try {
            Charset.forName(charsetName)
        } catch (exception: IllegalArgumentException) {
            null
        }
    }

    private fun isSupportedNormalizedMimeType(normalizedMime: String): Boolean =
        normalizedMime.startsWith("text/") ||
            normalizedMime == "application/json" ||
            normalizedMime == "application/xml" ||
            normalizedMime == PDF_MIME
}

/** Lowercases a MIME type and strips any `; parameter` suffix. */
internal fun normalizeMimeType(mimeType: String?): String =
    mimeType
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase()
        .orEmpty()
