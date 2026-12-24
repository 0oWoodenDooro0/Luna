# ADR-0042: Composable Scheduled Pipelines and Shared Gemini Decision v2

- **Status**: Accepted
- **Date**: 2026-12-24
- **Supersedes / Updates**: Upgrades the default Gemini Decisions API model in [ADR-0010](0010-gemini-decision-and-multimodal-chatter.md) from `gemini-decision-1` to `gemini-decision-2`; extends [ADR-0041](0041-assistant-scheduled-prompts.md) `Scheduled Prompt` execution with a dual-mode `Scheduled Pipeline` engine.

## Context
`Personal Assistant` (`assistant` module, ADR-0041) executes `Scheduled Prompt` records via an interactive Gemini tool-calling loop (`maxToolSteps = 15`, max 30) subject to `Unattended Execution Guardrail` (`MAX_UNATTENDED_GMAIL_BATCH_SIZE = 20`). While this works well for open-ended reminders and small incremental summaries, bulk repeatable mailbox automation—such as daily classification of all messages before yesterday into per-user Gmail labels (up to dozens or hundreds of emails across 24+ user labels)—hits tool-step limits, unreliable LLM pagination, growing context token costs, and elevated prompt-injection risk when untrusted email text shares context with tool execution authority.

Meanwhile, Google's Gemini Decisions API (`POST /v1beta/decisions`) now provides `gemini-decision-2` with zero-output-token calibrated evaluation for both binary (`noul`) and closed-set single-select (`choice`, 2–255 options via `criteria`) questions. Currently `GeminiDecisionClient` lives inside Discord `Chatter Pipeline` (`src/main/kotlin/luna/chatter`) and models only `noul`, preventing `:assistant` from reusing it.

## Decision

1. **Extract Shared Gemini Decisions Client to `:libs:gemini` & Upgrade Default Model to `gemini-decision-2`**:
   - Move/extract transport-level Decisions API models and client primitives (`POST /v1beta/decisions`, supporting both `noul` and `choice` with `criteria`, `choice`, `confidence`, and `probabilities`) into `:libs:gemini` (zero Kord/Discord dependencies) so both Discord `Chatter Pipeline` and `Personal Assistant` share one client seam.
   - Upgrade the default decision model globally across `:libs:gemini`, Discord `ChatterConfig` (`CHATTER_DECISION_MODEL`), and `AssistantConfig` (`ASSISTANT_DECISION_MODEL`, configurable via `.env`) to `gemini-decision-2` while preserving env-var overrides.
   - Keep Discord-specific `AiTraceRecorder`, `ParticipationDecision`, and multimodal-to-text retry behavior isolated in `luna.chatter.GeminiDecisionClient` delegating to the shared `:libs:gemini` transport/models.

2. **Structured Message Metadata in `gmail_search_messages` Preserving Untrusted Boundaries**:
   - Extend `GmailPlugin`'s `gmail_search_messages` JSON envelope with a structured `messages` array alongside the existing `results` text rendering (maintaining backward compatibility for LLM callers).
   - Each structured item carries `id`, `thread_id`, `label_ids`, and `Untrusted Email Content`-wrapped fields (`from`, `to`, `subject`, `date`, `snippet`) using `GmailMessageParser.wrapUntrustedContent`, so deterministic pipeline blocks never parse rendered prose via regex and never strip prompt-injection delimiters.

3. **Dual-Mode `Scheduled Prompt` (`PROMPT` vs. `Scheduled Pipeline`)**:
   - Extend `assistant_scheduled_prompts` with backward-compatible columns `execution_mode` (`PROMPT` default, or `PIPELINE`) and `pipeline_json` (nullable JSON serialization of the compiled typed pipeline).
   - Keep `PROMPT` mode unchanged for open-ended natural-language schedules.
   - Add `PIPELINE` mode executing a linear sequence of coarse-grained, strongly-typed `Pipeline Block` steps under the same `PrincipalTurnLock`, `Unattended Execution Guardrail`, `ScheduledPromptRunner` polling/retry/auto-pause, `schedule_run_now`, and `ChannelAdapter.sendPush` delivery.
   - Persist deterministic summary replies for visible successful `PIPELINE` runs into `assistant_messages` (matching ADR-0041 conversational follow-up continuity), and suppress both push and transcript persistence under `CONDITIONAL` mode when zero actionable messages are processed.

4. **Compile-Time LLM Composition & Static Kotlin Validation**:
   - Upgrade `SchedulePromptRefiner` (`GeminiSchedulePromptRefiner`) into a dual-mode schedule compiler invoked during `schedule_create` and prompt-modifying `schedule_update`:
     - When a request matches supported deterministic bulk Gmail workflows, compile it into a `PIPELINE` JSON definition using the coarse-grained v1 block catalog and return a clear Traditional Chinese step summary (`refined_prompt`) for user visibility.
     - Validate every compiled pipeline in pure Kotlin (`PipelineValidator`) before persistence: block allowlist, step ordering and typed `requires`/`produces` slot compatibility, bounded parameter ranges (`before_days`, `max_messages`, `threshold`), and `UnattendedToolPolicy` safety (no destructive operations).
     - If compilation produces an invalid pipeline or encounters transient AI/parse errors, fail safely (retrying/falling back cleanly to validated `PROMPT` mode or rejecting out-of-scope destructive requests with `WARN status=DEGRADED` logging on transient failures).

5. **v1 Coarse-Grained `Pipeline Block` Catalog (5 Blocks)**:
   - `gmail_fetch_labels`: Fetches the principal's Gmail labels via MCP (`gmail_list_labels`), keeping user labels (with optional `include_names` / `exclude_names` filters) → produces `labels`.
   - `gmail_fetch_messages`: Computes deterministic `Asia/Taipei` (schedule timezone) date cutoffs (`before_days`, default `1` = before yesterday's start / `< today - before_days`, plus optional `within_days`), defaults `only_inbox = true` and `exclude_user_labeled = true`, and automatically paginates `gmail_search_messages` up to a bounded cap (`max_messages`, default `200`, max `500`) → produces `messages` + `has_more`.
   - `decision_filter_emails`: Evaluates each message in `messages` against a boolean `instruction` using `gemini-decision-2` `noul` (`threshold`, default `0.75`) → produces filtered `messages` + `skipped`.
   - `decision_choice_label`: Evaluates each message in `messages` against the fetched `labels` plus a semantic `"other"` fallback using `gemini-decision-2` `choice` (`criteria` built from label names + optional `label_descriptions`, `threshold` default `0.75`, bounded concurrency). Messages choosing `"other"` or scoring `< threshold` are left untouched and recorded in `skipped` (never mislabeled) → produces `assignments` + `skipped`.
   - `gmail_apply_labels`: Validates every `message_id` and `label_id` against fetched allowlists, groups assignments by target `label_id`, chunks each mutation into batches of `<= 20` (`MAX_UNATTENDED_GMAIL_BATCH_SIZE`), calls `gmail_modify_labels` (default `archive = true`, removing `INBOX`; optional `mark_read = false`), isolates per-batch errors, and formats a deterministic Traditional Chinese summary (counts per label, up to 10 skipped subjects, and continuation notice if `has_more`).

## Considered Options
- **Interactive LLM Tool Loop for Bulk Triage**: Rejected for bulk multi-label organization because `maxToolSteps` (15–30), 20-message mutation caps, unreliable pagination, context bloat, and untrusted email prompt-injection exposure make unattended bulk runs fragile.
- **Fine-Grained n8n-Style Control-Flow Blocks (`If`, `Loop`, Expression Templates)**: Rejected for chat-authored unattended schedules because LINE offers no visual node debugger, LLM wiring errors in loop/expression glue code cause silent runtime failures, and static safety verification becomes brittle.
- **Separate `schedule_create_pipeline` Tool vs. Unified Compiler**: Unified compilation inside `schedule_create`/`schedule_update` keeps the main assistant's tool surface minimal and preserves commandless natural-language UX without requiring the main model to pick between competing schedule creation tools.
- **Multi-Label `noul` vs. Single-Label `choice`**: Single-select `choice` (supporting 2–255 options in one prefill pass) matches the 1-email-1-label workflow cleanly with 24+ user labels plus `"other"`, calibrated `confidence`, and zero output tokens.
