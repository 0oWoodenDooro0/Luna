package luna.summarizer

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertNull

class SummaryServiceLookbackTest {
    @BeforeEach
    fun setUp() {
        luna.core.LunaWebhookRegistry.clear()
    }

    @Test
    fun `SummaryService handles summarizer unexpected exception by evicting from status cache`() =
        runTest {
            val summarizer = mockk<GeminiSummarizer>()
            var replySent: String? = null
            val targetMsg = SummaryTestFixtures.createMockMessage(9031L, "User", "Discussion content")

            coEvery {
                summarizer.summarize(any<SummaryInput>(), any())
            } throws RuntimeException("Unexpected internal network disconnect")

            val service =
                SummaryService(
                    summarizer = summarizer,
                    collector =
                        ConversationSliceCollector(
                            historyFetcher = { _, _ -> emptyList() },
                            peekResolver = { null },
                        ),
                    replySender = { _, text -> replySent = text },
                )

            val event = SummaryTestFixtures.createMockReactionEvent(targetMsg)
            service.handleReaction(event)

            assertNull(replySent)
            assertNull(service.getStatus(targetMsg.id))
        }
}
