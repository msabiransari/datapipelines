package co.datapipelines.pipeline

import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/**
 * The one write rule (versioning §3.2): **when we write, we make sure it is not a released
 * version. If it is released, we first create a draft out of the released version, then
 * write. Otherwise we write.** There is no third branch — a PUT never appends a released
 * version and never touches a RELEASED or DISCARDED row.
 *
 * This is the service both write surfaces share — REST `PUT /pipelines/{id}` and the MCP
 * `pipelines_update` tool — which is the whole point: an agent iterating and an engineer
 * saving from the editor produce the SAME bounded artifact, one mutable draft row that
 * each keeps overwriting (versioning §7), instead of the version-per-save pile the old
 * semantics created.
 *
 * ## The three checks, in order
 *
 * 1. **The name never changes (#1158)** — a body whose `name` is not, byte for byte, the
 *    stored pipeline's is refused before anything else is read: `pipeline.validation.name_invalid`
 *    with `details.reason` `immutable` ([PipelineNameGrammar.renameRefused]). A pipeline is
 *    pinned by name by its parents, charts and APIs, so a name is fixed at creation; display
 *    name and description stay editable. (This replaced §3.5's early taken-name check: once
 *    the body's name equals the stored one, no OTHER pipeline can hold it.)
 * 2. **The branch** — draft exists ⇒ [PipelineRepository.writeDraft] (in-place); no draft
 *    ⇒ [PipelineRepository.createDraft] (copy-on-write). The branch decision is itself
 *    guarded: the partial unique index makes two simultaneous first-writers race-safe,
 *    the loser surfacing as `pipeline.version.conflict` pointing at the winner's hash.
 * 3. **The precondition on both branches** — [expectedHash] must equal the stored hash of
 *    the version the caller based its edit on: the DRAFT's for an in-place write, the
 *    current RELEASED row's for a first write (§4.2). Zero rows ⇒ stale base ⇒ 409 with
 *    the current state in `details`; the server never merges and never overwrites.
 *
 * A PUT whose body already equals the released one is a **no-op** (§5.1): no draft, no
 * burned version number — the result reports the current RELEASED state instead. A draft
 * edited back to match its released parent is left alone (never auto-discarded); discard
 * stays explicit.
 *
 * Callers have ALREADY run §12 save-time validation and canonicalization — this service
 * takes the validated [Pipeline] and its canonical JSON, not the raw wire body.
 */
class PipelineDraftService(
    private val pipelines: PipelineRepository,
    private val authoring: AuthoringGuard,
) {
    /**
     * What a draft write produced: the unchanged record, the version row's state (DRAFT for
     * a real write, RELEASED for a no-op — §5.1), the stored body (the incoming canonical
     * for a write, the released row's body for a no-op).
     */
    data class DraftWrite(
        val record: PipelineRecord,
        val version: PipelineVersionDetail,
        val bodyJson: String,
    )

    /**
     * Writes [canonical] as the pipeline's draft — creating the draft first when the caller
     * is the first writer after a release (§5.1), overwriting it in place otherwise (§5.2).
     *
     * @throws DatapipelinesException `pipeline.execution.not_found` (unknown pipeline),
     *   `pipeline.authoring.disabled` (receiver write path, versioning §5.5),
     *   `pipeline.validation.name_invalid` with reason `immutable` (a body naming another name, #1158 —
     *   judged before the hash), or
     *   `pipeline.version.conflict` (stale [expectedHash], with the current hash/author in details).
     */
    @Suppress("ThrowsCount") // four throws, four catalogued refusals a caller must distinguish
    fun write(
        workspaceId: UUID,
        pipelineId: UUID,
        pipeline: Pipeline,
        canonical: String,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): DraftWrite {
        // §5.5: drafts are an authoring capability — a promotion receiver refuses at the
        // write path, fail-closed, before anything is read or written.
        authoring.requirePipelineAuthoring()

        val record =
            pipelines.findById(workspaceId, pipelineId)
                ?: throw notFound(pipelineId)

        // #1158: a pipeline is never renamed. Judged before the hash and before any other read,
        // as the parameter set's write judges it: nothing is read or written after a refusal.
        if (pipeline.name != record.name) {
            throw PipelineNameGrammar.renameRefused(record.name, pipeline.name) { stored, asked ->
                "A pipeline is never renamed: this one is '$stored', the document names '$asked'."
            }
        }

        val existingDraft = pipelines.findDraftDetail(workspaceId, pipelineId)
        if (existingDraft != null) {
            pipelines.writeDraft(workspaceId, pipelineId, canonical, expectedHash, actor, via)?.let {
                return DraftWrite(record, it, canonical)
            }
            // No rows: either the hash was stale, or the draft was discarded mid-write and
            // this caller may become the new first writer — fall through to the create
            // branch, whose guard decides.
        }
        val created = pipelines.createDraft(workspaceId, pipelineId, canonical, expectedHash, actor, via)
        if (created?.status == PipelineVersionStatus.RELEASED) {
            // A no-op write (versioning §5.1): the incoming body already equals the
            // released one, so no draft was created and no version number was consumed.
            // The response shows the current state — RELEASED, no draft — rather than
            // making the caller infer it from an absence. The stored body (not the
            // incoming canonical) is what the row actually says.
            val storedBody =
                checkNotNull(pipelines.findVersionBody(workspaceId, pipelineId, created.version)) {
                    "no-op draft create reported released version ${created.version} of $pipelineId, but its body is gone"
                }
            return DraftWrite(record, created, storedBody)
        }
        return if (created != null) {
            DraftWrite(record, created, canonical)
        } else {
            throw staleBase(workspaceId, pipelineId, record.currentVersion)
        }
    }

    /**
     * The 409's evidence: re-read what the pipeline's version state actually is NOW — the
     * draft if one exists (the likely winner of the race), else the current released row —
     * and report it in §4.2's shape so the client's recovery path (reload, diff, re-apply)
     * starts from the truth.
     */
    private fun staleBase(
        workspaceId: UUID,
        pipelineId: UUID,
        currentVersion: Int?,
    ): DatapipelinesException {
        val current =
            pipelines.findDraftDetail(workspaceId, pipelineId)
                ?: currentVersion?.let { pipelines.findVersionDetail(workspaceId, pipelineId, it) }
        return conflict(current, "Pipeline was modified by someone else after you loaded it.")
    }

    private fun notFound(pipelineId: UUID): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Execution.NOT_FOUND,
            message = "Pipeline '$pipelineId' not found.",
            details = mapOf("pipeline_id" to pipelineId.toString()),
        )

    private fun conflict(
        current: PipelineVersionDetail?,
        message: String,
    ): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Versioning.VERSION_CONFLICT,
            message = message,
            details =
                mapOf(
                    "current_body_hash" to (current?.bodyHash ?: ""),
                    "current_status" to (current?.status?.name ?: "UNKNOWN"),
                    "updated_by" to (current?.updatedBy?.toString() ?: ""),
                    "updated_at" to (current?.updatedAt?.toString() ?: ""),
                ),
        )
}
