# Lightweight Memory Heat Promotion and Gentle Memory-Adaptive Persona

Status: accepted

## Context

Under [ADR 0022](0022-chatter-memory-ranking-and-social-understanding.md), `Long-Term Memory` tracks `last_accessed_at` on `chatter_memories` (`Atomic Fact` rows backed by `sqlite-vec` + `FTS5`) for `Recency Decay` and LRU eviction, but does not distinguish repeatedly recalled core facts from one-off details or promote them into a zero-embedding core tier. Importing a Python-based MemoryOS stack is unsuitable for Luna's 1GB RAM (`e2-micro`) Kotlin/Kord runtime.

Meanwhile, [ADR 0019](0019-chatter-application-emojis-and-persona.md) prescribed a sharp-tongued, banter-heavy `Chatter Persona` (`愛吐槽`, `炸毛`, `互嘴`, `反問`, `嘴上小抗拒`) reinforced across `ChatterPromptBuilder` and `CircadianPersonaDrift`, causing Luna to over-index on contradicting or pushing back against guild members instead of responding warmly and adapting her emotional tone to per-user memory.

> _Amends [ADR 0019](0019-chatter-application-emojis-and-persona.md) Section 3 (`Chatter Persona` and `Circadian Persona Drift` wording) and [ADR 0022](0022-chatter-memory-ranking-and-social-understanding.md) Sections 1, 2, 3, 4, and 5 (`chatter_memories` heat tracking, `ltm_facts` core tier, `Understanding Pre-Injection`, `Memory Distillation` background promotion, and `/memory` self-service management)._

## Decision

1. **Lightweight `Memory Heat` Tracking in `chatter_memories`**:
   - Add `heat_score REAL NOT NULL DEFAULT 0.0` to `chatter_memories` via idempotent schema migration, reusing the existing `last_accessed_at` column.
   - On every `Agentic Memory Retrieval` hit (`search(..., updateLastAccessed = true)`, excluding background distillation deduplication queries), apply exponential time decay to the prior `heat_score` based on elapsed days since `last_accessed_at` (configurable half-life, default 7.0 days) and add the hit increment (default `+1.0`), persisting both `heat_score` and `last_accessed_at` atomically.
   - Include a mild bounded multiplier derived from live decayed `Memory Heat` in `ChatterMemoryRrfRanker` and factor `heat_score` into `chatter_memories` LRU overflow eviction so frequently recalled facts stay salient before promotion.

2. **Pure-Relational `ltm_facts` Tier and Background `Heat Promotion` with Source Deletion**:
   - Create a pure-relational SQLite table `ltm_facts` (`id`, `guild_id`, `scope IN ('user', 'guild')`, `target_user_id`, `content`, `created_at`, `updated_at`, `last_accessed_at`) without `vec0` or `FTS5` indexes to preserve 1GB RAM headroom, capped per user (default 20) and per guild (default 30) with `MAX(updated_at, last_accessed_at)` LRU eviction.
   - Execute `Heat Promotion` sequentially inside `MemoryDistiller.tick()` (bounded per tick, fail-open, traced under `AiAttemptStage.MEMORY_HEAT_PROMOTE`), grouping non-expired `chatter_memories` whose live decayed `heat_score >= threshold` (default `3.0`) by `(guild_id, scope, target_user_id)`.
   - Call the configured Gemini Flash distillation model (`CHATTER_MEMORY_DISTILL_MODEL`) to condense hot source facts against existing `ltm_facts` (`ADD` / `UPDATE` / `REAFFIRM` / `DELETE` or no-op), then atomically apply `ltm_facts` mutations and hard-delete the promoted source rows from `chatter_memories` (and `chatter_memories_vec` / `chatter_memories_fts`) in one SQLite transaction.

3. **Zero-Embedding Pre-Injection, Off-Screen Tool Lookup, and `/memory` Parity**:
   - Extend `UnderstandingPreInjector` to pre-inject active speakers' and the guild's `ltm_facts` (`Core Fact` entries) alongside `UserRelationship` and `Social Understanding` within the existing soft character budget, touching `last_accessed_at` for injected rows.
   - Extend `search_long_term_memory` (`ChatterMemoryToolHandler`) to attach `user_ltm_facts` alongside `user_understandings` whenever an explicit `target_user_id` is queried so promoted off-screen user facts remain discoverable after source deletion.
   - Extend `/memory` (`MemoryCommand`) so `/memory list` displays `[核心事實 #<id>]`, `/memory delete` supports `kind:core_fact`, and `/memory clear confirm:true` deletes owned `ltm_facts` alongside `chatter_memories`, `chatter_understandings`, and `chatter_relationships`.

4. **Gentle Baseline and Memory-Driven Emotional Adaptation (Amends ADR-0019)**:
   - Remove over-specified confrontational or rigid persona cues (`愛吐槽`, `直率帶點吐槽感`, `炸毛`, `互嘴`, `反問`, `嘴上小抗拒`, fixed core-trait enforcement) from `ChatterPromptBuilder`, `CircadianPersonaDrift`, `GeminiDecisionClient`, and `DailyScheduleGenerator`.
   - Establish a gentle, natural, non-argumentative community friend baseline—listening and following the user's conversational flow without habitually contradicting or nitpicking—while allowing Luna's mood, warmth, and emotional expression to adapt dynamically from her memories of the user (`ltm_facts`, `Social Understanding`, and `User Relationship` `Affinity Tier` / `toneStyle`), preserving [ADR 0025](0025-chatter-user-affinity-and-selective-response.md)'s low-affinity disengagement boundaries and safety floor.

## Consequences

- **Positive**: Frequently recalled facts automatically graduate into a compact zero-embedding `ltm_facts` tier without Python dependencies or extra vector RAM; deleting promoted source rows keeps `chatter_memories` and `chatter_memories_vec` lean; Luna responds gently without habitual pushback and reflects real memory-based rapport with each member.
- **Negative / Trade-offs**: Deleting promoted source rows trades fine-grained vector recall of raw wording for condensed `Core Fact` recall (mitigated by pre-injection and explicit `target_user_id` attachment); background `Heat Promotion` adds one lightweight Flash call per promoted scope group when facts cross the threshold; `UnderstandingPreInjector` shares its soft character budget across relationships, `Core Fact` entries, and `Social Understanding` impressions.
