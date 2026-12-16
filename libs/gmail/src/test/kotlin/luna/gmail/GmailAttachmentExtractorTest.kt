package luna.gmail

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class GmailAttachmentExtractorTest {
    private val extractor = GmailAttachmentExtractor()

    private lateinit var logAppender: ListAppender<ILoggingEvent>
    private lateinit var logger: Logger

    @BeforeEach
    fun attachLogAppender() {
        logger = LoggerFactory.getLogger(GmailAttachmentExtractor::class.java) as Logger
        logAppender = ListAppender()
        logAppender.start()
        logger.addAppender(logAppender)
    }

    @AfterEach
    fun detachLogAppender() {
        logger.detachAppender(logAppender)
        logAppender.stop()
    }

    @Test
    fun extractsTextAttachmentAsUtf8ByDefault() {
        val extraction =
            extractor.extract(
                metadata("att-1", "doc.txt", "text/plain", 5L),
                "Hello".toByteArray(StandardCharsets.UTF_8),
            )

        assertTrue(extraction.supported, "text/plain must be supported")
        assertEquals("Hello", extraction.text, "text attachment must decode as utf-8")
        assertFalse(extraction.truncated, "short text must not be truncated")
    }

    @Test
    fun normalizesMimeTypeCaseAndStripsCharsetParameter() {
        val extraction =
            extractor.extract(
                metadata("att-1", "data.CSV", "TEXT/CSV; charset=UTF-8", 4L),
                "a,b,c".toByteArray(StandardCharsets.UTF_8),
            )

        assertTrue(extraction.supported, "text/csv with parameters must be allowlisted")
        assertEquals("text/csv", extraction.mimeType, "mime type must be lowercased with parameters stripped")
        assertEquals("a,b,c", extraction.text, "csv text must decode")
    }

    @Test
    fun decodesTextWithDeclaredCharset() {
        val bytes = "café".toByteArray(Charsets.ISO_8859_1)
        val extraction =
            extractor.extract(
                metadata("att-1", "accented.txt", "text/plain; charset=iso-8859-1", bytes.size.toLong()),
                bytes,
            )

        assertEquals("café", extraction.text, "declared iso-8859-1 charset must be honored")
    }

    @Test
    fun allowsJsonXmlCsvAndCalendarMimeTypes() {
        listOf("application/json", "application/xml", "text/csv", "text/calendar").forEach { mime ->
            val extraction = extractor.extract(metadata("att", "file", mime, 4L), "{}".toByteArray())
            assertTrue(extraction.supported, "mime $mime must be allowlisted")
        }
    }

    @Test
    fun rejectsAttachmentWhenMetadataSizeExceeds5MbBeforeDecoding() {
        val tooLarge = metadata("att-1", "big.txt", "text/plain", MAX_ATTACHMENT_BYTES + 1L)

        val exception =
            assertThrows(GmailAttachmentTooLargeException::class.java) {
                extractor.extract(tooLarge, "small".toByteArray())
            }
        assertTrue(exception.message!!.contains("5 MB"), "rejection message must state the 5 MB cap")
        assertTrue(
            exception.message!!.contains("declares ${MAX_ATTACHMENT_BYTES + 1} bytes"),
            "rejection message must interpolate the exact declared byte count, got: ${exception.message}",
        )
    }

    @Test
    fun rejectsAttachmentWhenRawPayloadExceeds5Mb() {
        val oversizedPayload = ByteArray(MAX_ATTACHMENT_BYTES + 1) { 'x'.code.toByte() }

        assertThrows(GmailAttachmentTooLargeException::class.java) {
            extractor.extract(metadata("att-1", "big.txt", "text/plain", 10L), oversizedPayload)
        }
    }

    @Test
    fun returnsUnsupportedNoticeForBinaryMimeTypesWithoutDecoding() {
        listOf(
            "application/octet-stream",
            "image/png",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        ).forEach { mime ->
            val extraction = extractor.extract(metadata("att", "file.bin", mime, 12L), byteArrayOf(0, 1, 2, 3))
            assertFalse(extraction.supported, "mime $mime must not be decoded")
            assertNull(extraction.text, "unsupported attachment must not carry text")
            assertNotNull(extraction.notice, "unsupported attachment must carry a structured notice")
            assertTrue(extraction.notice!!.contains("Unsupported attachment format"), "notice must identify the format problem")
        }
    }

    @Test
    fun extractsTextFromRealPdfViaPdfbox() {
        val pdfBytes = pdfFixture("Hello PDF World")

        val extraction =
            extractor.extract(
                metadata("att-1", "doc.pdf", "application/pdf", pdfBytes.size.toLong()),
                pdfBytes,
            )

        assertTrue(extraction.supported, "application/pdf must be supported")
        assertNotNull(extraction.text, "pdf text extraction must produce text")
        assertTrue(extraction.text!!.contains("Hello PDF World"), "pdf text must contain the fixture text")
    }

    @Test
    fun degradesGracefullyOnCorruptedPdfWithDegradedWarning() {
        val corrupted = "this is definitely not a PDF file, just text".repeat(20).toByteArray()

        val extraction =
            extractor.extract(
                metadata("att-1", "broken.pdf", "application/pdf", corrupted.size.toLong()),
                corrupted,
            )

        assertFalse(extraction.supported, "corrupted pdf must degrade instead of throwing")
        assertNull(extraction.text, "corrupted pdf must not carry text")
        assertNotNull(extraction.notice, "corrupted pdf must carry a structured notice")
        assertTrue(extraction.notice!!.contains("PDF attachment could not be parsed"), "notice must explain the parse failure")
        val warnings = logAppender.list.filter { it.level == Level.WARN }
        assertTrue(
            warnings.any { it.formattedMessage.contains("status=DEGRADED") },
            "corrupted pdf must log a WARN containing status=DEGRADED",
        )
    }

    @Test
    fun capsExtractedTextAt12000Chars() {
        val extraction =
            extractor.extract(
                metadata("att-1", "long.txt", "text/plain", 15_000L),
                "z".repeat(15_000).toByteArray(),
            )

        assertNotNull(extraction.text, "capped text must be present")
        assertTrue(extraction.text!!.length <= MAX_EXTRACTED_CHARS, "text must be capped at $MAX_EXTRACTED_CHARS chars")
        assertTrue(extraction.truncated, "overlong text must set truncated")
        assertTrue(extraction.text!!.contains("extracted text truncated"), "truncation marker must be visible")
    }

    private fun metadata(
        id: String,
        filename: String,
        mimeType: String,
        sizeBytes: Long,
    ) = GmailAttachmentMetadata(id, filename, mimeType, sizeBytes)

    private fun pdfFixture(text: String): ByteArray {
        val document = PDDocument()
        try {
            val page = PDPage()
            document.addPage(page)
            val content = PDPageContentStream(document, page)
            content.beginText()
            content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
            content.newLineAtOffset(72f, 720f)
            content.showText(text)
            content.endText()
            content.close()
            val out = ByteArrayOutputStream()
            document.save(out)
            return out.toByteArray()
        } finally {
            document.close()
        }
    }
}
