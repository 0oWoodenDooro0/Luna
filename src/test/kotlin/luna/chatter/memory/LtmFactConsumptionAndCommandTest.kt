package luna.chatter.memory

import dev.kord.common.entity.Snowflake
import dev.kord.common.entity.optional.OptionalSnowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.interaction.response.DeferredEphemeralMessageInteractionResponseBehavior
import dev.kord.core.cache.data.InteractionData
import dev.kord.core.entity.User
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.rest.json.request.MultipartInteractionResponseModifyRequest
import dev.kord.rest.service.InteractionService
import dev.kord.rest.service.RestClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.core.LunaHost
import luna.core.ai.GeminiEmbeddingClient
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LtmFactConsumptionAndCommandTest {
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

        fun advanceHours(hours: Long) {
            current = current.plusSeconds(hours * 3600L)
        }
    }

    private fun createStore(clock: Clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))): SqliteChatterMemoryStore {
        val dbPath = tempDir.resolve("ltm-consume-${System.nanoTime()}.db").toString()
        val db = LunaHost.initSqliteRuntime(dbPath = dbPath, vecExtensionPath = tempDir.resolve("missing-vec0.so").toString()).also { openedRuntimes += it }
        return SqliteChatterMemoryStore(sqlite = db, clock = clock)
    }

    private fun setupInteraction(
        subcommandName: String,
        guildId: Snowflake = Snowflake(100L),
        userId: Snowflake = Snowflake(200L),
        integers: Map<String, Long> = emptyMap(),
        booleans: Map<String, Boolean> = emptyMap(),
        strings: Map<String, String> = emptyMap(),
    ): Pair<ChatInputCommandInteraction, () -> String?> {
        val capturedModify = slot<MultipartInteractionResponseModifyRequest>()
        var respondedContent: String? = null
        val mockInteractionService = mockk<InteractionService>(relaxed = true)
        coEvery {
            mockInteractionService.modifyInteractionResponse(any(), any(), capture(capturedModify))
        } answers {
            respondedContent = capturedModify.captured.request.content.value
            mockk(relaxed = true)
        }
        val mockRestClient = mockk<RestClient>(relaxed = true) { every { interaction } returns mockInteractionService }
        val mockKord = mockk<Kord>(relaxed = true) { every { rest } returns mockRestClient }
        val mockResponse =
            mockk<DeferredEphemeralMessageInteractionResponseBehavior>(relaxed = true) {
                every { kord } returns mockKord
                every { applicationId } returns Snowflake(999L)
                every { token } returns "tok"
            }
        val mockData = mockk<InteractionData>(relaxed = true) { every { this@mockk.guildId } returns OptionalSnowflake.Value(guildId) }
        val mockUser = mockk<User>(relaxed = true) { every { id } returns userId }
        val mockSub =
            mockk<SubCommand>(relaxed = true) {
                every { name } returns subcommandName
                every { this@mockk.integers } returns integers
                every { this@mockk.booleans } returns booleans
                every { this@mockk.strings } returns strings
            }
        val interaction =
            mockk<ChatInputCommandInteraction>(relaxed = true) {
                every { data } returns mockData
                every { user } returns mockUser
                every { command } returns mockSub
                coEvery { deferEphemeralResponse() } returns mockResponse
            }
        return interaction to { respondedContent }
    }

    @Test
    fun `UnderstandingPreInjector pre-injects ltm_facts alongside understandings within budget and touches accessed rows`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val store = createStore(clock)

            val authorFact = store.insertLtmFact("g1", MemoryScope.USER, "101", "Alice is allergic to peanuts.")
            val otherFact = store.insertLtmFact("g1", MemoryScope.USER, "202", "Bob builds mechanical keyboards.")
            val guildFact = store.insertLtmFact("g1", MemoryScope.GUILD, null, "Server movie night is every Saturday.")
            store.insertUnderstanding("g1", MemoryScope.USER, "101", "vibe", "Warm and cheerful")

            clock.advanceHours(24)
            val transcript = "Bob (uid:202): 週末要看電影嗎\nAlice (uid:101): 好耶"
            val injector = UnderstandingPreInjector(memoryStore = store, maxChars = 2000)
            val section = injector.buildPreInjectionSection(guildId = "g1", authorId = "101", transcript = transcript)

            assertNotNull(section)
            assertTrue(section.contains("Alice is allergic to peanuts."), "Expected author Core Fact in pre-injection")
            assertTrue(section.contains("Bob builds mechanical keyboards."), "Expected recent speaker Core Fact in pre-injection")
            assertTrue(section.contains("Server movie night is every Saturday."), "Expected guild Core Fact in pre-injection")
            assertTrue(section.contains("Warm and cheerful"), "Expected Social Understanding alongside Core Facts")

            val expectedTouchedAt = clock.millis()
            assertEquals(expectedTouchedAt, store.listUserLtmFacts("g1", "101").single().lastAccessedAt)
            assertEquals(expectedTouchedAt, store.listUserLtmFacts("g1", "202").single().lastAccessedAt)
            assertEquals(expectedTouchedAt, store.listGuildLtmFacts("g1").single().lastAccessedAt)
            assertTrue(authorFact.id > 0 && otherFact.id > 0 && guildFact.id > 0, "Inserted ids should be positive")
        }

    @Test
    fun `ChatterMemoryToolHandler attaches user_ltm_facts when explicit target_user_id is queried`() =
        runBlocking {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val store = createStore(clock)
            store.insertLtmFact("1000", MemoryScope.USER, "303", "Charlie plays bass guitar.")
            clock.advanceHours(12)

            val mockHttp =
                HttpClient(MockEngine) {
                    engine {
                        addHandler {
                            respond(
                                content = """{"embedding":{"values":${List(768) { if (it == 0) 1.0f else 0.0f }}}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }
                }
            val handler =
                ChatterMemoryToolHandler(
                    embeddingClient = GeminiEmbeddingClient(httpClient = mockHttp, apiKey = "k", baseUrl = "https://mock"),
                    memoryStore = store,
                    clock = clock,
                )

            val response =
                handler.handleToolCall(
                    arguments =
                        buildJsonObject {
                            put("query", "Charlie instrument")
                            put("scope", "user")
                            put("target_user_id", "303")
                        },
                    guildId = "1000",
                    channelId = "2000",
                    defaultAuthorId = "101",
                )

            val parsed = Json.parseToJsonElement(response).jsonObject
            assertEquals("ok", parsed["status"]?.jsonPrimitive?.content, "Unexpected tool response: $response")
            val ltmFacts = parsed["user_ltm_facts"]?.jsonArray
            assertNotNull(ltmFacts)
            assertEquals(1, ltmFacts.size)
            assertEquals("Charlie plays bass guitar.", ltmFacts[0].jsonObject["content"]?.jsonPrimitive?.content)
            assertEquals(clock.millis(), store.listUserLtmFacts("1000", "303").single().lastAccessedAt)
            mockHttp.close()
        }

    @Test
    fun `MemoryCommand lists deletes by kind core_fact and clears owned ltm_facts`() =
        runTest {
            val store = createStore()
            val command = MemoryCommand(store)

            val core1 = store.insertLtmFact("100", MemoryScope.USER, "200", "User prefers dark roast coffee.")
            val core2 = store.insertLtmFact("100", MemoryScope.USER, "200", "User lives in Taipei.")
            store.insertLtmFact("100", MemoryScope.USER, "999", "Other user secret fact.")
            store.insertMemory("100", MemoryScope.USER, "200", "User watched Dune.")

            val (listIx, listOut) = setupInteraction("list")
            command.handle(listIx)
            val listText = listOut()
            assertNotNull(listText)
            assertTrue(listText.contains("[核心事實 #${core1.id}] User prefers dark roast coffee."), "Expected core fact #1 in /memory list")
            assertTrue(listText.contains("[核心事實 #${core2.id}] User lives in Taipei."), "Expected core fact #2 in /memory list")
            assertFalse(listText.contains("Other user secret fact"), "Other user's ltm_facts must not be shown")

            val (delIx, delOut) =
                setupInteraction(
                    subcommandName = "delete",
                    integers = mapOf("id" to core1.id),
                    strings = mapOf("kind" to MemoryCommand.KIND_CORE_FACT),
                )
            command.handle(delIx)
            assertTrue(delOut()?.contains("已永久刪除核心事實 `#${core1.id}`") == true, "Expected core_fact delete confirmation")
            assertEquals(listOf(core2.id), store.listUserLtmFacts("100", "200").map { it.id })

            val (clearIx, clearOut) = setupInteraction("clear", booleans = mapOf("confirm" to true))
            command.handle(clearIx)
            assertTrue(clearOut()?.contains("2 筆") == true, "Expected clear count to include remaining fact + core fact: ${clearOut()}")
            assertTrue(store.listUserLtmFacts("100", "200").isEmpty(), "Expected owned ltm_facts cleared")
            assertEquals(1, store.listUserLtmFacts("100", "999").size)
        }
}
