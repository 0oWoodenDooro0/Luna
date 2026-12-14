# Discord Runtime Plugin Toggle and SQLite Plugin State

Status: accepted (supersedes ADR-0018 Decisions 5 & 6 on `PLUGINS_<NAME>_ENABLED`)

## Context
Previously (ADR-0018 Decisions 5 & 6), `Luna Host` enabled or disabled `Luna Plugin` modules strictly at process startup via environment variables (`PLUGINS_<NAME>_ENABLED`, defaulting to `false`). Changing which plugins are active required editing `.env`, updating container deployments, and restarting the bot process, creating operational friction for single-instance and Docker deployments while splitting runtime state between environment variables and `SQLite Runtime`.

## Decision
1. **SQLite as the Single Source of Truth (`Plugin State Store`)**:
   - Persist per-plugin enabled/disabled state in `Luna Host`'s shared `SQLite Runtime` (`plugin_states` table in `luna.db`, keyed by canonical plugin `name`, storing `enabled`, `updated_at`, and `updated_by`).
   - All discovered `Luna Plugin` modules default to **disabled (`false`)** when no row exists in `Plugin State Store`.
   - Remove `PLUGINS_<NAME>_ENABLED` from runtime resolution, `.env.example`, `EnvSchemaAuditor.defaultFallbackSchema()`, `LunaPlugin.defaultEnabled`, and Gradle `lintCodingStandards` Rule 5 plugin-name auto-scanning. Existing deployments with leftover `PLUGINS_*_ENABLED` keys in `.env` continue to start and emit non-fatal `[CONFIG_DRIFT]` warnings via `auditDrift`.

2. **Fail-Closed `Bot Operator` Allowlist (`LUNA_ADMIN_DISCORD_USER_IDS`)**:
   - Introduce `LUNA_ADMIN_DISCORD_USER_IDS` (comma-separated Discord Snowflake User IDs, strictly validated via `EnvReader` with fail-fast `ConfigValidationException` on malformed IDs).
   - Host-level administrative slash commands authorize strictly against `LUNA_ADMIN_DISCORD_USER_IDS` and fail closed (deny all users) when unset or empty, independent of Discord guild permissions (`Administrator` / `ManageGuild`) and `ERROR_NOTIFY_DISCORD_USER_IDS`.

3. **Global Runtime Hot-Toggle Lifecycle in `PluginLoader` & `InteractionRouter`**:
   - Retain all discovered `Luna Plugin` instances in `PluginLoader` and serialize lifecycle transitions (`enablePlugin`, `disablePlugin`, startup, shutdown) with a coroutine `Mutex`.
   - Scope each plugin's `InteractionRouter` registrations under its plugin identity so disabling a plugin immediately unregisters its slash command, button, select menu, and modal routes—while recording disabled slash command names so stale cached client invocations receive an Ephemeral disabled notice rather than silent non-response.
   - **Disabling a plugin** at runtime calls `plugin.shutdown()`, cancels its `pluginScope` (stopping Kord event listeners and background loops), unregisters its `InteractionRouter` routes, best-effort removes its Discord global slash commands, and persists `enabled = false` in `Plugin State Store`.
   - **Enabling a plugin** at runtime creates a fresh `pluginScope`, runs `plugin.initialize(scopedContext)` and `plugin.start()`, and persists `enabled = true` only after both succeed. If either fails, `PluginLoader` rolls back (best-effort `shutdown()`, cancels `pluginScope`, unregisters any partial routes), preserves `enabled = false` in SQLite, and surfaces the failure message to the operator.
   - HTTP-backed plugins (`CurtlyPlugin`) mount Ktor routes once on first activation and guard requests with a runtime activation gate returning `503 Service Unavailable` when disabled, restoring traffic on re-enable without duplicate Ktor route registration.

4. **Host-Level `/plugin` Slash Command**:
   - Register `/plugin` directly from `Luna Host` (always active regardless of plugin states) with two subcommands:
     - `/plugin list`: lists all discovered plugins, their current runtime state, and last update metadata.
     - `/plugin toggle <plugin> <enabled>`: enables or disables the chosen discovered plugin at runtime.
   - All `/plugin` responses are Ephemeral and emit structured `COMMAND`-layer `JsonLogger` audit events recording operator ID, plugin name, target state, and outcome.

## Considered Options & Deferred Scope
- **Retaining `PLUGINS_<NAME>_ENABLED` as a first-boot seed**: Rejected to avoid dual sources of truth and drift between `.env` and SQLite state; a single SQLite source with default-off plugins is simpler and predictable.
- **Per-guild plugin toggles**: Rejected because plugins such as `curtly` (Ktor HTTP routes), `chatter` (bot presence and daily schedule), and `mcp` manage host-wide resources that cannot be cleanly isolated per guild.
- **Reusing `ERROR_NOTIFY_DISCORD_USER_IDS` or Discord guild `Administrator`**: Rejected to separate observability alert recipients from host control privileges and prevent external guild admins from altering global host state.
- **Restart-required toggles**: Rejected in favor of hot-toggle lifecycle management so operators can enable/disable plugins without restarting containers.
- **Discord-triggered Docker `latest` image pull and self-restart**: Explicitly deferred out of scope for this change.
