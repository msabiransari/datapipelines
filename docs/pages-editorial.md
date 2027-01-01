# DP Pages editorial records

Internal operator and engineering reference for the DP Pages editorial record service. This document is not packaged into the runtime application or agent skill bundle; public HTTP routes and MCP tools remain absent until later phases.

## Editorial lifecycle

Each editorial record belongs to one `(site, record_type)` scope inside a workspace content store and maintains:

- A current `working_revision` pointer referencing an immutable row in `content_record_revisions`.
- A nullable `published_revision` pointer referencing the currently published immutable revision, materialized in `published_content_records`.
- A monotonic `edit_revision` optimistic concurrency counter checked on every replace, publish, withdraw and archive command.
- An `archived` terminal flag.
- Independent creation (`created_at`, `created_by`) and update (`updated_at`, `updated_by`) audit pairs populated from the content-store transaction clock.

State transitions:

1. **Create** requires an active keyed editor shape mapping for `(site, record_type)` (managed by `site.manage` with live MFA), validates the slug and full editor payload against that pinned shape (`content.invalid_record`), enforces site-wide quotas (`content.quota`), and records a six-part idempotency receipt keyed on `(binding_id, site_id, record_type, stable_actor, channel_actor_revision, idempotency_key)` with a canonical command digest.
   - Replaying the same key with an equivalent canonical body (including reordered JSON keys or omitted nullable fields) returns the original record and revision without advancing the workspace sequence or allocating another revision, even after later edits or archival.
   - Replaying the same key with a different canonical body is refused as `content.conflict`.
   - Distinct verified `channel_actor_revision` values (`session`, `consent:<id>:<rev>`, `service:<id>:<rev>`) isolate receipts independently for the same actor and key.
2. **Replace** requires the current `edit_revision` and the active editor shape mapping. An identical working slug and canonical payload is a validated no-op. A changed payload or slug appends a new immutable revision carrying the active shape pin, advances `working_revision` and `edit_revision`, and refreshes `updated_at` and `updated_by` while leaving creation audit and any existing publication untouched. Missing or concealed targets refuse `content.not_found`.
3. **Publish** (interactive human session with `content.publish` and live MFA only) requires the current `edit_revision`, revalidates the working revision against its own pinned shape (never silently re-pinning), verifies that no other record in the same `(site, record_type)` owns the same published slug, and checks compatibility with every active exposed reader for that type. Publication materializes public fields into `published_content_records` and advances `published_revision` and `edit_revision` without allocating a new immutable revision. Publishing an already-published identical state is a no-op.
4. **Withdraw** (interactive human session with `content.publish` and live MFA only) removes the `published_content_records` row and clears `published_revision` without allocating a revision. Withdrawing an already-unpublished record is a no-op.
5. **Archive** (interactive human session with `content.publish` and live MFA only) clears any existing publication and sets `archived = true` without allocating a revision. Repeated archive is a no-op. Once archived, replace, publish and withdraw are permanently refused (`content.conflict`).

Every content mutation is serialized per workspace through the exclusive workspace continuity reservation (requiring verified enrollment; otherwise `page.enrollment_required`) and explicit content JDBC transactions (never Spring metadata transactions), holding zero metadata database connections or locks across witness or content-store calls. Post-reservation refusals settle one terminal cancellation per participant at the reserved sequence so markers remain aligned.

## Quotas

Editorial storage enforces two site-wide ceilings counted across all record types and all retained history (including withdrawn and archived records):

- **Records per site:** maximum 10,000 records.
- **Revisions per site:** maximum 100,000 immutable revisions.

Withdraw and archive transitions do not free quota because immutable history and original shape pins are retained. At either ceiling, idempotent create replays, identical no-op replaces, publish, withdraw and archive remain admitted, while fresh creates at the record ceiling or changed replaces at the revision ceiling are refused with `409` `content.quota` and zero row or audit changes.

## Projection semantics

Shapes declare separate `editor` and `public` field projections:

- **Operator listing and detail** run in a read-only snapshot on the writer pool. Listings return UUID-ordered summaries filtered by working (all non-archived), published (non-null published pointer), archived (terminal) or all, bounded to 1..100 rows (default 20) with opaque cursors bound to workspace, caller, site/type, filter, committed sequence and visibility. Detail returns both working editor fields (validated under the working revision's original shape pin) and nullable materialized published public fields alongside both audit pairs.
- **Working preview** runs in a read-only snapshot on the writer pool after rechecking preview authority, approved preview grants, current read authority and an active editor shape mapping. It reads non-archived working revisions and working slugs, projecting strictly the requested public fields; editor-only fields never leave the reader.
- **Public reads and sitemap enumeration** run strictly on the restricted reader login against the schema-qualified `published_content_view` and `workspace_marker_view`. Base tables and foreign schemas are denied to that login. Every read matches one whole enabled public record grant against the current binding UUID, site, record type, exact shape version, field list and `published_records` predicate.
- **Binding ordering and limits:**
  - Multi-row reads order by ascending selected slug, then ascending record UUID. Paged reads fetch `N + 1` rows at offset `(page - 1) * N` for `N` in `1..min(100, max-rows)` and `page` in `1..1000`, using the extra row solely for lookahead while still validating and charging it to byte caps. Unpaged reads fetch `max-rows + 1` and refuse overflow.
  - Single-row detail reads fetch at most two matching slugs: zero returns not found; two returns `500` `page.binding_invalid`.
  - Field descriptors are validated before row iteration even when zero rows match. Compatible optional fields added on a newer released shape fill with `null` while preserving original revision pins. Raw compact UTF-8 rows charge per-binding `max-source-bytes`, and projected rows charge page-wide `max-projected-bytes`.
  - Sitemap enumeration emits eligible published detail paths in deterministic order, omitting URLs shadowed by literal routes (while keeping literal routes reachable) and honoring remaining URL, byte and monotonic deadline budgets.
- **Snapshot consistency and busy/hold handling:** Every read pins a ready workspace head, verifies the content marker inside the same snapshot, and rechecks continuity and authority before disclosure. Stale observations retry within the original monotonic deadline; pending reservations wait without holding a database connection. Writer or reader pool exhaustion returns `429` `page.busy` with `Retry-After: 1`; a confirmed recovery hold refuses edits and reads until operator reconciliation; unresolved continuity at deadline refuses cleanly with zero partial or sample data.
