package luna.core

import dev.kord.common.entity.Snowflake
import luna.config.ConfigValidationException
import luna.config.EnvReader

/**
 * Fail-closed Bot Operator allowlist configuration for host-wide Discord administrative commands.
 *
 * @property adminUserIds Authorized Discord operator user IDs (empty denies all users).
 */
data class AdminConfig(
    val adminUserIds: Set<Snowflake> = emptySet(),
) {
    val isConfigured: Boolean
        get() = adminUserIds.isNotEmpty()

    fun isAdmin(userId: Snowflake): Boolean = userId in adminUserIds

    companion object {
        const val ENV_KEY = "LUNA_ADMIN_DISCORD_USER_IDS"

        fun from(env: EnvReader): AdminConfig {
            val adminUserIds =
                env
                    .csv("LUNA_ADMIN_DISCORD_USER_IDS")
                    .map { rawId ->
                        val numericId =
                            rawId.toULongOrNull()?.takeIf { it > 0uL }
                                ?: throw ConfigValidationException(
                                    "Invalid configuration for $ENV_KEY: " +
                                        "expected comma-separated Discord Snowflake IDs, but got '$rawId'",
                                )
                        Snowflake(numericId)
                    }.toSet()

            return AdminConfig(adminUserIds = adminUserIds)
        }
    }
}
