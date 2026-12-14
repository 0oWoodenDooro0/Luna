package luna.chatter

import dev.kord.core.Kord
import dev.kord.core.event.Event
import io.ktor.client.request.get
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import luna.config.EnvReader
import luna.plugin.DefaultPluginContext
import org.junit.jupiter.api.Test
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ChatterHttpClientSharingTest {
    @Test
    fun `ChatterPlugin creates one shared HttpClient pool and closes it cleanly on shutdown`() =
        runTest {
            val mockKord = mockk<Kord>(relaxed = true)
            every { mockKord.coroutineContext } returns EmptyCoroutineContext
            every { mockKord.events } returns MutableSharedFlow<Event>()

            val context =
                DefaultPluginContext(
                    kord = mockKord,
                    routing = mockk(relaxed = true),
                    sqlite = mockk(relaxed = true),
                    env =
                        EnvReader.of(
                            mapOf(
                                "GEMINI_API_KEY" to "test-gemini-key",
                                "CHATTER_EMOJI_VISION_MODEL" to "gemini-2.5-flash",
                                // Disable background DailyScheduleCoordinator so initialize() does not fire
                                // real outbound Gemini requests whose Ktor HttpTimeout child races shutdown().
                                "CHATTER_SCHEDULE_ENABLED" to "false",
                            ),
                        ),
                )

            val plugin = ChatterPlugin()
            try {
                plugin.initialize(context)
                assertNull(
                    plugin.scheduleCoordinator,
                    "Background schedule coordinator must remain disabled during HttpClient sharing test",
                )

                val sharedClient =
                    assertNotNull(plugin.sharedHttpClient, "ChatterPlugin must initialize a sharedHttpClient")
                assertTrue(sharedClient.isActive, "sharedHttpClient must be active after initialize")

                plugin.decisionClient?.close()
                plugin.chatterGenerator?.close()
                assertTrue(
                    sharedClient.isActive,
                    "Closing child clients must not close ChatterPlugin's sharedHttpClient",
                )

                plugin.shutdown()
                assertNull(plugin.sharedHttpClient, "sharedHttpClient reference must be cleared on shutdown")

                // Ktor HttpClient.close() calls clientJob.complete() rather than waiting for engine teardown.
                // Await Job completion on a real-time dispatcher so CI scheduling cannot race shutdown.
                val clientJob = assertNotNull(sharedClient.coroutineContext[Job], "sharedHttpClient must expose a Job")
                withContext(Dispatchers.Default) {
                    withTimeout(5.seconds) {
                        clientJob.join()
                    }
                }
                assertTrue(clientJob.isCompleted, "sharedHttpClient Job must complete on ChatterPlugin shutdown")
                assertFalse(sharedClient.isActive, "sharedHttpClient must be closed on ChatterPlugin shutdown")
                assertFailsWith<CancellationException>("Closed sharedHttpClient must reject new requests") {
                    sharedClient.get("http://localhost:1")
                }
            } finally {
                plugin.shutdown()
                context.pluginScope.cancel()
            }
        }
}
