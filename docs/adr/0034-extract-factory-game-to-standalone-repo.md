# Extract Factory Game to Standalone Repository

Status: accepted

## Context
Factory Game was initially developed inside Luna as `:libs:factory-game` and `FactoryGamePlugin` (ADRs 0031–0033). Moving Factory Game to an interactive graphical experience via **Discord Activity** (Embedded App SDK) requires a web frontend toolchain, OAuth2/WebSocket game server, and independent runtime/memory budgets that diverge sharply from Luna's lightweight Kotlin Discord Gateway bot (`-Xmx384m`). Meanwhile, Factory Game already has zero shared database tables or domain logic with Luna.

## Decision
1. **Extract Factory Game into `0oWoodenDooro0/FactoryGame`**:
   - Move `:libs:factory-game`, `docs/factory-game/`, and Factory Game glossary/design specifications into the standalone repository `0oWoodenDooro0/FactoryGame` (as `:core` under package `factory.*`).
2. **Remove Factory Game from Luna**:
   - Remove `:libs:factory-game`, `src/main/kotlin/luna/factory/`, `src/test/kotlin/luna/factory/`, `docs/factory-game/`, `luajava` dependencies, `FactoryGamePlugin` ServiceLoader registration, `PLUGINS_FACTORY_GAME_ENABLED`, `FACTORY_GAME_DB_PATH`, and Factory Game entries in `GLOSSARY.md` and `Dockerfile`.
   - Mark ADRs 0032 and 0033 as superseded by this ADR.
3. **Retain Generic `PluginContext` Seams from ADR 0031**:
   - Keep `InteractionRouter`, `pluginScope`, and `dataDir` in `luna.plugin`, as they are reusable Luna plugin infrastructure independent of Factory Game. Mark ADR 0031 as partially superseded.
