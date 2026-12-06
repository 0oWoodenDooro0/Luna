package luna.core

import dev.kord.common.entity.Snowflake
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LunaWebhookRegistryTest {
    @BeforeEach
    fun setUp() {
        LunaWebhookRegistry.clear()
    }

    @Test
    fun `registers, checks contains, removes, and clears webhook IDs`() {
        val webhookId = Snowflake(123456789L)
        assertFalse(LunaWebhookRegistry.contains(webhookId), "Unregistered Snowflake must not be present")
        LunaWebhookRegistry.register(webhookId)
        assertTrue(LunaWebhookRegistry.contains(webhookId), "Registered Snowflake must be present")
        assertEquals(1, LunaWebhookRegistry.size)

        val numericId = 987654321L
        assertFalse(LunaWebhookRegistry.contains(numericId), "Unregistered numeric ID must not be present")
        LunaWebhookRegistry.register(numericId)
        assertTrue(LunaWebhookRegistry.contains(numericId), "Registered numeric ID must be present")
        assertTrue(LunaWebhookRegistry.contains(Snowflake(numericId)), "Numeric ID must match equivalent Snowflake")
        assertEquals(2, LunaWebhookRegistry.size)

        assertTrue(LunaWebhookRegistry.remove(webhookId), "Removing registered Snowflake must return true")
        assertFalse(LunaWebhookRegistry.contains(webhookId), "Removed Snowflake must no longer be present")
        assertEquals(1, LunaWebhookRegistry.size)

        LunaWebhookRegistry.register(1L)
        LunaWebhookRegistry.register(2L)
        assertEquals(3, LunaWebhookRegistry.size)

        LunaWebhookRegistry.clear()
        assertEquals(0, LunaWebhookRegistry.size)
        assertFalse(LunaWebhookRegistry.contains(numericId), "Cleared registry must not contain previous IDs")
        assertFalse(LunaWebhookRegistry.contains(1L), "Cleared registry must not contain newly added IDs")
    }

    @Test
    fun `thread-safe concurrent registration and lookup`() =
        runBlocking {
            val jobs =
                (1..100).map { id ->
                    async(Dispatchers.Default) {
                        LunaWebhookRegistry.register(id.toLong())
                        assertTrue(LunaWebhookRegistry.contains(id.toLong()))
                    }
                }
            jobs.awaitAll()
            assertEquals(100, LunaWebhookRegistry.size)
        }
}
