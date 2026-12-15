package luna.assistant

import luna.assistant.line.LineMessageChunker
import luna.assistant.mcp.BindingSecretCipher
import luna.assistant.mcp.McpUrlValidationResult
import luna.assistant.mcp.McpUrlValidator
import luna.assistant.memory.ContextAssembler
import luna.assistant.memory.ContextAssemblyInput
import luna.assistant.memory.ConversationRecord
import luna.assistant.memory.MessageRole
import luna.assistant.memory.TokenCalibration
import luna.assistant.memory.TokenEstimator
import org.junit.jupiter.api.Test
import java.net.InetAddress
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Property-based invariant tests (`sampled` certainty level, deterministic seeds) covering the
 * High-Risk pure seams of the Personal Assistant:
 * 1. `ContextAssembler` token-budget upper bound across calibrated & uncalibrated ratios
 * 2. `BindingSecretCipher` AEAD round-trip, IV uniqueness, and tamper rejection
 * 3. `McpUrlValidator` SSRF IP/scheme/userinfo rejection vs trusted host allowlist
 * 4. `LineMessageChunker` chunk length, batch cap, and content preservation
 */
class AssistantSecurityAndBudgetPropertyTest {
    @Test
    fun `property - ContextAssembler never exceeds totalInputBudget across randomized calibration ratios and oversized inputs`() {
        val rng = Random(seed = 20261215)
        val ratios = listOf(0.5, 1.0, 1.5, 2.0, 3.0)
        repeat(200) { iteration ->
            val budget = rng.nextInt(50, 6_000)
            val ratio = ratios[rng.nextInt(ratios.size)]
            val calibration =
                TokenCalibration().apply {
                    record(estimatedTokens = 100, actualPromptTokens = (100 * ratio).toInt().coerceAtLeast(1))
                }
            val assembler = ContextAssembler(totalInputBudget = budget, tokenCalibration = calibration)

            val system = randomMixedText(rng, rng.nextInt(0, 1_500))
            val memory = randomMixedText(rng, rng.nextInt(0, 2_500))
            val summary = randomMixedText(rng, rng.nextInt(0, 2_500))
            val historyCount = rng.nextInt(0, 12)
            val history =
                (1..historyCount).map { idx ->
                    val content = randomMixedText(rng, rng.nextInt(1, 600))
                    val hasImage = rng.nextInt(6) == 0
                    val calibratedTokens = if (rng.nextBoolean()) rng.nextInt(1, 400) else null
                    ConversationRecord(
                        id = idx.toLong(),
                        role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                        content = content,
                        toolTrace = null,
                        hasImage = hasImage,
                        estimatedTokens = TokenEstimator.estimateTurn(content, if (hasImage) 1 else 0),
                        calibratedTokens = calibratedTokens,
                        summarized = false,
                        sessionId = "sess-prop",
                        createdAt = idx * 1_000L,
                    )
                }
            val currentContent = randomMixedText(rng, rng.nextInt(1, 2_000))
            val currentHasImage = rng.nextInt(4) == 0
            val currentTurn =
                ConversationRecord(
                    id = 999L,
                    role = MessageRole.USER,
                    content = currentContent,
                    toolTrace = null,
                    hasImage = currentHasImage,
                    estimatedTokens = TokenEstimator.estimateTurn(currentContent, if (currentHasImage) 1 else 0),
                    calibratedTokens = null,
                    summarized = false,
                    sessionId = "sess-prop",
                    createdAt = 999_000L,
                )

            val assembled =
                assembler.assemble(
                    ContextAssemblyInput(
                        systemInstruction = system,
                        memoryBlock = memory,
                        summaryBlock = summary,
                        recentTurns = history,
                        currentTurn = currentTurn,
                    ),
                )

            assertTrue(
                assembled.estimatedInputTokens <= budget,
                "Iteration $iteration (budget=$budget, ratio=$ratio): estimatedInputTokens " +
                    "${assembled.estimatedInputTokens} exceeded budget $budget",
            )
            assertTrue(
                assembled.workingWindowTokens <= assembled.workingWindowBudget,
                "Iteration $iteration (budget=$budget, ratio=$ratio): workingWindowTokens " +
                    "${assembled.workingWindowTokens} exceeded workingWindowBudget ${assembled.workingWindowBudget}",
            )
            assertEquals(
                assembled.estimatedInputTokens - assembled.workingWindowTokens,
                budget - assembled.workingWindowBudget,
                "Iteration $iteration: reserved + workingWindowBudget must partition totalInputBudget",
            )
        }
    }

    @Test
    fun `property - BindingSecretCipher round-trips with unique IVs and rejects bit-flipped ciphertexts`() {
        val rng = Random(seed = 20261216)
        repeat(100) { iteration ->
            val masterKey = randomAscii(rng, rng.nextInt(32, 64))
            val cipher = BindingSecretCipher(masterKey)
            val plaintext = randomMixedText(rng, rng.nextInt(1, 512))

            val encrypted1 = cipher.encrypt(plaintext)
            val encrypted2 = cipher.encrypt(plaintext)

            assertNotEquals(
                encrypted1,
                encrypted2,
                "Iteration $iteration: two encryptions of identical plaintext must use distinct random IVs",
            )
            assertEquals(
                plaintext,
                cipher.decrypt(encrypted1),
                "Iteration $iteration: decrypt must recover exact plaintext",
            )

            // Flip a bit in the raw decoded ciphertext/GCM tag and assert authentication fails
            val rawPayload =
                java.util.Base64
                    .getDecoder()
                    .decode(encrypted1.removePrefix("v1:"))
            val flipIndex = rng.nextInt(rawPayload.size)
            rawPayload[flipIndex] = (rawPayload[flipIndex].toInt() xor 0x01).toByte()
            val tampered =
                "v1:" +
                    java.util.Base64
                        .getEncoder()
                        .encodeToString(rawPayload)
            val failed =
                runCatching { cipher.decrypt(tampered) }.isFailure
            assertTrue(
                failed,
                "Iteration $iteration: AES-GCM must reject tampered ciphertext (flipped byte $flipIndex)",
            )
        }
    }

    @Test
    fun `property - McpUrlValidator rejects all forbidden IP ranges unless host is explicitly trusted`() {
        val forbiddenIps =
            listOf(
                "127.0.0.1",
                "127.255.255.254",
                "10.0.0.1",
                "10.255.0.5",
                "172.16.0.1",
                "172.31.255.254",
                "192.168.0.1",
                "192.168.1.100",
                "169.254.169.254",
                "100.64.0.1",
                "100.127.255.254",
                "0.0.0.0",
                "224.0.0.1",
                "::1",
                "fe80::1",
                "fc00::1",
                "fd12:3456::1",
            )
        val untrustedValidator =
            McpUrlValidator(
                trustedHosts = emptyList(),
                dnsResolver = { host -> listOf(InetAddress.getByName(host)) },
            )
        forbiddenIps.forEach { ip ->
            val url = if (':' in ip) "https://[$ip]/mcp" else "https://$ip/mcp"
            val result = untrustedValidator.validate(url)
            assertTrue(
                result is McpUrlValidationResult.Invalid,
                "Untrusted SSRF validator must reject forbidden IP $ip ($url)",
            )
        }

        val trustedValidator =
            McpUrlValidator(
                trustedHosts = listOf("mcp-server"),
                dnsResolver = { listOf(InetAddress.getByName("10.0.0.5")) },
            )
        val trustedResult = trustedValidator.validate("http://mcp-server:8081/mcp")
        assertTrue(
            trustedResult is McpUrlValidationResult.Valid,
            "Explicitly trusted internal host 'mcp-server' must be accepted",
        )
        val userinfoResult = trustedValidator.validate("http://user:pass@mcp-server:8081/mcp")
        assertTrue(
            userinfoResult is McpUrlValidationResult.Invalid,
            "Embedded URL userinfo must be rejected even for trusted hosts",
        )
    }

    @Test
    fun `property - LineMessageChunker enforces 5000-char chunk limit, 5-message batches, and preserves text`() {
        val rng = Random(seed = 20261217)
        repeat(100) { iteration ->
            val paragraphCount = rng.nextInt(1, 20)
            val text =
                (1..paragraphCount).joinToString("\n\n") {
                    randomMixedText(rng, rng.nextInt(10, 1_500))
                }
            val chunks = LineMessageChunker.chunk(text)
            val batches = LineMessageChunker.batchChunks(chunks)

            assertTrue(chunks.isNotEmpty(), "Iteration $iteration: non-blank text must yield at least one chunk")
            chunks.forEachIndexed { idx, chunk ->
                assertTrue(
                    chunk.length <= LineMessageChunker.MAX_LINE_MESSAGE_LENGTH,
                    "Iteration $iteration chunk $idx length ${chunk.length} exceeded ${LineMessageChunker.MAX_LINE_MESSAGE_LENGTH}",
                )
                assertTrue(chunk.isNotEmpty(), "Iteration $iteration chunk $idx must not be empty")
            }
            batches.forEachIndexed { idx, batch ->
                assertTrue(
                    batch.size in 1..LineMessageChunker.MAX_MESSAGES_PER_REQUEST,
                    "Iteration $iteration batch $idx size ${batch.size} outside 1..${LineMessageChunker.MAX_MESSAGES_PER_REQUEST}",
                )
            }
            val flattened = batches.flatten()
            assertEquals(chunks, flattened, "Iteration $iteration: batching must preserve chunk order and count")

            val originalNonWs = text.filterNot { it.isWhitespace() }
            val chunkedNonWs = chunks.joinToString("").filterNot { it.isWhitespace() }
            assertEquals(
                originalNonWs,
                chunkedNonWs,
                "Iteration $iteration: chunking must preserve every non-whitespace character without data loss",
            )
        }
    }

    private fun randomMixedText(
        rng: Random,
        length: Int,
    ): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyz ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 記帳投資晚餐咖啡貓咪測試\n"
        return buildString(length) {
            repeat(length) {
                append(alphabet[rng.nextInt(alphabet.length)])
            }
        }
    }

    private fun randomAscii(
        rng: Random,
        length: Int,
    ): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
        return buildString(length) {
            repeat(length) {
                append(alphabet[rng.nextInt(alphabet.length)])
            }
        }
    }
}
