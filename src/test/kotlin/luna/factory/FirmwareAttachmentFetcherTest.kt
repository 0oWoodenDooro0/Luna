package luna.factory

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FirmwareAttachmentFetcherTest {
    @Test
    fun `accepts valid lua attachment with absent contentType and valid UTF-8`() =
        runTest {
            val fetcher =
                FirmwareAttachmentFetcher { _, _ ->
                    "rover.nav.setThrottle(1.0)\n".toByteArray(Charsets.UTF_8)
                }
            val loader = FirmwareAttachmentLoader(fetcher)

            val result =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "rover.lua",
                        contentType = null,
                        sizeBytes = 27,
                        url = "https://cdn.discordapp.com/attachments/1/2/rover.lua",
                    ),
                )

            val ok = assertIs<FirmwareLoadResult.Success>(result, "Expected .lua attachment without MIME to succeed")
            assertEquals("rover.nav.setThrottle(1.0)\n", ok.source)
        }

    @Test
    fun `accepts txt attachment with text plain charset utf-8 MIME`() =
        runTest {
            val fetcher =
                FirmwareAttachmentFetcher { _, _ ->
                    "-- solar\nsolar.panel.setAngle(90)".toByteArray(Charsets.UTF_8)
                }
            val loader = FirmwareAttachmentLoader(fetcher)

            val result =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "solar.txt",
                        contentType = "text/plain; charset=utf-8",
                        sizeBytes = 33,
                        url = "https://cdn.discordapp.com/attachments/1/2/solar.txt",
                    ),
                )

            val ok = assertIs<FirmwareLoadResult.Success>(result, "Expected .txt with text/plain MIME to succeed")
            assertTrue(ok.source.contains("solar.panel.setAngle(90)"), "Loaded source should match UTF-8 payload")
        }

    @Test
    fun `rejects oversized attachment over 64 KB before downloading`() =
        runTest {
            var fetched = false
            val fetcher =
                FirmwareAttachmentFetcher { _, _ ->
                    fetched = true
                    ByteArray(0)
                }
            val loader = FirmwareAttachmentLoader(fetcher)

            val result =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "huge.lua",
                        contentType = "text/x-lua",
                        sizeBytes = FirmwareAttachmentLoader.MAX_BYTES + 1,
                        url = "https://cdn.discordapp.com/attachments/1/2/huge.lua",
                    ),
                )

            val err = assertIs<FirmwareLoadResult.Failure>(result, "Oversized attachment must be rejected")
            assertTrue(!fetched, "Fetcher must not download oversized attachments")
            assertTrue(err.userMessage.contains("64 KB"), "Error should mention 64 KB limit")
        }

    @Test
    fun `rejects disallowed file extensions and spoofed MIME types`() =
        runTest {
            val fetcher = FirmwareAttachmentFetcher { _, _ -> ByteArray(0) }
            val loader = FirmwareAttachmentLoader(fetcher)

            val badExt =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "malware.exe",
                        contentType = "text/plain",
                        sizeBytes = 100,
                        url = "https://cdn.discordapp.com/attachments/1/2/malware.exe",
                    ),
                )
            assertIs<FirmwareLoadResult.Failure>(badExt, "Disallowed extension .exe must be rejected")

            val badMime =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "script.lua",
                        contentType = "application/octet-stream",
                        sizeBytes = 100,
                        url = "https://cdn.discordapp.com/attachments/1/2/script.lua",
                    ),
                )
            assertIs<FirmwareLoadResult.Failure>(badMime, "Disallowed MIME application/octet-stream must be rejected")

            val txtNoMime =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "notes.txt",
                        contentType = null,
                        sizeBytes = 100,
                        url = "https://cdn.discordapp.com/attachments/1/2/notes.txt",
                    ),
                )
            assertIs<FirmwareLoadResult.Failure>(txtNoMime, ".txt without MIME must be rejected")
        }

    @Test
    fun `rejects invalid UTF-8 byte sequence strictly`() =
        runTest {
            val invalidUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte())
            val fetcher = FirmwareAttachmentFetcher { _, _ -> invalidUtf8 }
            val loader = FirmwareAttachmentLoader(fetcher)

            val result =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "broken.lua",
                        contentType = "text/x-lua",
                        sizeBytes = invalidUtf8.size,
                        url = "https://cdn.discordapp.com/attachments/1/2/broken.lua",
                    ),
                )

            val err = assertIs<FirmwareLoadResult.Failure>(result, "Invalid UTF-8 bytes must be rejected")
            assertTrue(err.userMessage.contains("UTF-8"), "Error should mention UTF-8 decoding")
        }

    @Test
    fun `returns failure on download exception without throwing`() =
        runTest {
            val fetcher = FirmwareAttachmentFetcher { _, _ -> throw IOException("timeout") }
            val loader = FirmwareAttachmentLoader(fetcher)

            val result =
                loader.load(
                    FirmwareAttachmentMeta(
                        filename = "rover.lua",
                        contentType = "text/plain",
                        sizeBytes = 10,
                        url = "https://cdn.discordapp.com/attachments/1/2/rover.lua",
                    ),
                )

            val err = assertIs<FirmwareLoadResult.Failure>(result, "Download IO failure should return Failure")
            assertTrue(err.userMessage.contains("下載失敗"), "Error should report download failure")
        }
}
