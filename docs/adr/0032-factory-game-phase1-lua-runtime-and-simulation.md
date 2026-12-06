# Factory Game Phase 1 Lua Runtime, Simulation Scheduling, and World Boundaries

Status: superseded by ADR 0034

## Context
ADR 0031 established `:libs:factory-game`, `FactoryGamePlugin`, and the Phase 1 `Machine` specifications (`docs/factory-game/machines/*.md`). Implementing playable Phase 1 gameplay under Luna's `-Xmx384m -XX:+UseSerialGC` container (`eclipse-temurin:17-jre-jammy`, `amd64`/`arm64` glibc) requires four hard-to-reverse runtime and gameplay decisions:
1. Choosing a JVM-compatible Lua VM capable of running 20 players × multiple programmable machines concurrently with `while true do ... end` scripts and no user-facing `yield`/`wait`/`step` primitives.
2. Defining how time-consuming hardware actions (`scan`, `mine`, `unload`) and tight control loops share a fixed simulation tick without starving other machines or allowing single-tick instant mining.
3. Defining simulation persistence and restart semantics so bot restarts neither lose player progress nor trigger offline catch-up storms.
4. Scoping multi-guild world boundaries, weekly exchange rotation, ore vein replenishment, and Discord firmware editing UX.

## Decision
1. **Native Lua 5.4 Runtime via `party.iroiro.luajava` (`4.1.0`)**:
   - Embed Lua 5.4 in `:libs:factory-game` using `party.iroiro.luajava:lua54` + `party.iroiro.luajava:lua54-platform` (`natives-desktop`, supporting Linux x86_64/arm64 glibc, macOS, and Windows).
   - Run each programmable `Machine` in a sandboxed Lua 5.4 coroutine (C-stack coroutine, zero Java OS threads per machine) with only safe standard libraries (`math`, `string`, `table`, pure base helpers) and that machine's `Machine Module` namespaces—strictly omitting `io`, `os`, `debug`, `package`, `load`, `loadfile`, and `dofile`.
   - Enforce a strict pre-integration gate: a stress test in `:libs:factory-game` verifying 20 players × multiple machines (including tight idle loops and syntax/runtime errors) under bounded memory and per-tick latency.

2. **Fixed 5-Second Simulation Tick & Timed Hardware Action Coroutine Scheduling**:
   - Advance all active bases on a fixed `5 second` (`dt = 5/60` min) simulation tick, integrating solar output, base battery net flow, charging station transfer, and rover movement continuously.
   - Hardware actions with world side effects consume simulated time via transparent coroutine yielding:
     - `rover.scanner.scan()`: `5s` (1 tick)
     - `rover.drill.mine()`: `10s` (2 ticks)
     - `rover.cargo.unload()`: `5s` (1 tick)
   - Preconditions (range, energy, cargo/storage capacity) are validated immediately upon call; invalid calls return `{ ok = false, error = ... }` immediately with zero energy or time spent. Valid calls deduct energy up front, pause rover movement for the action duration, and resume the coroutine with `{ ok = true, ... }` once the duration elapses.
   - Instant queries/setters (`setTarget`, `setThrottle`, `setAngle`, `get*`) do not force a yield; instead, a native `lua_sethook` instruction-count budget (`10,000` instructions per tick) transparently yields `while true` loops to the next tick, marking pure no-op busy loops as throttled without crashing the VM.

3. **Periodic Snapshot Persistence with Resume-in-Place Restart**:
   - Persist player bases, machines, firmware source, ore veins, storage slots, and exchange state in `./.data/factory-game.db` every `60 seconds` and immediately on player-initiated mutations (firmware edits, trades, purchases, rescue, rescan).
   - On bot restart, reload state snapshots and restart each machine's Lua coroutine from its persisted firmware in place—**no offline catch-up simulation**—preventing restart CPU spikes and surprise rover stranding.

4. **Guild-Scoped Worlds, Schedules, and Dual-Track Discord Firmware Editing**:
   - Scope player bases and the `Weekly Exchange` by `guildId` (independent 2D homestead per `(guildId, userId)`; shared weekly exchange demand table per `guildId`). Gameplay subcommands require a guild context; `/factory docs` remains available everywhere.
   - Rotate each guild's `Weekly Exchange` deterministically on real-world Monday `00:00 UTC+8`, publishing **6 randomized ore orders** (single ore type, random quantity `5–30`, and randomized credit reward). Order fulfillment, rescue dispatch, and manual sector rescan are deferred to future programmable control rather than exposed as manual Discord buttons or slash commands.
   - Replenish each player's ore veins every **1 game week** (`7 game days = 140 minutes`): prune depleted veins (`remaining == 0`) and spawn fresh unknown veins in unoccupied coordinates back up to `12` while preserving active partially-mined veins.
   - Support dual-track firmware editing in Discord: interactive **Modal** editing (pre-filled with current firmware, up to 4,000 chars) **and** `.lua` file attachment upload via `/factory edit machine:<id> file:<attachment>` (UTF-8, up to 64 KB) for external IDE users, both running syntax validation before hot-restarting the machine coroutine.

## Considered Options & Deferred Scope
- **Pure-JVM `org.luaj:luaj-jse`**: Rejected because `LuaThread` allocates one JVM OS thread per coroutine (100+ threads for 20 players) under `-Xmx384m`, unless abandoning the `while true` spec.
- **Pure-JVM `org.squiddev:cobalt`**: Viable non-OS-thread alternative, but requires adding a third-party Maven repository (`maven.squiddev.cc`) and is pinned to Lua 5.2 rather than Lua 5.4.
- **Offline catch-up simulation on restart**: Rejected to avoid startup latency storms and unexpected battery depletion/stranding while the bot is offline.
- **M2–M4 features** (`/clone`, `/push`, EmmyLua `.d.lua` generation, dynamic PNG map rendering, shared `lib/` modules): Explicitly deferred per `docs/factory-game/README.md`.
