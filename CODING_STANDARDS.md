# Coding Standards (Judgment Calls)

Mechanical rules (bounded daemon collections, `.env.example` & `EnvSchema` parity, `allowedMentions`, no `System.getenv`, no test stubs in `src/main`, module boundaries, line/param limits, Kord guards, ChatterPlugin test isolation, UnattendedToolPolicy destructive MCP tool parity, no raw Kord mention flows) are enforced by `./gradlew lintCodingStandards`.

1. **Transient failure eviction**: Never cache transient external errors (429, timeouts, 5xx) as terminal failure states; evict immediately so retries can succeed while keeping terminal `DONE` states cached.
2. **Fail-open callers with observable degraded logs**: Isolate external library/API failures (e.g. `runCatching`) and log the underlying cause when degrading or timing out (pure local Kord property guards exempt).
3. **Discord context & payload limits**: Preserve user commentary alongside extracted link text. Truncate direct replies to <=2,000 chars with `...`; chunk webhook broadcasts across paragraph/line boundaries via `DiscordMessageChunker` without truncating.
4. **Composition-root wiring & seam isolation**: When adding a config-backed or runtime-injected constructor parameter with a default for tests, explicitly pass the runtime value at every production `*Plugin` / composition-root instantiation. Keep parallel vertical slices isolated in dedicated collaborators.
5. **Negative boundary & orthogonal flag tests**: Test rejection/boundary paths (caps, invalid inputs, spoofed formats, transient error retries, orthogonal feature-flag combinations) alongside happy paths.
