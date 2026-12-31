package luna.chatter.memory

import dev.kord.common.entity.Snowflake
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import luna.chatter.ChatterNoiseFilter
import luna.core.LunaHost
import luna.core.ai.AiAttemptStage
import luna.core.ai.AiTraceDiscordContext
import luna.core.ai.AiTraceOutcome
import luna.core.ai.AiTracePipeline
import luna.core.ai.AiTraceRecord
import luna.core.ai.AiTraceRecorder
import luna.core.ai.AiTraceSession
import luna.core.ai.AiTraceTrigger
import luna.core.ai.asGeminiTraceSink
import luna.gemini.GeminiEmbeddingClient
import luna.gemini.GeminiInteractionClient
import luna.sqlite.SqliteRuntime
import luna.sqlite.jdbcConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemoryDistillerHeatPromotionTest {
    @TempDir
    lateinit var tempDir: Path

    private val openedRuntimes = mutableListOf<SqliteRuntime>()

    @AfterEach
    fun tearDown() {
        openedRuntimes.forEach { it.close() }
        openedRuntimes.clear()
    }

    private class MutableClock(
        private var current: Instant,
    ) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId) = this

        override fun instant(): Instant = current

        fun advanceMinutes(minutes: Long) {
            current = current.plusSeconds(minutes * 60)
        }
    }

    private class CapturingTraceRecorder : AiTraceRecorder {
        val records = mutableListOf<AiTraceRecord>()

        override fun isEnabled(): Boolean = true

        override fun startSession(
            pipeline: AiTracePipeline,
            trigger: AiTraceTrigger,
            discord: AiTraceDiscordContext,
        ) = AiTraceSession(
            recorder = this,
            pipeline = pipeline,
            trigger = trigger,
            discord = discord,
            isEnabled = true,
            emitCorrelationLog = false,
        )

        override fun record(trace: AiTraceRecord) {
            records.add(trace)
        }

        override suspend fun flushAndClose(timeoutMs: Long) {}
    }

    private fun createStore(
        clock: Clock,
        heatConfig: HeatPromotionConfig = HeatPromotionConfig(promoteThreshold = 2.0),
    ): SqliteChatterMemoryStore {
        val dbPath = tempDir.resolve("heat-promote-${System.nanoTime()}.db").toString()
        val db = LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = tempDir.resolve("missing-vec0.so").toString()).also { openedRuntimes += it }
        return SqliteChatterMemoryStore(sqlite = db, clock = clock, heatPromotionConfig = heatConfig)
    }

    private fun interactionJsonResponse(
        id: String,
        text: String,
    ): String {
        val escaped = Json.encodeToString(JsonPrimitive(text))
        return """{"id": "$id", "status": "completed", "output_text": $escaped}"""
    }

    private fun createMockHttp(
        responses: ArrayDeque<Pair<HttpStatusCode, String>>,
        capturedBodies: MutableList<String> = mutableListOf(),
    ): HttpClient =
        HttpClient(MockEngine) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            engine {
                addHandler { request ->
                    capturedBodies.add((request.body as io.ktor.http.content.TextContent).text)
                    val (status, body) = responses.removeFirst()
                    respond(
                        content = body,
                        status = status,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            }
        }

    private fun createDistiller(
        store: ChatterMemoryStore,
        httpClient: HttpClient,
        clock: Clock,
        traceRecorder: AiTraceRecorder = CapturingTraceRecorder(),
        config: ChatterMemoryConfig = ChatterMemoryConfig(heatPromotion = HeatPromotionConfig(promoteThreshold = 2.0)),
        chatterEnabled: Boolean = true,
    ): MemoryDistiller =
        MemoryDistiller(
            memoryStore = store,
            embeddingClient = GeminiEmbeddingClient(httpClient = httpClient, apiKey = "k", baseUrl = "https://mock"),
            interactionClient = GeminiInteractionClient(httpClient = httpClient, traceSink = traceRecorder.asGeminiTraceSink()),
            noiseFilter = ChatterNoiseFilter(),
            config = config,
            apiKey = "k",
            baseUrl = "https://mock",
            traceRecorder = traceRecorder,
            clock = clock,
            messagesAfterFetcher = { _, _, _ -> emptyList() },
            kordSelfIdProvider = { Snowflake(999L) },
            chatterEnabled = chatterEnabled,
        )

    @Test
    fun `tick condenses hot memories via Flash into ltm_facts deletes source rows and traces MEMORY_HEAT_PROMOTE`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val store = createStore(clock)
            val existingReaffirm = store.insertLtmFact("g1", MemoryScope.USER, "u1", "Alice speaks Mandarin and English.")
            clock.advanceMinutes(1)
            val existingUpdate = store.insertLtmFact("g1", MemoryScope.USER, "u1", "Alice drinks coffee.")
            clock.advanceMinutes(1)
            val existingDelete = store.insertLtmFact("g1", MemoryScope.USER, "u1", "Alice hates matcha.")

            val hot1 = store.insertMemory("g1", MemoryScope.USER, "u1", "Alice prefers iced oat matcha latte every morning.")
            val hot2 = store.insertMemory("g1", MemoryScope.USER, "u1", "Alice owns a corgi named Mochi.")
            val cold = store.insertMemory("g1", MemoryScope.USER, "u1", "Alice saw a rainbow once.")
            clock.advanceMinutes(15)

            // Heat hot1 and hot2 past threshold (2.0); leave cold at 0.0
            repeat(2) {
                store.search("g1", queryText = "matcha", scope = SearchScope.USER, targetUserId = "u1")
                store.search("g1", queryText = "Mochi", scope = SearchScope.USER, targetUserId = "u1")
            }

            val llmReply =
                """
                [
                  {"action": "REAFFIRM", "id": "f3"},
                  {"action": "UPDATE", "id": "f2", "content": "Alice drinks coffee and iced oat matcha latte every morning."},
                  {"action": "DELETE", "id": "f1"},
                  {"action": "ADD", "content": "Alice has a pet corgi named Mochi."}
                ]
                """.trimIndent()
            val capturedBodies = mutableListOf<String>()
            val http = createMockHttp(ArrayDeque(listOf(HttpStatusCode.OK to interactionJsonResponse("p1", llmReply))), capturedBodies)
            val traceRecorder = CapturingTraceRecorder()
            val distiller = createDistiller(store, http, clock, traceRecorder)

            distiller.tick()

            // Source hot rows deleted; cold row preserved
            val remainingMemories = store.listUserMemories("g1", "u1")
            assertEquals(listOf(cold.id), remainingMemories.map { it.id })

            // ltm_facts updated accurately
            val facts = store.listUserLtmFacts("g1", "u1")
            assertEquals(3, facts.size)
            assertTrue(facts.any { it.id == existingReaffirm.id }, "Expected reaffirmed fact to remain")
            assertTrue(
                facts.any { it.id == existingUpdate.id && it.content.contains("oat matcha latte") },
                "Expected updated fact content",
            )
            assertFalse(facts.any { it.id == existingDelete.id }, "Expected contradicted fact to be deleted")
            assertTrue(facts.any { it.content == "Alice has a pet corgi named Mochi." }, "Expected added condensed core fact")

            // Trace recorded MEMORY_HEAT_PROMOTE
            assertEquals(1, traceRecorder.records.size)
            val trace = traceRecorder.records.single()
            assertEquals(AiTraceOutcome.SUCCESS, trace.outcome)
            assertEquals(listOf(AiAttemptStage.MEMORY_HEAT_PROMOTE), trace.attempts.map { it.stage })
            assertTrue(capturedBodies.single().contains("f1"), "Expected existing ltm_facts aliases in prompt")
            assertTrue(capturedBodies.single().contains("Mochi"), "Expected hot source memory in prompt")
            http.close()
        }

    @Test
    fun `empty promotion JSON array still hard-deletes redundant promoted source rows`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val store = createStore(clock)
            store.insertLtmFact("g1", MemoryScope.GUILD, null, "Weekly raid happens on Friday nights.")
            store.insertMemory("g1", MemoryScope.GUILD, null, "Guild weekly raid is on Fridays.")
            clock.advanceMinutes(15)
            repeat(2) {
                store.search("g1", queryText = "weekly raid", scope = SearchScope.GUILD)
            }

            val http = createMockHttp(ArrayDeque(listOf(HttpStatusCode.OK to interactionJsonResponse("p2", "[]"))))
            val distiller = createDistiller(store, http, clock)
            distiller.tick()

            assertTrue(store.findHotMemories(clock.millis()).isEmpty(), "Promoted redundant source memory should be deleted")
            assertEquals(1, store.listGuildLtmFacts("g1").size)
            http.close()
        }

    @Test
    fun `fail-open keeps source chatter_memories intact on HTTP error or invalid JSON and skips when disabled`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val store = createStore(clock)
            val hot = store.insertMemory("g1", MemoryScope.USER, "u1", "Bob collects mechanical keyboards.")
            clock.advanceMinutes(15)
            repeat(2) {
                store.search("g1", queryText = "keyboards", scope = SearchScope.USER, targetUserId = "u1")
            }

            // 1. Disabled memory skips promotion entirely (no HTTP requests)
            val disabledHttp = createMockHttp(ArrayDeque())
            val disabledDistiller =
                createDistiller(
                    store = store,
                    httpClient = disabledHttp,
                    clock = clock,
                    config = ChatterMemoryConfig(enabled = false),
                )
            disabledDistiller.tick()
            assertEquals(listOf(hot.id), store.listUserMemories("g1", "u1").map { it.id })
            disabledHttp.close()

            // 2. HTTP 500 fails open and leaves source row intact
            val traceRecorder = CapturingTraceRecorder()
            val errorHttp =
                createMockHttp(
                    ArrayDeque(
                        listOf(
                            HttpStatusCode.InternalServerError to """{"error":{"message":"upstream boom"}}""",
                            HttpStatusCode.OK to interactionJsonResponse("bad", "not valid json"),
                            HttpStatusCode.OK to interactionJsonResponse("bad-alias", """[{"action":"UPDATE","id":"f999","content":"ghost"}]"""),
                        ),
                    ),
                )
            val distiller = createDistiller(store, errorHttp, clock, traceRecorder)

            distiller.tick()
            assertEquals(listOf(hot.id), store.listUserMemories("g1", "u1").map { it.id })
            assertEquals(AiTraceOutcome.FAILED, traceRecorder.records.last().outcome)

            // 3. Invalid JSON also fails open and leaves source row intact
            distiller.tick()
            assertEquals(listOf(hot.id), store.listUserMemories("g1", "u1").map { it.id })
            assertEquals(AiTraceOutcome.FAILED, traceRecorder.records.last().outcome)

            // 4. Non-empty array where every mutation fails validation fails open without deleting source row
            distiller.tick()
            assertEquals(listOf(hot.id), store.listUserMemories("g1", "u1").map { it.id })
            assertEquals(AiTraceOutcome.FAILED, traceRecorder.records.last().outcome)
            errorHttp.close()
        }

    @Test
    fun `bounds promotion batches per tick to MAX_GROUPS_PER_TICK`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val store = createStore(clock)
            for (u in 1..5) {
                store.insertMemory("g1", MemoryScope.USER, "u$u", "User $u enjoys cycling in the mountains.")
            }
            clock.advanceMinutes(15)
            for (u in 1..5) {
                repeat(2) {
                    store.search("g1", queryText = "cycling", scope = SearchScope.USER, targetUserId = "u$u")
                }
            }

            val responses =
                ArrayDeque(
                    (1..5).map { idx ->
                        HttpStatusCode.OK to
                            interactionJsonResponse("g$idx", """[{"action":"ADD","content":"Enjoys mountain cycling."}]""")
                    },
                )
            val captured = mutableListOf<String>()
            val http = createMockHttp(responses, captured)
            val distiller = createDistiller(store, http, clock)

            distiller.tick()
            assertEquals(HeatPromotionPrompt.MAX_GROUPS_PER_TICK, captured.size)
            assertEquals(5 - HeatPromotionPrompt.MAX_GROUPS_PER_TICK, store.findHotMemories(clock.millis()).size)
            http.close()
        }

    @Test
    fun `tick skips repeated idle heat scans until a retrieval hit re-arms them`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val dbPath = tempDir.resolve("heat-idle-${System.nanoTime()}.db").toString()
            val db = LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = tempDir.resolve("missing-vec0.so").toString()).also { openedRuntimes += it }
            val store = SqliteChatterMemoryStore(sqlite = db, clock = clock, heatPromotionConfig = HeatPromotionConfig(promoteThreshold = 2.0))
            store.insertMemory("g1", MemoryScope.USER, "u1", "Alice collects vintage keyboards.")
            clock.advanceMinutes(15)

            val promotionReply = """[{"action": "ADD", "content": "Alice collects vintage keyboards."}]"""
            val capturedBodies = mutableListOf<String>()
            val http =
                createMockHttp(
                    ArrayDeque(listOf(HttpStatusCode.OK to interactionJsonResponse("idle-1", promotionReply))),
                    capturedBodies,
                )
            val distiller = createDistiller(store, http, clock)

            // First tick records an empty heat scan (no hot rows, no LLM call).
            distiller.tick()
            assertEquals(0, capturedBodies.size, "Idle store must not trigger promotion LLM calls")

            // Heat a row directly in SQLite, bypassing store heat-mutation tracking.
            db.writeBlocking {
                jdbcConnection()
                    .prepareStatement("UPDATE chatter_memories SET heat_score = 5.0, last_accessed_at = ?")
                    .use { ps ->
                        ps.setLong(1, clock.millis())
                        ps.executeUpdate()
                    }
            }

            // Subsequent ticks still skip the scan while heat state is unchanged.
            distiller.tick()
            distiller.tick()
            assertEquals(0, capturedBodies.size, "Idle heat scan must stay skipped while no retrieval hit re-arms it")
            assertEquals(1, store.listUserMemories("g1", "u1").size)

            // A retrieval hit bumps the heat mutation version and re-arms the scan.
            store.search("g1", queryText = "keyboards", scope = SearchScope.USER, targetUserId = "u1")
            distiller.tick()
            assertEquals(1, capturedBodies.size, "Heat scan must run after a retrieval hit re-arms it")
            assertTrue(store.listUserLtmFacts("g1", "u1").isNotEmpty(), "Expected promoted core fact after re-armed scan")
            assertTrue(store.listUserMemories("g1", "u1").isEmpty(), "Expected hot source row deleted after promotion")
            http.close()
        }
}
