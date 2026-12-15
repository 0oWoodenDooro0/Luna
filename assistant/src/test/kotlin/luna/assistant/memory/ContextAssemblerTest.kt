package luna.assistant.memory

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContextAssemblerTest {
    private fun turn(
        id: Long,
        content: String,
        role: MessageRole = MessageRole.USER,
        hasImage: Boolean = false,
        calibratedTokens: Int? = null,
        createdAt: Long = id,
    ) = ConversationRecord(
        id = id,
        role = role,
        content = content,
        toolTrace = null,
        hasImage = hasImage,
        estimatedTokens = TokenEstimator.estimateTurn(content, imageCount = if (hasImage) 1 else 0),
        calibratedTokens = calibratedTokens,
        summarized = false,
        sessionId = "session-1",
        createdAt = createdAt,
    )

    private fun repeatedWord(
        word: String,
        times: Int,
    ): String = List(times) { word }.joinToString(" ")

    @Test
    fun `assembles small inputs within the default budget`() {
        val assembler = ContextAssembler()
        val system = "You are a helpful Personal Assistant."
        val memory = "User prefers window seats and vegetarian food."
        val summary = "Earlier the user discussed train bookings."
        val turns =
            listOf(
                turn(1, "hello"),
                turn(2, "hi there", role = MessageRole.ASSISTANT),
                turn(3, "book me a train ticket"),
            )

        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    systemInstruction = system,
                    memoryBlock = memory,
                    summaryBlock = summary,
                    recentTurns = turns,
                ),
            )

        assertEquals(system, assembled.systemInstruction, "Small system instructions must pass through untouched")
        assertEquals(memory, assembled.memoryBlock, "Small memory blocks must pass through untouched")
        assertEquals(summary, assembled.summaryBlock, "Small summaries must pass through untouched")
        assertEquals(3, assembled.recentTurns.size, "All fitting turns must be assembled")
        assertEquals(
            listOf(1L, 2L, 3L),
            assembled.recentTurns.map { it.id },
            "Assembled turns must stay in chronological order",
        )
        assertEquals(3, assembled.uncompressedTurnCount, "uncompressedTurnCount must reflect the input window")

        val expected =
            TokenEstimator.estimateContent(system) +
                TokenEstimator.estimateContent(memory) +
                TokenEstimator.estimateContent(summary) +
                turns.sumOf { TokenEstimator.estimateTurn(it.content) }
        assertEquals(expected, assembled.estimatedInputTokens, "estimatedInputTokens must equal the sum of assembled parts")
        assertEquals(
            turns.sumOf { TokenEstimator.estimateTurn(it.content) },
            assembled.workingWindowTokens,
            "workingWindowTokens must sum the included turn estimates",
        )
        assertTrue(
            assembled.estimatedInputTokens <= ContextAssembler.DEFAULT_TOTAL_INPUT_BUDGET,
            "Assembled context must fit the default ${ContextAssembler.DEFAULT_TOTAL_INPUT_BUDGET} token budget",
        )
        assertEquals(
            ContextAssembler.DEFAULT_TOTAL_INPUT_BUDGET -
                (TokenEstimator.estimateContent(system) + TokenEstimator.estimateContent(memory) + TokenEstimator.estimateContent(summary)),
            assembled.workingWindowBudget,
            "workingWindowBudget must be the budget remainder after block reservations",
        )
    }

    @Test
    fun `truncates oversized system memory and summary blocks to their quotas`() {
        val assembler = ContextAssembler()
        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    systemInstruction = repeatedWord("system-rule", 4_000),
                    memoryBlock = repeatedWord("memory-fact", 6_000),
                    summaryBlock = repeatedWord("summary-note", 6_000),
                ),
            )

        assertTrue(
            TokenEstimator.estimateContent(assembled.systemInstruction) <= ContextAssembler.SYSTEM_QUOTA_TOKENS,
            "System block must respect the ${ContextAssembler.SYSTEM_QUOTA_TOKENS} token quota",
        )
        assertTrue(
            TokenEstimator.estimateContent(assembled.memoryBlock) <= ContextAssembler.MEMORY_QUOTA_TOKENS,
            "Memory block must respect the ${ContextAssembler.MEMORY_QUOTA_TOKENS} token quota",
        )
        assertTrue(
            TokenEstimator.estimateContent(assembled.summaryBlock) <= ContextAssembler.SUMMARY_QUOTA_TOKENS,
            "Summary block must respect the ${ContextAssembler.SUMMARY_QUOTA_TOKENS} token quota",
        )
        assertTrue(
            assembled.systemInstruction.endsWith("…") &&
                assembled.memoryBlock.endsWith("…") &&
                assembled.summaryBlock.endsWith("…"),
            "Truncated blocks must end with an ellipsis marker",
        )
        assertTrue(
            assembled.estimatedInputTokens <= ContextAssembler.DEFAULT_TOTAL_INPUT_BUDGET,
            "Oversized blocks must still keep the whole context within budget",
        )
    }

    @Test
    fun `fills the working window with the newest turns that fit`() {
        val assembler = ContextAssembler(totalInputBudget = 3_000)
        val turns = (1..60).map { index -> turn(index.toLong(), repeatedWord("turn-word", 20)) }

        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    systemInstruction = "sys",
                    memoryBlock = "mem",
                    summaryBlock = "sum",
                    recentTurns = turns,
                ),
            )

        assertTrue(
            assembled.recentTurns.size < turns.size,
            "The working window must drop turns once the remainder is exhausted",
        )
        assertEquals(
            turns.takeLast(assembled.recentTurns.size).map { it.id },
            assembled.recentTurns.map { it.id },
            "The newest turns must win the working window, kept chronologically",
        )
        assertEquals(60, assembled.uncompressedTurnCount, "uncompressedTurnCount must count the whole input window")
        assertTrue(
            assembled.estimatedInputTokens <= 3_000,
            "Assembled context must never exceed the configured 3,000 token budget",
        )
    }

    @Test
    fun `always keeps the current turn and truncates it cleanly when oversized`() {
        val assembler = ContextAssembler(totalInputBudget = 2_000)
        val current = turn(99, repeatedWord("urgent-question", 3_000))

        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    systemInstruction = "sys",
                    recentTurns = emptyList(),
                    currentTurn = current,
                ),
            )

        assertEquals(
            1,
            assembled.recentTurns.size,
            "The current user turn must always survive assembly",
        )
        assertEquals(current.id, assembled.recentTurns.single().id, "The surviving turn must be the current turn")
        assertTrue(
            assembled.recentTurns
                .single()
                .content
                .endsWith("…"),
            "An oversized current turn must be truncated cleanly with an ellipsis",
        )
        assertTrue(
            assembled.recentTurns
                .single()
                .content.length < current.content.length,
            "Truncation must actually shorten the oversized turn",
        )
        assertTrue(
            assembled.estimatedInputTokens <= 2_000,
            "Even a truncated current turn must keep the context within budget",
        )
        assertEquals(1, assembled.uncompressedTurnCount, "uncompressedTurnCount must count the current turn")
    }

    @Test
    fun `never exceeds the budget with a tiny totalInputBudget`() {
        val assembler = ContextAssembler(totalInputBudget = 600)
        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    systemInstruction = repeatedWord("rule", 2_000),
                    memoryBlock = repeatedWord("fact", 2_000),
                    summaryBlock = repeatedWord("note", 2_000),
                    recentTurns = listOf(turn(1, repeatedWord("chatter", 500)), turn(2, repeatedWord("more", 500))),
                    currentTurn = turn(3, repeatedWord("now", 500)),
                ),
            )

        assertTrue(
            assembled.estimatedInputTokens <= 600,
            "A tiny 600 token budget must still be honored end to end",
        )
        assertTrue(
            assembled.workingWindowBudget >= 0,
            "workingWindowBudget must never go negative",
        )
    }

    @Test
    fun `empty inputs produce an empty context without crashing`() {
        val assembled = ContextAssembler().assemble(ContextAssemblyInput())

        assertEquals("", assembled.systemInstruction, "Blank system input must stay blank")
        assertEquals("", assembled.memoryBlock, "Blank memory input must stay blank")
        assertEquals("", assembled.summaryBlock, "Blank summary input must stay blank")
        assertTrue(assembled.recentTurns.isEmpty(), "No turns means an empty working window")
        assertEquals(0, assembled.estimatedInputTokens, "Empty inputs must estimate zero tokens")
        assertEquals(0, assembled.workingWindowTokens, "Empty inputs must consume no working tokens")
        assertEquals(0, assembled.uncompressedTurnCount, "Empty inputs have no uncompressed turns")
    }

    @Test
    fun `deduplicates the current turn when already present in the window`() {
        val current = turn(2, "the live question")
        val assembled =
            ContextAssembler().assemble(
                ContextAssemblyInput(
                    recentTurns = listOf(turn(1, "earlier"), current),
                    currentTurn = current,
                ),
            )

        assertEquals(
            2,
            assembled.uncompressedTurnCount,
            "A current turn already in the window must not be double counted",
        )
        assertEquals(
            listOf(1L, 2L),
            assembled.recentTurns.map { it.id },
            "The deduplicated window must appear once, chronologically",
        )
    }

    @Test
    fun `skips older turns that do not fit instead of truncating them`() {
        val assembler = ContextAssembler(totalInputBudget = 1_200)
        val small = turn(1, "small question")
        val huge = turn(2, repeatedWord("wall-of-text", 800))
        val newest = turn(3, "newest small question")

        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    systemInstruction = "sys",
                    recentTurns = listOf(small, huge, newest),
                ),
            )

        val includedIds = assembled.recentTurns.map { it.id }
        assertTrue(
            2L !in includedIds,
            "An oversized historical turn must be skipped, not silently truncated",
        )
        assertTrue(
            1L in includedIds && 3L in includedIds,
            "Both small turns must still fit alongside the skipped oversized turn",
        )
        assertTrue(
            assembled.estimatedInputTokens <= 1_200,
            "Skipping oversized turns must keep the context within budget",
        )
    }

    @Test
    fun `calibrated token counts replace heuristic estimates when budgeting the working window`() {
        val assembler = ContextAssembler(totalInputBudget = 1_200)
        val huge = turn(1, repeatedWord("wall-of-text", 800))
        val newer = turn(2, "newer small question")
        val calibratedHuge = huge.copy(id = 3, calibratedTokens = 100)

        val withoutCalibration =
            assembler.assemble(
                ContextAssemblyInput(recentTurns = listOf(huge, newer)),
            )
        assertTrue(
            1L !in withoutCalibration.recentTurns.map { it.id },
            "An uncalibrated oversized turn must be skipped from the working window",
        )
        assertTrue(
            2L in withoutCalibration.recentTurns.map { it.id },
            "The small newer turn must still fit alongside the skipped oversized turn",
        )

        val withCalibration =
            assembler.assemble(
                ContextAssemblyInput(recentTurns = listOf(calibratedHuge, newer)),
            )
        assertEquals(
            listOf(3L, 2L),
            withCalibration.recentTurns.map { it.id },
            "A historical turn with a small calibratedTokens must fit the working window",
        )
        assertEquals(
            109,
            withCalibration.workingWindowTokens,
            "workingWindowTokens must charge the calibrated token count, not the raw estimate",
        )
    }

    @Test
    fun `calibration ratio inflates heuristic turn estimates and shrinks the working window`() {
        val calibration = TokenCalibration()
        calibration.record(estimatedTokens = 100, actualPromptTokens = 200)
        val turns = (1..4).map { index -> turn(index.toLong(), repeatedWord("abc", 40)) }

        val plain =
            ContextAssembler(totalInputBudget = 200).assemble(
                ContextAssemblyInput(recentTurns = turns),
            )
        assertEquals(
            4,
            plain.recentTurns.size,
            "Without calibration all four small turns must fit the 200 token budget",
        )
        assertEquals(176, plain.workingWindowTokens, "Raw per-turn cost is 44 tokens (40 content + 4 overhead)")

        val calibrated =
            ContextAssembler(totalInputBudget = 200, tokenCalibration = calibration).assemble(
                ContextAssemblyInput(recentTurns = turns),
            )
        assertEquals(
            2,
            calibrated.recentTurns.size,
            "A 2x calibration ratio must shrink the working window so fewer turns fit",
        )
        assertEquals(
            listOf(3L, 4L),
            calibrated.recentTurns.map { it.id },
            "The newest turns must win the shrunk working window",
        )
        assertEquals(
            176,
            calibrated.workingWindowTokens,
            "Each included turn must be charged at its calibrated 88 token cost",
        )
    }

    @Test
    fun `calibration ratio inflates reserved block estimates in the token accounting`() {
        val calibration = TokenCalibration()
        calibration.record(estimatedTokens = 100, actualPromptTokens = 300)
        val assembler = ContextAssembler(totalInputBudget = 1_000, tokenCalibration = calibration)

        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    systemInstruction = "sys",
                    memoryBlock = "mem",
                    summaryBlock = "sum",
                ),
            )
        assertEquals(
            9,
            assembled.estimatedInputTokens,
            "Each 1-token reserved block must be charged at its calibrated 3 token cost",
        )
        assertEquals(
            991,
            assembled.workingWindowBudget,
            "workingWindowBudget must subtract the calibrated block reservations from the budget",
        )
    }

    @Test
    fun `image turns carry the flat image token cost in the working window`() {
        val assembler = ContextAssembler(totalInputBudget = 4_000)
        val imageTurn = turn(1, "look at this receipt", hasImage = true)

        val assembled =
            assembler.assemble(
                ContextAssemblyInput(
                    recentTurns = listOf(imageTurn),
                    currentTurn = imageTurn,
                ),
            )

        assertEquals(
            TokenEstimator.estimateTurn(imageTurn.content, imageCount = 1),
            assembled.workingWindowTokens,
            "Image turns must charge the flat image cost plus overhead",
        )
        assertFalse(
            assembled.recentTurns.isEmpty(),
            "Image turns must be assembled like text turns",
        )
    }
}
