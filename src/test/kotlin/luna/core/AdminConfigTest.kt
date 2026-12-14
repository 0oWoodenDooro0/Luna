package luna.core

import dev.kord.common.entity.Snowflake
import luna.config.ConfigValidationException
import luna.config.EnvReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdminConfigTest {
    @Test
    fun `empty or unset LUNA_ADMIN_DISCORD_USER_IDS fails closed for all users`() {
        val unset = AdminConfig.from(EnvReader.of())
        assertFalse(unset.isConfigured, "Unset admin config must not be configured")
        assertEquals(emptySet(), unset.adminUserIds)
        assertFalse(unset.isAdmin(Snowflake(123456789012345678uL)), "Unset admin config must reject all users")

        val blank = AdminConfig.from(EnvReader.of("LUNA_ADMIN_DISCORD_USER_IDS" to "   "))
        assertFalse(blank.isConfigured, "Blank admin config must not be configured")
        assertFalse(blank.isAdmin(Snowflake(123456789012345678uL)), "Blank admin config must reject all users")
    }

    @Test
    fun `parses valid comma-separated Discord Snowflakes with deduplication`() {
        val config =
            AdminConfig.from(
                EnvReader.of("LUNA_ADMIN_DISCORD_USER_IDS" to " 111111111111111111 , 222222222222222222, 111111111111111111 "),
            )

        assertTrue(config.isConfigured, "Non-empty admin allowlist must be configured")
        assertEquals(
            setOf(Snowflake(111111111111111111uL), Snowflake(222222222222222222uL)),
            config.adminUserIds,
        )
        assertTrue(config.isAdmin(Snowflake(111111111111111111uL)), "Listed operator 1 must be authorized")
        assertTrue(config.isAdmin(Snowflake(222222222222222222uL)), "Listed operator 2 must be authorized")
        assertFalse(config.isAdmin(Snowflake(333333333333333333uL)), "Unlisted user must be rejected")
    }

    @Test
    fun `fails fast with ConfigValidationException on malformed or zero Snowflake IDs`() {
        val invalidInputs = listOf("not-a-snowflake", "0", "-42", "111111111111111111,abc")
        for (raw in invalidInputs) {
            val ex =
                assertThrows<ConfigValidationException> {
                    AdminConfig.from(EnvReader.of("LUNA_ADMIN_DISCORD_USER_IDS" to raw))
                }
            assertTrue(
                ex.message.orEmpty().contains("LUNA_ADMIN_DISCORD_USER_IDS"),
                "Validation error for '$raw' must name LUNA_ADMIN_DISCORD_USER_IDS, got: ${ex.message}",
            )
        }
    }
}
