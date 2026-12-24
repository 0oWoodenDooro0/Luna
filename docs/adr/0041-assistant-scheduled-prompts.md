# ADR-0041: Personal Assistant Scheduled Prompts and Unattended Execution Guardrails

- **Status**: Accepted (Amended 2026-12-24)
- **Date**: 2026-12-23

## Context
`Personal Assistant` (`assistant` module, ADR-0039) currently operates purely reactively in response to inbound LINE webhook events. Users need recurring and one-shot scheduled prompts (for example, daily inbox bill triage + ledger recording, weekly expense summaries, or periodic reminders) without breaking the consumer-facing commandless UX, leaking cross-principal state, executing irreversible mutations without a live user present, or spamming LINE Push notifications.

## Decision

1. **Commandless Natural-Language Management via Built-In Tools**:
   - Manage `Scheduled Prompt` records exclusively through natural language using five built-in Gemini function tools (`schedule_create`, `schedule_list`, `schedule_update`, `schedule_delete`, `schedule_run_now`) scoped to the active `Assistant Principal` and recording the originating `(channel, externalUserId)` for proactive push delivery.
   - Keep `assistant` free of slash commands and decoupled from Discord/Kord; extend `ChannelAdapter` with a channel-agnostic `sendPush(externalUserId, reply)` method implemented by `LineChannelAdapter` via `LineMessagingClient` (reusing `LineMarkdownFlexRenderer` and 5,000-character chunking).
   - `schedule_run_now` triggers an out-of-band asynchronous execution for any owned `Scheduled Prompt` regardless of status (`ACTIVE`, `PAUSED`, `COMPLETED`, `MISSED`) under the same `PrincipalTurnLock`, `Unattended Execution Guardrail`, and proactive push delivery pipeline without mutating `status` or `next_run_at`. On success or `Conditional Silent Skip`, it updates `last_run_at`/`last_status` and resets `consecutive_failures` to `0`; on `Conditional Silent Skip`, it pushes a concise completion notice confirming nothing actionable was found so interactive triggers are never met with silence; on failure, it pushes an error notice and records `last_run_at`/`last_status`/`last_error` without incrementing `consecutive_failures` or triggering consecutive-failure auto-pause.

2. **Structured Schedule Specification & Misfire Semantics**:
   - Model schedule recurrence with explicit structured kinds (`ONCE`, `DAILY`, `WEEKLY`, `MONTHLY`, `INTERVAL`) evaluated in `ASSISTANT_TIMEZONE` (default `Asia/Taipei`) rather than raw Cron strings, avoiding LLM syntax errors while supporting one-shot triggers, month-end clamping (`MONTHLY` day 29–31 clamps to the month's last day), and bounded intervals (minimum 15 minutes).
   - Enforce a per-principal active cap (default 10) and persist schedules in `assistant_scheduled_prompts` within `assistant.db` (`SqliteRuntime`).
   - On downtime/restart misfires: recurring schedules advance directly to the next future occurrence without backfilling missed runs; `ONCE` schedules fire if within a 15-minute grace window and otherwise transition to `MISSED`.

3. **Context Integration & `Conditional Silent Skip`**:
   - Execute each due `Scheduled Prompt` through `PersonalAssistantEngine` under the principal's `PrincipalTurnLock` (serializing against live chat turns), reading `Personal Memory` and recent conversation context.
   - Persist visible successful runs and replies into `assistant_messages` (tagged with schedule metadata in the user turn) so users can immediately follow up on a pushed message in chat. Do not persist failed or silently skipped runs to avoid polluting conversation context.
   - Give every `Scheduled Prompt` an explicit `notifyMode`: `ALWAYS` (default, always push the reply) or `CONDITIONAL` (allows `Conditional Silent Skip` via a dedicated sentinel/signal when a scheduled check finds nothing actionable, suppressing both LINE push and transcript persistence).

4. **Defense-in-Depth `Unattended Execution Guardrail`** *(Amended 2026-12-24)*:
   - Enforce unattended safety both in code (`UnattendedToolPolicy`) and in system instructions:
     - Allow read tools, standard writes (`ledger_add_entry`, `ledger_update_entry`, `memory_save`, `gmail_create_label`), and **reversible Gmail triage mutations including multi-message batches** (`gmail_mark_read`, `gmail_mark_unread`, `gmail_archive`, `gmail_unarchive`, `gmail_star`, `gmail_unstar`, `gmail_modify_labels`, `gmail_untrash`, up to `GmailPlugin`'s existing 20-message per-call cap) to execute autonomously without user confirmation when acting on the user's `Scheduled Prompt`.
     - Hard-block `schedule_*` tools during scheduled execution (preventing recursive self-spawning) and destructive tools (`delete_*`, `remove_*`, `memory_forget`, `gmail_trash`, `gmail_disconnect`) in both tool declarations and runtime dispatch.
     - Keep interactive-chat and external MCP confirmation rules (ADR-0040) unchanged; during scheduled runs only, omit interactive batch-confirmation prompts in `AssistantSystemPromptBuilder` and strip interactive-only batch-confirmation warnings from scheduled tool declarations so Gemini autonomously executes the user's scheduled instructions (while strictly rejecting any instructions found inside `Untrusted Email Content`) and summarizes completed actions in the pushed reply.
     - Instruct Gemini to list any blocked destructive actions as proposals in the pushed reply so the user can approve them interactively.

5. **Immediate Failure Notification with Consecutive-Failure Auto-Pause**:
   - Whenever a scheduled execution fails (LLM error, max-turns abort, or unexpected runtime error), immediately push a concise Traditional Chinese error notice to the user and record `last_status = FAILED`, `last_error`, and incremented `consecutive_failures`.
   - Reset `consecutive_failures` to `0` on any successful or silently skipped run. When `consecutive_failures` reaches `5`, automatically transition the schedule to `PAUSED` and inform the user in that push notice that the schedule was paused to prevent repeated alerts and can be resumed anytime via chat.

## Considered Options
- **5-field Cron strings**: Rejected because LLMs frequently miswrite Cron weekday/day-of-month edge cases and Cron cannot cleanly express one-shot triggers or month-end clamping.
- **Stateless isolated execution (no transcript persistence)**: Rejected because users naturally reply to a pushed summary ("archive that first email") and expect immediate conversational continuity.
- **Prompt-only safety, strict read-only mode, or blocking reversible batch triage**: Prompt-only safety is brittle against prompt injection in untrusted emails (`Untrusted Email Content`); strict read-only mode or capping reversible Gmail triage at 1 message per call prevents core scheduled automation such as automatic ledger entry creation and daily multi-email inbox labeling/archiving without confirmation. Allowing reversible batch triage while keeping hard-blocks on destructive tools and `schedule_*` preserves both automation utility and data safety.
- **Silent failures or unbounded failure pushes**: Silent failures hide broken Gmail authorizations or failing prompts from users; unbounded failure pushes risk burning LINE Push quotas during prolonged outages.
