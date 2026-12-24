package luna.assistant.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import org.junit.jupiter.api.Test
import org.slf4j.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies the classpath `logback.xml` shipped with the assistant service: root level and the
 * `Exposed` logger default to quiet-by-default levels but stay overridable via environment
 * variables resolved by Joran at configuration time.
 */
class AssistantLogbackConfigTest {
    private fun configuredContext(vararg properties: Pair<String, String>): LoggerContext {
        val context = LoggerContext()
        context.start()
        properties.forEach { (name, value) -> context.putProperty(name, value) }
        val url = javaClass.getResource("/logback.xml")
        assertNotNull(url, "assistant classpath must ship a logback.xml")
        val configurator = JoranConfigurator()
        configurator.context = context
        configurator.doConfigure(url)
        return context
    }

    private fun LoggerContext.rootLevel(): Level? = getLogger(Logger.ROOT_LOGGER_NAME).level

    private fun LoggerContext.exposedLogger(): ch.qos.logback.classic.Logger = getLogger("Exposed")

    @Test
    fun `defaults keep root at INFO and Exposed at WARN`() {
        configuredContext().use { context ->
            assertEquals(Level.INFO, context.rootLevel(), "Root logger must default to INFO")

            val exposed = context.exposedLogger()
            assertEquals(Level.WARN, exposed.level, "Exposed logger must default to WARN")
            assertFalse(exposed.isDebugEnabled, "Exposed DEBUG must be disabled by default")
        }
    }

    @Test
    fun `EXPOSED_LOG_LEVEL raises Exposed to DEBUG without touching root`() {
        configuredContext("EXPOSED_LOG_LEVEL" to "DEBUG").use { context ->
            val exposed = context.exposedLogger()
            assertEquals(Level.DEBUG, exposed.level, "EXPOSED_LOG_LEVEL=DEBUG must raise Exposed")
            assertTrue(exposed.isDebugEnabled, "Exposed must emit DEBUG SQL when overridden")
            assertEquals(Level.INFO, context.rootLevel(), "Root logger must remain INFO")
        }
    }

    @Test
    fun `LOG_LEVEL raises root while Exposed stays at WARN unless overridden`() {
        configuredContext("LOG_LEVEL" to "DEBUG").use { context ->
            assertEquals(Level.DEBUG, context.rootLevel(), "LOG_LEVEL=DEBUG must raise root")

            val exposed = context.exposedLogger()
            assertEquals(Level.WARN, exposed.level, "Exposed must stay WARN unless EXPOSED_LOG_LEVEL is set")
            assertFalse(exposed.isDebugEnabled, "Exposed DEBUG must remain disabled without EXPOSED_LOG_LEVEL")
        }
    }

    @Test
    fun `both overrides compose independently`() {
        configuredContext(
            "LOG_LEVEL" to "WARN",
            "EXPOSED_LOG_LEVEL" to "DEBUG",
        ).use { context ->
            assertEquals(Level.WARN, context.rootLevel(), "LOG_LEVEL=WARN must lower root")
            assertEquals(Level.DEBUG, context.exposedLogger().level, "EXPOSED_LOG_LEVEL=DEBUG must still raise Exposed")
        }
    }
}

private inline fun <R> LoggerContext.use(block: (LoggerContext) -> R): R {
    try {
        return block(this)
    } finally {
        stop()
    }
}
