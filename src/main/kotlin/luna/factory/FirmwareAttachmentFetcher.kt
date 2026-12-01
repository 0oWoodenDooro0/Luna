package luna.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import luna.core.JsonLogger
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Duration

/** Injectable HTTP byte fetcher for Discord firmware attachments. */
fun interface FirmwareAttachmentFetcher {
    suspend fun fetch(
        url: String,
        maxBytes: Int,
    ): ByteArray
}

/** Default [FirmwareAttachmentFetcher] backed by `java.net.http.HttpClient`. */
class HttpClientFirmwareAttachmentFetcher(
    private val httpClient: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(15),
) : FirmwareAttachmentFetcher {
    override suspend fun fetch(
        url: String,
        maxBytes: Int,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            val request =
                HttpRequest
                    .newBuilder(URI.create(url))
                    .timeout(requestTimeout)
                    .GET()
                    .build()
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() !in 200..299) {
                throw IOException("Unexpected HTTP status ${response.statusCode()}")
            }
            response.body().use { input ->
                val limited = input.readNBytes(maxBytes + 1)
                if (limited.size > maxBytes) {
                    throw PayloadTooLargeException(maxBytes)
                }
                limited
            }
        }
}

internal class PayloadTooLargeException(
    val maxBytes: Int,
) : IOException("Payload exceeded $maxBytes bytes")

/** Metadata extracted from a Discord slash command attachment option. */
data class FirmwareAttachmentMeta(
    val filename: String,
    val contentType: String?,
    val sizeBytes: Int,
    val url: String,
)

/** Result of validating, downloading, and decoding a firmware attachment. */
sealed class FirmwareLoadResult {
    data class Success(
        val source: String,
    ) : FirmwareLoadResult()

    data class Failure(
        val userMessage: String,
    ) : FirmwareLoadResult()
}

/**
 * Validates Discord attachment extension/MIME/size, downloads bytes via [FirmwareAttachmentFetcher],
 * and decodes strict UTF-8 Lua firmware source.
 */
class FirmwareAttachmentLoader(
    private val fetcher: FirmwareAttachmentFetcher = HttpClientFirmwareAttachmentFetcher(),
) {
    suspend fun load(meta: FirmwareAttachmentMeta): FirmwareLoadResult {
        val validationError = validateMetadata(meta)
        if (validationError != null) {
            return FirmwareLoadResult.Failure(validationError)
        }

        val bytes =
            try {
                fetcher.fetch(meta.url, MAX_BYTES)
            } catch (_: PayloadTooLargeException) {
                JsonLogger.warn(
                    layer = "PLUGIN",
                    component = COMPONENT_NAME,
                    operation = "fetch_attachment",
                    data = mapOf("filename" to meta.filename, "maxBytes" to MAX_BYTES),
                    message = "Firmware attachment exceeded byte limit during download",
                )
                return FirmwareLoadResult.Failure("檔案大小超過 64 KB 上限（實際超過 $MAX_BYTES bytes）。")
            } catch (e: Exception) {
                JsonLogger.warn(
                    layer = "PLUGIN",
                    component = COMPONENT_NAME,
                    operation = "fetch_attachment",
                    data = mapOf("filename" to meta.filename, "error" to (e.message ?: e::class.simpleName)),
                    message = "Failed to download firmware attachment",
                )
                return FirmwareLoadResult.Failure("附件下載失敗：${e.message ?: "網路錯誤"}，請稍後再試。")
            }

        if (bytes.size > MAX_BYTES) {
            return FirmwareLoadResult.Failure("檔案大小超過 64 KB 上限（${bytes.size} / $MAX_BYTES bytes）。")
        }

        return decodeStrictUtf8(meta.filename, bytes)
    }

    internal fun validateMetadata(meta: FirmwareAttachmentMeta): String? {
        val ext = meta.filename.substringAfterLast('.', "").lowercase()
        if (ext !in ALLOWED_EXTENSIONS) {
            return "不支援的檔案格式 `.${ext.ifEmpty { "unknown" }}`，僅接受 `.lua` 或 `.txt` 檔案。"
        }

        val normalizedMime =
            meta.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }

        val mimeAllowed =
            when {
                normalizedMime == null -> ext == "lua"
                normalizedMime in ALLOWED_MIME_TYPES -> true
                else -> false
            }
        if (!mimeAllowed) {
            return "不支援的 MIME 類型 `${meta.contentType ?: "(absent)"}`，僅接受 `text/plain`、`text/x-lua`、`application/x-lua`（或無 MIME 的 `.lua` 檔）。"
        }

        if (meta.sizeBytes > MAX_BYTES) {
            return "檔案大小超過 64 KB 上限（${meta.sizeBytes} / $MAX_BYTES bytes）。"
        }

        return null
    }

    private fun decodeStrictUtf8(
        filename: String,
        bytes: ByteArray,
    ): FirmwareLoadResult {
        val decoder =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
            FirmwareLoadResult.Success(decoded)
        } catch (e: CharacterCodingException) {
            JsonLogger.warn(
                layer = "PLUGIN",
                component = COMPONENT_NAME,
                operation = "decode_utf8",
                data = mapOf("filename" to filename, "sizeBytes" to bytes.size, "error" to e.message),
                message = "Firmware attachment is not valid UTF-8",
            )
            FirmwareLoadResult.Failure("附件內容不是有效的 UTF-8 編碼，請以 UTF-8 儲存後重新上傳。")
        }
    }

    companion object {
        const val MAX_BYTES: Int = 64 * 1024
        private const val COMPONENT_NAME: String = "FirmwareAttachmentLoader"
        private val ALLOWED_EXTENSIONS: Set<String> = setOf("lua", "txt")
        private val ALLOWED_MIME_TYPES: Set<String> =
            setOf(
                "text/plain",
                "text/x-lua",
                "application/x-lua",
            )
    }
}
