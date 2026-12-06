package luna.plugin

import dev.kord.core.Kord
import io.ktor.server.routing.Routing
import io.mockk.mockk
import luna.config.EnvReader
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class PluginContextTest {
    private fun createTestDb(): Database = mockk(relaxed = true)

    private fun createContext(env: EnvReader = EnvReader.of()): DefaultPluginContext =
        DefaultPluginContext(
            kord = mockk<Kord>(relaxed = true),
            routing = mockk<Routing>(relaxed = true),
            database = createTestDb(),
            env = env,
        )

    @Test
    fun `DefaultPluginContext defaults to empty EnvReader and exposes typed env accessors`() {
        val defaultContext = createContext()
        assertEquals(8080, defaultContext.env.port("PORT", 8080))
        assertEquals(false, defaultContext.env.boolean("CHATTER_ENABLED", false))

        val configuredContext =
            createContext(
                EnvReader.of(
                    mapOf(
                        "PORT" to "9090",
                        "BASE_URL" to "https://example.com",
                        "CHATTER_ENABLED" to "true",
                    ),
                ),
            )
        assertEquals(9090, configuredContext.env.port("PORT", 8080))
        assertEquals("https://example.com", configuredContext.env.string("BASE_URL"))
        assertEquals(true, configuredContext.env.boolean("CHATTER_ENABLED", false))
    }
}
