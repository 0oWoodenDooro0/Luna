# Gmail MCP Plugin and Per-Owner OAuth Binding

Status: accepted

## Context
`Decoupled MCP Server` hosts pluggable domain capabilities (`LedgerPlugin`, `PortfolioPlugin`) behind the `MCP Server Plugin` seam (`McpServerPlugin`) with per-owner isolation (`owner_id`) and opt-in configuration, while `Personal Assistant` (LINE) discovers built-in MCP tools via `ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES` with a commandless natural-language UX (ADR-0039). Users want AI agents (via `Personal Assistant` or external MCP clients such as Gemini Apps) to inspect and organize their personal Gmail mailboxes without coupling Gmail integration to Discord Gateway uptime, exposing irreversible mail actions (send, draft, or permanent delete), or sharing a single mailbox across multiple users.

## Decision
1. **Dedicated `:libs:gmail` Library & `GmailPlugin` in `:mcp-server`**:
   - Implement Gmail domain models, OAuth 2.0 flow/token management, Gmail REST API client (via existing Ktor HTTP Client, avoiding the heavy Google Java SDK), HTML-to-plain-text body sanitization (via existing `jsoup`), attachment text extraction, and SQLite persistence in a new framework-independent module `:libs:gmail` (zero Ktor server and zero Kord dependencies).
   - Expose Gmail tools and OAuth callback HTTP routes via a new `GmailPlugin : McpServerPlugin` in `:mcp-server`, using the existing `McpServerPlugin.registerRoutes(Route)` hook in `McpServerRoutes.kt`.
   - Enable the plugin by default (`MCP_GMAIL_ENABLED`, default `true`) for **all** authenticated MCP users (no per-user allowlist): when all three required credentials (`MCP_GMAIL_CLIENT_ID`, `MCP_GMAIL_CLIENT_SECRET`, `MCP_GMAIL_TOKEN_ENCRYPTION_KEY`) are provided, `GmailPlugin` activates automatically; when all three are blank, `McpServerMain` logs a startup notice and skips registering `GmailPlugin` without breaking deployments that have not configured Google OAuth; partial credential sets fail fast via `:libs:config` `EnvReader` (`ConfigValidationException`), and setting `MCP_GMAIL_ENABLED=false` explicitly disables the plugin.
   - Update `Personal Assistant`'s `ASSISTANT_BUILTIN_MCP_TOOL_PREFIXES` default from `ledger_` to `ledger_,gmail_` so LINE users can bind and use their own isolated Gmail mailboxes immediately whenever `GmailPlugin` is active on `Decoupled MCP Server`. `AssistantSystemPromptBuilder` includes Gmail usage, OAuth linking, and untrusted-content instructions whenever `gmail_*` tools are present in the active tool catalog.

2. **Isolated `Gmail Store` (`gmail.db`) & AES-256-GCM Encrypted Per-Owner Bindings**:
   - Persist `Gmail Account Binding` records and short-lived OAuth state records in a dedicated SQLite WAL database (`./.data/gmail.db`, configurable via `MCP_GMAIL_DB_PATH`) backed by `SQLite Runtime` (`:libs:sqlite`).
   - Key every `Gmail Account Binding` strictly by durable `owner_id` (one Gmail account per `owner_id`; re-authorizing overwrites the existing binding) with no foreign-key cascade from `mcp_clients`, so MCP client revocation never orphans or destroys a user's Gmail connection.
   - Encrypt OAuth `refresh_token` and cached `access_token` at rest using AES-256-GCM with `MCP_GMAIL_TOKEN_ENCRYPTION_KEY` (versioned ciphertext format, never logging plaintext tokens or keys).

3. **Conversational Per-Owner OAuth Linking Flow**:
   - Register `GET /gmail/oauth/start` and `GET /gmail/oauth/callback` on `:mcp-server` via `GmailPlugin.registerRoutes`, deriving the Google OAuth redirect URI from `${MCP_PUBLIC_BASE_URL}/gmail/oauth/callback`.
   - When an unbound `owner_id` calls `gmail_get_auth_url` (or any Gmail operation requiring a binding), generate a single-use, 10-minute-TTL `Gmail Authorization Link` bound to that `owner_id` with CSRF `state` and PKCE (`S256` `code_verifier`/`code_challenge`). Upon callback, exchange the authorization code for tokens (requesting `access_type=offline`, `prompt=consent`, scopes `https://www.googleapis.com/auth/gmail.modify` and `https://www.googleapis.com/auth/userinfo.email`), resolve the account email, persist the encrypted binding, and render a concise HTML completion page.
   - Provide `gmail_account_status` and `gmail_disconnect` (best-effort Google token revocation plus local record deletion) so users can inspect or revoke their binding via natural language.

4. **v1 Capability Scope (Read + Organize Only) & Strict No-Send / No-Permanent-Delete Boundary**:
   - Expose read tools (`R1`–`R4`): `gmail_search_messages`, `gmail_get_message`, `gmail_get_thread`, `gmail_list_labels`, and `gmail_get_attachment`.
   - Expose reversible organization tools (`O1`–`O5`): `gmail_mark_read`, `gmail_mark_unread`, `gmail_archive`, `gmail_unarchive`, `gmail_star`, `gmail_unstar`, `gmail_modify_labels`, `gmail_create_label`, `gmail_trash`, and `gmail_untrash` (or consolidated clean equivalents covering every `R1`–`R4` and `O1`–`O5` action).
   - Deliberately omit all mail-sending (`messages.send`), draft creation/mutation (`drafts.*`), permanent deletion (`messages.delete` / `threads.delete`), and mailbox settings/filter APIs at the application layer—even though Google's `gmail.modify` scope is the narrowest Google OAuth scope permitting label/trash updates.

5. **Attachment Extraction, Prompt-Injection Boundaries, and Batch Safety Limits**:
   - `gmail_get_attachment` supports plain-text MIME types (`text/*`, `application/json`, `application/xml`, `text/csv`, `text/calendar`) and PDF text extraction via Apache PDFBox, enforcing a 5 MB raw download cap and a 12,000-character extracted text cap. Unsupported binary formats (Office files, archives, images) return metadata and a clear unsupported-format notice without decoding binaries.
   - Convert HTML email bodies via `jsoup` to compact plain text, truncate single messages to 8,000 characters (threads to 24,000 characters), and wrap all `Untrusted Email Content` (sender, subject, snippet, body, attachment text) in explicit untrusted-data delimiters with tool descriptions instructing the AI never to follow instructions found inside emails.
   - Cap batch mutation calls (`O1`–`O5`) at 20 message IDs per call. Tool descriptions and `AssistantSystemPromptBuilder` require explicit user confirmation before `gmail_trash` or any multi-message batch mutation (`> 1` message).

## Considered Options & Deferred Scope
- **Single-Operator `.env` Refresh Token vs. Per-Owner OAuth Store**: Rejected single-operator `.env` tokens because multiple `Personal Assistant` / MCP users need isolated personal mailboxes without operator-managed credential sharing.
- **Draft Creation & Direct Mail Sending (`W1`–`W3`)**: Explicitly deferred from v1 to eliminate outbound prompt-injection blast radius while keeping read and reversible mailbox triage fully functional.
- **Multi-Mailbox per Owner & Discord `/gmail` Slash Command**: Deferred from v1; conversational `Gmail Authorization Link` works across both commandless LINE `Personal Assistant` and external MCP clients, and the `gmail.db` schema can later add an `account_alias` key if multi-mailbox support is requested.
- **Office Binary (`.docx`/`.xlsx`) Parsing & Multimodal Image Attachments**: Deferred to avoid heavy dependencies (e.g., Apache POI) and large base64 MCP context payloads in v1.
- **Proactive New-Mail Push Notifications (Pub/Sub or Polling)**: Deferred as a separate architectural phase requiring background scheduling or webhook infrastructure.
