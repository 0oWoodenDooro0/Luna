# ADR-0039: Decoupled Personal Assistant with LINE Adapter, Per-User MCP Isolation, and Three-Layer Personal Memory

- **Status**: Accepted
- **Date**: 2026-12-15

## Context
Luna currently runs two decoupled services: `Luna Host` (Discord bot hosting `Summary Pipeline`, `Chatter Pipeline`, and admin slash commands) and `Decoupled MCP Server` (`mcp-server`, exposing per-user isolated `ledger`, `portfolio`, and `discord_webhook` tools over HTTP JSON-RPC and OAuth 2.0). We want to add a Gemini-powered `Personal Assistant` accessible via LINE Bot first—with future support for additional entrypoints such as Discord—whose primary capability is operating each user's isolated MCP tools while supporting persistent chat history, personal long-term memory, and predictable context token accounting.

Two platform constraints shape the design:
1. **LINE Messaging API does not expose historical chat retrieval**: bots receive events solely via webhooks going forward, `replyToken` is single-use and short-lived (recommended < 1 minute), and bots cannot delete user-sent messages containing pasted secrets.
2. **Existing AI and memory code is partially Discord-coupled**: `GeminiInteractionClient` lives inside the root Discord app and references `AiTraceDiscordContext`, while `Chatter Pipeline` memory is scoped to Discord guilds/channels.

## Decision

1. **Standalone Channel-Agnostic Module (`assistant`) & Shared `:libs:gemini`**:
   - Extract Discord-free Gemini clients (`GeminiInteractionClient`, `GeminiInteractionToolLoop`, `GeminiEmbeddingClient`, `GeminiHttpClientFactory`, `GeminiModels`, and generic trace interfaces) into a shared `:libs:gemini` library module so `Luna Host` and `Personal Assistant` share the same Interactions API engine without sharing Kord/Discord dependencies.
   - Implement `Personal Assistant` as a dedicated Gradle application module (`assistant`) and independent Docker service (default port `8082`) with zero compile-time dependency on Kord/Discord or `mcp-server` internals (`:libs:ledger`, `:libs:portfolio`).
   - Isolate messaging platform logic behind a `Channel Adapter` boundary (`LineChannelAdapter` as the MVP implementation supporting 1-on-1 direct chat with text and image inputs, HMAC-SHA256 `X-Line-Signature` verification, immediate `200 OK` webhook acknowledgment, loading animation, reply-to-push fallback, and 5,000-character message chunking). Future Discord or other entrypoints plug into the same `Channel Adapter` seam.

2. **Platform-Independent Identity (`Assistant Principal` + `Channel Identity`)**:
   - Store all assistant state (transcripts, summaries, `Personal Memory`, and `MCP Server Binding` records) under an internal UUID `assistantUserId` (`Assistant Principal`).
   - Map platform user IDs (`channel`, `external_user_id`) via a `channel_identities` table. On first LINE interaction, `Personal Assistant` provisions an `Assistant Principal` linked to `line:<lineUserId>`. Future channels can link to an existing `Assistant Principal` via one-time account linking codes or remain isolated.

3. **Assistant-as-MCP-Client with Strict Per-Principal Isolation & `Magic Link Binding`**:
   - `Personal Assistant` connects to MCP servers strictly as an HTTP JSON-RPC MCP client (`POST /mcp` `tools/list` and `tools/call`) and presents discovered tools to Gemini as standard `function` declarations executed locally through `GeminiInteractionToolLoop`. User MCP credentials never leave our server (never passed to Google's Gemini API), and internal Docker traffic (`http://mcp-server:8081/mcp`) stays private.
   - Each `Assistant Principal` may bind up to 5 named `MCP Server Binding` entries (supporting OAuth 2.0 `client_credentials` + automatic `refresh_token` rotation as supported by `mcp-server`, or static Bearer tokens), encrypted at rest with AEAD (AES-256-GCM). Tool names exposed to Gemini are namespaced (`mcp__<alias>__<tool>`) to avoid collisions across servers. Unbound principals receive zero MCP tools and never share global credentials.
   - Credentials are collected via `Magic Link Binding` (short-lived, single-use `/bind/{token}` HTTPS web form served by `assistant` that validates connectivity via `tools/list` before persisting encrypted credentials), avoiding plaintext secret retention in LINE chat logs. Day-to-day management (`/mcp list`, `/mcp toggle`, `/mcp remove`, `/mcp test`) runs via LINE commands.
   - Apply SSRF protection on user-supplied MCP URLs (blocking private/link-local/metadata ranges by default) with an operator-configured allowlist for trusted internal endpoints such as `http://mcp-server:8081/mcp`.
   - Provide a Discord-independent admin CLI subcommand in `mcp-server` to provision `McpClientRecord` credentials for users who do not use Discord, and widen `mcp_clients.user_id` beyond 32 characters to accommodate non-Discord IDs (e.g., 33-character LINE user IDs).
   - Non-destructive and standard write MCP tools execute directly for conversational fluidity; system instructions require explicit user confirmation before invoking destructive tools (`delete_*`, etc.).

4. **Three-Layer Personal Memory & `Token-Budgeted Context Assembly`**:
   - Persist all user turns, assistant replies, image text placeholders/descriptions (original image bytes are not persisted long-term), and compact tool execution summaries (tool name, key arguments, truncated output) in an independent SQLite database (built on `:libs:sqlite` `SqliteRuntime` WAL pool), partitioned by `assistantUserId`.
   - Assemble each Gemini turn locally under a configurable input token budget (default `24,000` tokens) with bounded quotas: `System Prompt (~1k)` + `Personal Memory Top-K (~2k)` + `Rolling Context Summary (~2k)` + `Recent Uncompressed Turns (remaining budget)`.
   - Use Gemini Interactions API `previous_interaction_id` only within a single turn's bounded multi-step tool loop (max 6 steps); cross-turn history is always client-owned so tool outputs stay compact and deletions/edits take effect immediately.
   - Estimate token counts conservatively on ingest (CJK ~1.5–2 chars/token, Latin ~4 chars/token, image ~1,000 tokens) and calibrate against Gemini's returned `usage` prompt token counts. Trigger asynchronous rolling summarization when uncompressed context exceeds 70% of the working budget, exceeds 20 turns, or after >2 hours of inactivity (or immediately via `/new`).
   - Maintain a `Personal Memory` layer backed by SQLite FTS5 + `sqlite-vec` (fail-open to FTS5-only when `vec0.so` or embeddings are unavailable), updated both by background distillation and built-in local Gemini tools (`memory_save`, `memory_search`, `memory_forget`, `history_search`), plus user commands (`/history`, `/memory`, `/new`, `/help`). Serialize message processing per `assistantUserId` to prevent concurrent context races.

## Considered Options & Deferred Scope
- **Direct in-process calls to `:libs:ledger` / `:libs:portfolio`**: Rejected because it couples the assistant to `mcp-server` internals, duplicates tool schemas/validation, introduces cross-container SQLite write contention, and prevents users from attaching external HTTP MCP servers.
- **Gemini cloud-native `mcp_server` tool execution**: Rejected because it would require exposing internal MCP servers publicly and transmitting per-user Bearer tokens to Google's API servers.
- **Gemini server-side `previous_interaction_id` across sessions**: Rejected due to server-side retention limits, inability to prune bulky tool payloads or deleted memories, and opaque token growth.
- **Inline LINE chat commands for entering MCP secrets**: Rejected because LINE bots cannot delete user messages, permanently exposing secrets in user chat history.
- **Hard LINE Quick Reply confirmation on every MCP write**: Rejected for MVP to preserve smooth natural-language and receipt-photo logging UX; destructive confirmation is handled conversationally.
- **LINE group chat support, Discord DM `Channel Adapter`, and cross-channel account linking flow**: Explicitly deferred to follow-up iterations once the LINE 1-on-1 MVP is shipped; the `Assistant Principal` + `Channel Identity` + `Channel Adapter` seams are established now so those additions require no schema migration.

## Amendments

### 2026-12-15: Opt-In Built-In Luna MCP Auto-Provisioning & Explicit History Framing
- **Built-in Luna `mcp-server` auto-provisioning**: While external/custom MCP servers continue to use `Magic Link Binding` (`/mcp add`), operators may enable out-of-the-box access to the co-deployed Luna `Decoupled MCP Server` (e.g., `LedgerPlugin` / `PortfolioPlugin`) for every `Assistant Principal` by setting `MCP_INTERNAL_PROVISION_SECRET` (shared secret, >= 32 chars) and optionally `ASSISTANT_BUILTIN_MCP_URL` (default `http://mcp-server:8081/mcp`) and `ASSISTANT_BUILTIN_MCP_ALIAS` (default `luna`).
  - `mcp-server` exposes `POST /internal/clients/provision`, disabled (`404`) when `MCP_INTERNAL_PROVISION_SECRET` is blank and otherwise guarded by constant-time Bearer authentication.
  - On a principal's first turn (while `builtin_mcp_provisioned = false`), `assistant` calls `POST /internal/clients/provision` for `<channel>:<externalUserId>` (e.g. `line:U...`), receives dedicated per-user OAuth 2.0 `client_credentials`, persists them as an encrypted `MCP Server Binding` under the built-in alias, and marks `builtin_mcp_provisioned = true` so subsequent `/mcp toggle` or `/mcp remove` user choices are respected.
  - Strictly preserves per-user isolation (every principal gets distinct OAuth credentials and a distinct `ownerId` partition in `Ledger Store` / `Portfolio Store`; zero shared user credentials) and module boundaries (communication remains strictly HTTP JSON-RPC + OAuth; `:assistant` retains zero compile-time dependency on `:mcp-server` or `:libs:ledger`).
  - Existing manually managed `mcp_clients` rows for the same `user_id` are never overwritten (`409 Conflict`).
- **Explicit multi-turn prompt delimitation**: When client-owned recent conversation history is included in a Gemini Interactions API turn, `PersonalAssistantEngine` frames prior turns inside `<conversation_history>...</conversation_history>` and the live turn inside `<current_user_message>...</current_user_message>` (with inline images placed before text) so the model never confuses the live user turn with prior history.
