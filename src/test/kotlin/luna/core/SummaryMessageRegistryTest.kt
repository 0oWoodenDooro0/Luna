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

class SummaryMessageRegistryTest {
    @BeforeEach
    fun setUp() {
        SummaryMessageRegistry.clear()
    }

    @Test
    fun `registers, checks contains, removes, and clears summary message IDs`() {
        val messageId = Snowflake(123456789L)
        assertFalse(SummaryMessageRegistry.contains(messageId), "Unregistered Snowflake must not be present")
        SummaryMessageRegistry.register(messageId)
        assertTrue(SummaryMessageRegistry.contains(messageId), "Registered Snowflake must be present")
        assertEquals(1, SummaryMessageRegistry.size)

        val numericId = 987654321L
        assertFalse(SummaryMessageRegistry.contains(numericId), "Unregistered numeric ID must not be present")
        SummaryMessageRegistry.register(numericId)
        assertTrue(SummaryMessageRegistry.contains(numericId), "Registered numeric ID must be present")
        assertTrue(SummaryMessageRegistry.contains(Snowflake(numericId)), "Numeric ID must match equivalent Snowflake")
        assertEquals(2, SummaryMessageRegistry.size)

        assertTrue(SummaryMessageRegistry.remove(messageId), "Removing registered Snowflake must return true")
        assertFalse(SummaryMessageRegistry.contains(messageId), "Removed Snowflake must no longer be present")
        assertEquals(1, SummaryMessageRegistry.size)

        assertTrue(SummaryMessageRegistry.remove(numericId), "Removing registered numeric ID must return true")
        assertFalse(SummaryMessageRegistry.contains(numericId), "Removed numeric ID must no longer be present")
        assertEquals(0, SummaryMessageRegistry.size)

        SummaryMessageRegistry.register(1L)
        SummaryMessageRegistry.register(2L)
        SummaryMessageRegistry.register(3L)
        assertEquals(3, SummaryMessageRegistry.size)

        SummaryMessageRegistry.clear()
        assertEquals(0, SummaryMessageRegistry.size)
        assertFalse(SummaryMessageRegistry.contains(1L), "Cleared registry must not contain previously registered IDs")
    }

    @Test
    fun `thread-safe concurrent registration and lookup`() =
        runBlocking {
            val jobs =
                (1..100).map { id ->
                    async(Dispatchers.Default) {
                        SummaryMessageRegistry.register(id.toLong())
                        assertTrue(SummaryMessageRegistry.contains(id.toLong()))
                    }
                }
            jobs.awaitAll()
            assertEquals(100, SummaryMessageRegistry.size)
        }

    @Test
    fun `evicts eldest entry when capacity limit is exceeded`() {
        val customRegistry = BoundedSummaryRegistry(maxEntries = 3)
        customRegistry.register(101L)
        customRegistry.register(102L)
        customRegistry.register(103L)
        assertEquals(3, customRegistry.size)
        assertTrue(customRegistry.contains(101L))

        // Adding 4th element should evict the eldest (101L)
        customRegistry.register(104L)
        assertEquals(3, customRegistry.size)
        assertFalse(customRegistry.contains(101L))
        assertTrue(customRegistry.contains(102L))
        assertTrue(customRegistry.contains(103L))
        assertTrue(customRegistry.contains(104L))
    }

    @Test
    fun `structural summary content detection identifies keywords and prefixes`() {
        assertTrue(SummaryRegistry.isSummaryContent("TL;DR: This is a summary"))
        assertTrue(SummaryRegistry.isSummaryContent("TL;DR"))
        assertTrue(SummaryRegistry.isSummaryContent("  TL;DR: with leading whitespace"))
        assertTrue(SummaryRegistry.isSummaryContent("這段對話的重點摘要如下："))
        assertTrue(SummaryRegistry.isSummaryContent("Previous summary from discussion"))
        assertFalse(SummaryRegistry.isSummaryContent("Hello everyone, how are you?"))
        assertFalse(SummaryRegistry.isSummaryContent("I don't think that's right"))
    }
}
