# Shared SQLite Runtime and Bounded WAL Connection Pool

Status: accepted

## Context

`Luna Host`, `Shared MCP Data Store` (`:libs:mcp-data`), and `Ledger Store` (`:libs:ledger`) previously opened SQLite via `Database.connect(url, driver, setupConnection)` in `exposed-jdbc` without a connection pool. Every `transaction(database)` call opened a new `DriverManager` connection, re-executed four PRAGMAs (`journal_mode=WAL`, `busy_timeout=5000`, `cache_size=-8000`, `mmap_size=0`), ran `File.exists()` and `SELECT load_extension(...)` for `vec0.so` in `Luna Host`, and closed the connection on exit—discarding SQLite's per-connection 8 MB page cache immediately. Meanwhile, most SQLite stores executed blocking JDBC calls directly on `Dispatchers.Default` or Ktor CIO workers, and `ChatterEmojiSqliteStore` carried an isolated `dbMutex` that could not coordinate writes with peer stores sharing `luna.db`.

## Decision

1. **Shared `:libs:sqlite` Module (`SQLite Runtime`)**:
   - Introduce `:libs:sqlite` (`luna.sqlite`) exposing `SqliteRuntime` and `SqliteConfig`, shared by `Luna Host`, `:libs:mcp-data`, `:libs:ledger`, and `mcp-server`.
   - Retire duplicated `setupConnection` PRAGMA blocks in `LunaHost`, `McpDatabase`, and `LedgerDatabase`, and remove `ChatterEmojiSqliteStore`'s isolated `dbMutex`.

2. **Zero-Dependency Bounded Split WAL Pool (`1 writer + lazy bounded readers`)**:
   - Implement a lightweight SQLite WAL pool without adding external pool dependencies or background housekeeper threads (targeting 1 GB RAM `e2-micro` hosts running `-Xmx384m` JVMs):
     - **1 persistent writer connection**, serialized in-process across all stores sharing a database via a coroutine `Mutex` (for `suspend` callers) and a single-slot writer checkout lock (coordinating `suspend` and `blocking` callers).
     - **Bounded lazily-allocated reader pool** (default `maxReaders = 2`), configured with `PRAGMA query_only=ON` so concurrent reads never contend with writers and total SQLite page cache stays strictly bounded (`(1 + maxReaders) × 8 MB`, typically `8–16 MB` at low concurrency).
   - Execute PRAGMAs (`journal_mode=WAL`, `busy_timeout=5000`, `cache_size=-8000`, `mmap_size=0`, `synchronous=NORMAL`) and fail-open `vec0.so` loading **once per physical connection** when created, warning at most once per `SqliteRuntime` instance if `vec0.so` is absent or fails to load.
   - Implement `Closeable` / `shutdown()` to run best-effort `PRAGMA optimize` on the writer and close all physical connections cleanly from `LunaHost.shutdown()` and `McpServerMain`'s shutdown hook.

3. **Suspend-First Store Boundary and Single `PluginContext` Seam**:
   - Expose `suspend fun <T> read(...)` and `suspend fun <T> write(...)` on `SqliteRuntime` that offload execution to `Dispatchers.IO`, plus `readBlocking` / `writeBlocking` strictly for synchronous initialization/schema setup.
   - Migrate coroutine-consumed SQLite stores and repositories across `Luna Host`, `:libs:mcp-data`, `:libs:ledger`, and `mcp-server` to `suspend` methods delegating through `SqliteRuntime` so blocking JDBC cannot leak onto `Dispatchers.Default` or Ktor CIO workers.
   - Replace `PluginContext.database: Database` with `PluginContext.sqlite: SqliteRuntime` as the sole database boundary, providing `SqliteRuntime.fromDatabase(database: Database)` as a lightweight adapter for H2/in-memory tests.

## Considered Options

- **HikariCP**: Rejected to avoid adding a third-party dependency and per-pool housekeeper threads across multiple databases (`luna.db` and `ledger.db`) on memory-constrained `e2-micro` instances, and because fail-open `vec0.so` loading still requires a custom connection wrapper.
- **Single shared connection (`max=1`)**: Rejected because longer read queries would serialize behind writes even though WAL natively supports concurrent readers.
- **Keep synchronous store interfaces and offload at callers**: Rejected because the off-`Default` invariant would leak out of the storage seam and regress whenever new callers invoke store methods from Kord/Ktor coroutines.

## Consequences

- **Positive**: Warm per-connection 8 MB SQLite page caches persist across transactions; per-transaction connection creation, repeated PRAGMAs, and repeated `dlopen(vec0.so)` are eliminated; `Dispatchers.Default` and Ktor CIO threads are no longer blocked by JDBC I/O; cross-store writes on `luna.db` serialize cooperatively before hitting SQLite's `busy_timeout`.
- **Negative / Trade-offs**: Migrating store interfaces (`ChatterMemoryStore`, `DailyScheduleStore`, `UrlStorage`, and MCP/Ledger repositories) to `suspend` updates test call sites to coroutine test blocks (`runTest`/`runBlocking`), and `SqliteRuntime` callers in tests should close runtimes or rely on temp directories cleanly.
