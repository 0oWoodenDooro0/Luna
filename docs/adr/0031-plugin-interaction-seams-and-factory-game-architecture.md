# Plugin Interaction Seams and Factory Game Architecture

Status: partially superseded by ADR 0034 (PluginContext seams retained; Factory Game extracted)

## Context
Luna hosts independent features as `LunaPlugin` implementations discovered via `ServiceLoader` and wired through `PluginContext`. Integrating a continuous, interactive programmable factory game (`Factory Game`) exposed three structural gaps in `luna.plugin`:
1. Each plugin previously attached its own Kord `ChatInputCommandInteractionCreateEvent` listener and had no shared seam for `Button`, `SelectMenu`, or `ModalSubmit` custom-ID prefix routing.
2. `PluginContext` provided no managed `CoroutineScope`, forcing plugins with background loops to create and manually tear down their own `SupervisorJob` scopes.
3. `PluginContext` exposed only the shared `luna.db` `Database` handle with no standard `dataDir` path for plugins that require isolated SQLite stores or per-user artifacts.

Meanwhile, `Dockerfile` constrains the JVM to `-Xmx384m -XX:+UseSerialGC`, so the game's domain logic, Lua sandbox, and persistence must stay decoupled from Kord/Ktor and isolated from `luna.db`.

## Decision
1. **Backward-Compatible `PluginContext` Seams (`luna.plugin`)**:
   - Extend `PluginContext` with three default-backed capabilities so existing plugins remain source- and binary-compatible while new plugins adopt them immediately:
     - `interactionRouter: InteractionRouter`: centralized registration for Slash Commands (by root command name) and `Button`, `SelectMenu`, and `ModalSubmit` interactions (by `customId` prefix), attached once by `LunaHost` to `Kord` with duplicate-route collision detection.
     - `pluginScope: CoroutineScope`: a `SupervisorJob`-backed scope owned per plugin by `PluginLoader` and automatically cancelled during `shutdownPlugins()`.
     - `dataDir: Path`: the resolved persistent data directory (defaulting to `./.data`, matching the existing `./.data:/app/.data` mount) so plugins can open isolated SQLite files cleanly.
   - Track migrating the six existing plugins onto these seams in a dedicated follow-up GitHub issue rather than bundling unrelated plugin rewrites here.

2. **Isolated `:libs:factory-game` Module & Thin `FactoryGamePlugin`**:
   - Place all `Factory Game` domain models, simulation rules, `Machine Documentation Catalog`, and independent SQLite persistence (`./.data/factory-game.db`, overridable via `FACTORY_GAME_DB_PATH`) in a framework-independent Gradle subproject `:libs:factory-game` (zero Kord and zero Ktor dependencies), mirroring ADR 0030 (`:libs:ledger`).
   - Register a thin `FactoryGamePlugin` (`name = "factory-game"`) in the root app using `ServiceLoader`, gated by `PLUGINS_FACTORY_GAME_ENABLED` (default `false` in `.env.example` while Phase 1 gameplay is staged).
   - Expose `/factory` as the top-level slash command namespace, starting with `/factory docs [package]` backed directly by `:libs:factory-game`'s `Machine Documentation Catalog` so Discord output shares one source of truth with `docs/factory-game/lua-basics.md` (default Lua 5.4 basics) and `docs/factory-game/packages/*.md` (per-namespace package docs).

3. **Modular Machine & Hardware-Plugin Lua Model (Phase 1 Spec)**:
   - Every programmable `Machine` follows strict one-machine-one-file `Machine Firmware` (including each purchased Solar Panel having its own Lua file).
   - Machine capabilities are exposed through installed `Machine Module` namespaces rather than flat machine methods—specifically, Rover navigation lives under `rover.nav` with `rover.nav.setTarget(x, y)` and `rover.nav.setThrottle(throttle)` (`0.0..1.0`), where higher throttle yields higher speed at worse energy efficiency (`Wh/m` increases superlinearly with throttle).
   - Player scripts never call explicit `yield`, `wait`, `step`, or blocking `moveTo`; the engine manages scheduling transparently per tick / hardware call under Luna's `-Xmx384m` memory budget.
   - Ore veins deplete upon extraction (with a renewal/rescan path to prevent softlocks), and the weekly exchange demand table is shared server-wide.

## Considered Options & Deferred Scope
- **Rewriting all 6 existing plugins in this PR**: Deferred to a dedicated GitHub issue to keep the architectural seam PR focused and low-risk.
- **Sharing `luna.db` or placing game logic in `src/main/kotlin/luna/factory/`**: Rejected to avoid write-lock contention with Discord chatter/memory traffic and to allow standalone Lua sandbox stress tests in `:libs:factory-game`.
- **Full Phase 1 Lua sandbox, tick loop, and `/factory start|dashboard|edit` gameplay**: Explicitly deferred to the next implementation PR once these seams and machine specifications are merged.
