package luna.curtly

import dev.kord.core.Kord
import dev.kord.core.entity.interaction.ChatInputCommandInteraction
import dev.kord.core.event.Event
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import luna.config.EnvReader
import luna.curtly.engine.ClickLogsEntries
import luna.curtly.engine.UrlEntries
import luna.plugin.DefaultPluginContext
import luna.plugin.InteractionRouter
import luna.sqlite.SqliteRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CurtlyPluginTest {
    private fun createTestDb(): Database =
        Database.connect(
            "jdbc:h2:mem:curtly_plugin_${UUID.randomUUID()};DB_CLOSE_DELAY=-1;",
            driver = "org.h2.Driver",
        )

    @Test
    fun `curtly plugin initializes database tables, registers commands and mounts routes`() =
        testApplication {
            val mockKord = mockk<Kord>(relaxed = true)
            val testDb = createTestDb()
            val testSqlite = SqliteRuntime.fromDatabase(testDb)
            val plugin = CurtlyPlugin()

            application {
                routing {
                    val context =
                        DefaultPluginContext(
                            kord = mockKord,
                            routing = this,
                            sqlite = testSqlite,
                            env = EnvReader.of("BASE_URL" to "https://short.test/s/"),
                        )

                    runBlocking {
                        plugin.initialize(context)
                        plugin.start()
                    }
                }
            }

            startApplication()

            // Verify database tables were created and operational
            testSqlite.read {
                val urls = UrlEntries.selectAll().toList()
                val clickLogs = ClickLogsEntries.selectAll().toList()
                assertEquals(0, urls.size)
                assertEquals(0, clickLogs.size)
            }

            // Verify Ktor routing mounted
            val shortenPageRes = client.get("/shorten")
            assertEquals(HttpStatusCode.OK, shortenPageRes.status)
            assertTrue(shortenPageRes.bodyAsText().contains("Luna Curtly"))

            val shortenApiRes =
                client.post("/api/shorten") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"longUrl":"https://kotlinlang.org","customKey":"kt-link"}""")
                }
            assertEquals(HttpStatusCode.OK, shortenApiRes.status)
            assertTrue(shortenApiRes.bodyAsText().contains("https://short.test/s/kt-link"))

            val noFollowClient = createClient { followRedirects = false }
            val redirectRes = noFollowClient.get("/s/kt-link")
            assertEquals(HttpStatusCode.Found, redirectRes.status)
            assertEquals("https://kotlinlang.org", redirectRes.headers["Location"])

            runBlocking {
                plugin.shutdown()
            }
        }

    @Test
    fun `curtly plugin configures oauth client and redirectUri from PluginContext`() =
        testApplication {
            val mockKord = mockk<Kord>(relaxed = true)
            val testSqlite = SqliteRuntime.fromDatabase(createTestDb())
            val plugin = CurtlyPlugin()

            application {
                routing {
                    val context =
                        DefaultPluginContext(
                            kord = mockKord,
                            routing = this,
                            sqlite = testSqlite,
                            env =
                                EnvReader.of(
                                    "BASE_URL" to "https://short.test/s/",
                                    "DISCORD_CLIENT_ID" to "test-client-id-123",
                                    "DISCORD_CLIENT_SECRET" to "test-client-secret-456",
                                    "DISCORD_REDIRECT_URI" to "https://oauth.test/callback",
                                ),
                        )

                    runBlocking {
                        plugin.initialize(context)
                    }
                }
            }

            startApplication()

            val noFollowClient = createClient { followRedirects = false }
            val loginRes = noFollowClient.get("/api/auth/discord/login")
            assertEquals(HttpStatusCode.Found, loginRes.status)
            val location = loginRes.headers["Location"]
            assertNotNull(location)
            assertTrue(location.contains("client_id=test-client-id-123"))
            assertTrue(location.contains("redirect_uri=https%3A%2F%2Foauth.test%2Fcallback"))
        }

    @Test
    fun `curtly plugin ignores legacy alias keys`() =
        testApplication {
            val mockKord = mockk<Kord>(relaxed = true)
            val testSqlite = SqliteRuntime.fromDatabase(createTestDb())
            val plugin = CurtlyPlugin()

            application {
                routing {
                    val context =
                        DefaultPluginContext(
                            kord = mockKord,
                            routing = this,
                            sqlite = testSqlite,
                            env =
                                EnvReader.of(
                                    "curtly.baseUrl" to "https://legacy.test/s/",
                                    "DISCORD_APP_ID" to "legacy-app-id",
                                    "curtly.discordClientId" to "legacy-client-id",
                                    "discord.clientId" to "legacy-discord-id",
                                    "curtly.redirectUri" to "https://legacy.test/callback",
                                ),
                        )

                    runBlocking {
                        plugin.initialize(context)
                    }
                }
            }

            startApplication()

            val shortenApiRes =
                client.post("/api/shorten") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"longUrl":"https://kotlinlang.org","customKey":"legacy-check"}""")
                }
            assertEquals(HttpStatusCode.OK, shortenApiRes.status)
            assertTrue(
                shortenApiRes.bodyAsText().contains("http://localhost:8080/s/legacy-check"),
                "Expected default BASE_URL when only legacy curtly.baseUrl is set",
            )

            val noFollowClient = createClient { followRedirects = false }
            val loginRes = noFollowClient.get("/api/auth/discord/login")
            assertEquals(HttpStatusCode.InternalServerError, loginRes.status)
        }

    @Test
    fun `curtly plugin routes shorten and myurls slash commands through interactionRouter without duplicate kord listeners`() =
        testApplication {
            val eventsFlow = MutableSharedFlow<Event>()
            val mockKord =
                mockk<Kord>(relaxed = true) {
                    every { events } returns eventsFlow
                }
            val router = InteractionRouter()
            val testSqlite = SqliteRuntime.fromDatabase(createTestDb())
            val plugin = CurtlyPlugin()

            application {
                routing {
                    val context =
                        DefaultPluginContext(
                            kord = mockKord,
                            routing = this,
                            sqlite = testSqlite,
                            env = EnvReader.of("BASE_URL" to "https://short.test/s/"),
                            interactionRouter = router,
                        )

                    runBlocking {
                        plugin.initialize(context)
                    }
                }
            }

            startApplication()

            assertEquals(0, eventsFlow.subscriptionCount.value)

            val shortenIx =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "shorten"
                }
            val myUrlsIx =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "myurls"
                }
            val otherIx =
                mockk<ChatInputCommandInteraction>(relaxed = true) {
                    every { command.rootName } returns "other"
                }

            runBlocking {
                assertTrue(
                    router.dispatchSlashCommand(shortenIx),
                    "shorten command should route through InteractionRouter",
                )
                assertTrue(
                    router.dispatchSlashCommand(myUrlsIx),
                    "myurls command should route through InteractionRouter",
                )
                assertFalse(
                    router.dispatchSlashCommand(otherIx),
                    "Unrelated command should not match CurtlyPlugin routes",
                )
            }
        }

    @Test
    fun `curtly plugin persists shortened urls via context sqlite runtime`() =
        testApplication {
            val mockKord = mockk<Kord>(relaxed = true)
            val runtimeDb = createTestDb()
            val runtimeSqlite = SqliteRuntime.fromDatabase(runtimeDb)
            val plugin = CurtlyPlugin()

            application {
                routing {
                    val context =
                        DefaultPluginContext(
                            kord = mockKord,
                            routing = this,
                            sqlite = runtimeSqlite,
                            env = EnvReader.of("BASE_URL" to "https://short.test/s/"),
                        )

                    runBlocking {
                        plugin.initialize(context)
                    }
                }
            }

            startApplication()

            val shortenRes =
                client.post("/api/shorten") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"longUrl":"https://kotlinlang.org","customKey":"sqlite-only"}""")
                }
            assertEquals(HttpStatusCode.OK, shortenRes.status)

            val persistedCount =
                runtimeSqlite.read {
                    UrlEntries.selectAll().toList().size
                }
            assertEquals(1, persistedCount)
        }

    @Test
    fun `curtly plugin gates HTTP routes with 503 on shutdown and restores cleanly on re-enable`() =
        testApplication {
            val mockKord = mockk<Kord>(relaxed = true)
            val runtimeDb = createTestDb()
            val runtimeSqlite = SqliteRuntime.fromDatabase(runtimeDb)
            val router = InteractionRouter()
            val plugin = CurtlyPlugin()
            lateinit var sharedContext: DefaultPluginContext

            application {
                routing {
                    sharedContext =
                        DefaultPluginContext(
                            kord = mockKord,
                            routing = this,
                            sqlite = runtimeSqlite,
                            interactionRouter = router.scopedForPlugin(plugin.name),
                            env = EnvReader.of("BASE_URL" to "https://short.test/s/"),
                        )
                    runBlocking {
                        plugin.initialize(sharedContext)
                    }
                }
            }

            startApplication()

            assertEquals(HttpStatusCode.OK, client.get("/shorten").status)

            plugin.shutdown()
            router.unregisterPlugin(plugin.name)

            assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/shorten").status)
            assertEquals(
                HttpStatusCode.ServiceUnavailable,
                client
                    .post("/api/shorten") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"longUrl":"https://kotlinlang.org"}""")
                    }.status,
            )
            assertEquals(
                0,
                runtimeSqlite.read { UrlEntries.selectAll().toList().size },
                "Disabled Curtly gate must short-circuit before mutating DB",
            )

            // Re-enable on the same Routing instance without duplicate route failure
            plugin.initialize(sharedContext)
            assertEquals(HttpStatusCode.OK, client.get("/shorten").status)
        }
}
