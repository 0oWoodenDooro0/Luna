# Factory Game Machine Isolation, Action Status Contract, and Player Docs

Status: accepted (amends ADR 0032)

## Context
ADR 0032 established Phase 1's Lua 5.4 runtime and fixed `5s` simulation tick, but injected shared base tables (`grid`, `station`, `base`, `market`) as globals into every machine, allowed `solar-panel` firmware to execute `station.rescue.dispatch()`, performed rover charging passively without station firmware, returned `{ ok, error }` alongside a `canDispatch()` precondition helper, and included full gameplay code examples in `docs/factory-game/`. These blurred machine ownership boundaries and handed players ready-made scripts instead of pure hardware specifications.

## Decision
1. **Strict Machine Isolation & `getComponent(id)` Read-Only Proxy**:
   - Each programmable `Machine` receives **only its own** top-level Lua package global (`rover` -> `rover`, `solar-panel-*` -> `solar`, `station` -> `station`). Shared base namespaces (`grid`, `base`, `market`) are no longer injected as globals.
   - Cross-machine and base-facility inspection goes exclusively through the global `getComponent(id)` function (accepting `"rover"`, `"station"`, `"solar-panel-<n>"`, `"grid"`, `"base"`, `"market"`; returning `nil` for unknown IDs).
   - A `Component Proxy` returned by `getComponent(id)` exposes **only read-only getter/query functions**. All action and setter functions are omitted from the proxy so attempting to invoke an action or setter on another component raises a Lua runtime error (`attempt to call a nil value`). Actions may only be executed by the owning machine's own firmware.

2. **Programmable Charging Station (`station`)**:
   - Promote `station` (singleton ID `"station"`, provisioned by default for every homestead and backfilled on load for existing homesteads) to a programmable `Machine`.
   - Replace passive auto-charging with an explicit Timed Hardware Action `station.charger.charge()` (`5s` / 1 tick, transferring up to `10 Wh/min` from `grid` to a rover within `5 m`) and keep `station.rescue.dispatch()` strictly owned by `station`.

3. **Uniform Action `status` Contract (No Precondition Gate Functions)**:
   - Hardware action functions (`rover.scanner.scan`, `rover.drill.mine`, `rover.cargo.unload`, `station.charger.charge`, `station.rescue.dispatch`) are always callable without separate `canX()` gate functions (removing `station.rescue.canDispatch()`).
   - Every action returns a Lua table carrying `status = "ok"` on success or a machine-readable snake_case status code on failure (`"low_battery"`, `"out_of_range"`, `"no_vein"`, `"vein_unscanned"`, `"cargo_full"`, `"cargo_mismatch"`, `"cargo_empty"`, `"storage_full"`, `"stranded"`, `"busy"`, `"rover_not_stranded"`, `"low_grid_battery"`, `"no_rover_in_range"`, `"rover_full"`), alongside action-specific payload fields (`revealed`, `item`, `mined`, `unloaded`, `transferred`). The legacy `ok` and `error` fields are removed.
   - Getters and setters (`get*`, `setAngle`, `setTarget`, `setThrottle`, `distanceTo`, `count`) retain their direct return values and may raise standard Lua type errors on invalid argument types.

4. **Player-Only Documentation Standard (`docs/factory-game/`)**:
   - Package docs (`docs/factory-game/packages/*.md`) document only player-needed operational rules, constants/limits, API index, function signatures, and `status` codes—no `## Example` sections, internal formulas, shop prices, or implementation jargon.
   - `docs/factory-game/lua-basics.md` documents only pure Lua 5.4 syntax, sandbox rules, `getComponent(id)`, and the action `status` rule—no game-API example snippets.

## Considered Options
- **Returning `{ status = "read_only" }` on remote action calls**: Rejected in favor of omitting actions/setters from `getComponent(id)` proxies so calling a non-existent capability fails fast with a standard Lua error.
- **Keeping `{ ok, error }` alongside `status`**: Rejected to keep one canonical status contract for every hardware action.
- **Keeping passive rover charging**: Rejected so `station` has a meaningful core automation loop (charging arriving rovers and dispatching rescue when stranded).
