package co.datapipelines.pages

import co.datapipelines.pages.internal.DesignRows
import co.datapipelines.typesystem.DatapipelinesException
import java.sql.Connection
import java.util.UUID

/** Application checks the admitted fleet, exact references and protected selection under the same writer lock. */
interface DesignAdmission {
    /** Called after locking the workspace and design, before inserting an identity or writing a draft. */
    fun save(
        address: DesignAddress,
        candidate: CompileResult.Compiled,
    )

    /** Recheck the addressed body and effective graph, including a fallback selection, before the first write. */
    fun change(
        version: DesignVersion,
        operation: DesignTransition,
        currentAfter: Int?,
    )
}

/**
 * Scoped version store. Borrow the caller's connection inside the metadata writer transaction. The caller holds
 * the workspace writer guard and translates a thrown refusal into a rollback. Never commit or close its connection.
 */
class PostgresDesignRepository(
    connection: Connection,
    private val admission: DesignAdmission,
    private val authoring: Boolean,
) : DesignRepository {
    private val transaction = connection

    override fun find(
        address: DesignAddress,
        version: Int,
    ): DesignVersion? = DesignRows(transaction, address).version(version)

    override fun lock(address: DesignAddress): DesignHead? = writer(address).head()

    private fun writer(address: DesignAddress): DesignRows {
        check(!transaction.autoCommit) { "Design writes require the caller's metadata transaction" }
        val rows = DesignRows(transaction, address)
        if (!rows.activeWorkspace()) throw DatapipelinesException("workspace.not_found", "Workspace not found")
        return rows
    }

    /** Enrolled preflight checks ordinary authoring and the exact draft before first membership or reservation. */
    fun planDraft(
        address: DesignAddress,
        candidate: CompileResult.Compiled,
        expectedDigest: String?,
    ) {
        verifyDraft(address, candidate, expectedDigest)
    }

    private fun verifyDraft(
        address: DesignAddress,
        candidate: CompileResult.Compiled,
        expectedDigest: String?,
    ): DraftTarget {
        requireAuthoring(address.kind)
        val rows = writer(address)
        val head = rows.head()
        val design = candidate.design
        if (address.kind != design.kind || (head != null && head.name != design.name)) conflict(address.kind)
        val draft = rows.draft()?.let(rows::version)
        if (draft?.digest != expectedDigest) conflict(address.kind)
        admission.save(address, candidate)
        return DraftTarget(rows, head, draft)
    }

    private data class DraftTarget(
        val rows: DesignRows,
        val head: DesignHead?,
        val draft: DesignVersion?,
    )

    override fun saveDraft(
        address: DesignAddress,
        candidate: CompileResult.Compiled,
        expectedDigest: String?,
        actor: UUID,
    ): DesignHead {
        val (rows, head, draft) = verifyDraft(address, candidate, expectedDigest)
        val design = candidate.design
        if (draft != null && draft.digest == design.digest && draft.pins == candidate.pins) return draft.head
        if (head == null) {
            rows.create(design.name)
            val inserted = rows.head()
            if (inserted == null || inserted.name != design.name) conflict(address.kind)
            rows.append(candidate, actor)
            return inserted
        }
        if (draft == null) {
            rows.append(candidate, actor)
        } else {
            rows.updateDraft(draft.version, candidate, actor)
        }
        return rows.advance(head.currentVersion)
    }

    /** Ordinary transfer only. The receiver has already validated the candidate and classified its impact. */
    fun importRelease(
        address: DesignAddress,
        version: Int,
        candidate: CompileResult.Compiled,
        actor: UUID,
    ): DesignHead {
        val rows = writer(address)
        val design = candidate.design
        if (address.kind != design.kind || version !in 1 until Int.MAX_VALUE) conflict(address.kind)
        val previous = rows.head()
        if (previous == null) rows.create(design.name)
        val head = previous ?: rows.head() ?: conflict(address.kind)
        if (head.name != design.name) conflict(address.kind)
        val existing = rows.version(version)
        if (existing != null) {
            if (existing.status != DesignStatus.RELEASED || existing.digest != design.digest || existing.pins != candidate.pins) {
                conflict(address.kind)
            }
            return head
        }
        rows.insertRelease(version, candidate, actor)
        return rows.advance(head.currentVersion)
    }

    /** Apply the transfer engine's highest eligible version once, after all releases in this step have landed. */
    fun selectIfAbsent(
        address: DesignAddress,
        version: Int,
    ): Boolean {
        val rows = writer(address)
        val head = rows.head() ?: missing(address.kind)
        if (head.currentVersion != null) return false
        val target = rows.version(version) ?: missing(address.kind)
        if (target.status != DesignStatus.RELEASED) conflict(address.kind)
        admission.change(target, DesignTransition.SWITCH, version)
        rows.advance(version)
        return true
    }

    override fun transition(
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
        actor: UUID,
    ): DesignHead {
        val planned = inspect(address, expected, operation)
        val (rows, head, selection) = planned
        if (!planned.changes) return head
        // Free a referenced draft before deleting it, while preserving one revision change per command.
        val moved = if (operation == DesignTransition.PURGE && head.currentVersion == expected.version) rows.advance(selection) else null
        writeStatus(rows, expected.version, operation, actor)
        return moved ?: rows.advance(selection)
    }

    /** Compute the exact post-command pointers without updating a row, even for removal. */
    fun plan(
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
    ): DesignHead {
        val plan = inspect(address, expected, operation)
        val head = plan.head
        return if (plan.changes) head.copy(revision = head.revision + 1, currentVersion = plan.selection) else head
    }

    private data class TransitionPlan(
        val rows: DesignRows,
        val head: DesignHead,
        val selection: Int?,
        val changes: Boolean,
    )

    private fun inspect(
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
    ): TransitionPlan {
        if (operation != DesignTransition.SWITCH) requireAuthoring(address.kind)
        val rows = writer(address)
        val head = rows.head() ?: missing(address.kind)
        val target = rows.version(expected.version) ?: missing(address.kind)
        if (head.revision != expected.revision || target.digest != expected.digest) conflict(address.kind)
        // #1349 A3: a version a site retains (route, editor mapping or exposure grant) is never removed under it.
        val removal = operation == DesignTransition.DISCARD || operation == DesignTransition.PURGE
        if (removal && SiteRetention.retains(transaction, address, expected.version)) conflict(address.kind)
        val selection = selected(rows, target, operation)
        admission.change(target, operation, selection)
        return TransitionPlan(rows, head, selection, !unchanged(target, operation, selection))
    }

    private fun selected(
        rows: DesignRows,
        target: DesignVersion,
        operation: DesignTransition,
    ): Int? {
        val current = target.head.currentVersion
        val number = target.version
        val kind = target.head.address.kind
        if (target.status !in allowed(operation)) conflict(kind)
        return when (operation) {
            DesignTransition.RELEASE, DesignTransition.SWITCH -> number
            DesignTransition.RESTORE -> if (current == null || current < number) number else current
            DesignTransition.DISCARD, DesignTransition.PURGE -> if (current == number) rows.fallback(excluding = number) else current
        }
    }

    private fun allowed(operation: DesignTransition): Set<DesignStatus> =
        when (operation) {
            DesignTransition.RELEASE -> setOf(DesignStatus.DRAFT, DesignStatus.RELEASED)
            DesignTransition.SWITCH -> setOf(DesignStatus.RELEASED)
            DesignTransition.DISCARD -> setOf(DesignStatus.RELEASED, DesignStatus.DISCARDED)
            DesignTransition.RESTORE -> setOf(DesignStatus.DISCARDED, DesignStatus.RELEASED)
            DesignTransition.PURGE -> setOf(DesignStatus.DRAFT)
        }

    private fun unchanged(
        target: DesignVersion,
        operation: DesignTransition,
        selection: Int?,
    ): Boolean =
        when (operation) {
            DesignTransition.SWITCH -> selection == target.head.currentVersion
            DesignTransition.RESTORE, DesignTransition.RELEASE -> target.status == DesignStatus.RELEASED
            DesignTransition.DISCARD -> target.status == DesignStatus.DISCARDED
            DesignTransition.PURGE -> false
        }

    private fun writeStatus(
        rows: DesignRows,
        version: Int,
        operation: DesignTransition,
        actor: UUID,
    ) {
        val table = rows.tables.versions
        val predicate = "WHERE workspace_id = ? AND object_id = ? AND version = ?"
        val key = listOf<Any>(rows.address.workspaceId, rows.address.id, version)
        val auditKey = listOf(actor) + key
        val count =
            when (operation) {
                DesignTransition.SWITCH -> {
                    return
                }

                DesignTransition.PURGE -> {
                    rows.execute("DELETE FROM $table $predicate AND status = 'DRAFT'", key)
                }

                DesignTransition.RESTORE -> {
                    rows.execute("UPDATE $table SET status = 'RELEASED', discarded_at = NULL, discarded_by = NULL $predicate", key)
                }

                DesignTransition.DISCARD -> {
                    rows.execute("UPDATE $table SET status = 'DISCARDED', discarded_at = now(), discarded_by = ? $predicate", auditKey)
                }

                DesignTransition.RELEASE -> {
                    rows.execute("UPDATE $table SET status = 'RELEASED', released_at = now(), released_by = ? $predicate", auditKey)
                }
            }
        check(count == 1) { "The locked design version disappeared" }
    }

    private fun requireAuthoring(kind: DesignKind) {
        if (!authoring) {
            val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_AUTHORING_DISABLED else PagesErrorCodes.SHAPE_AUTHORING_DISABLED
            throw DatapipelinesException(code, "Authoring is disabled")
        }
    }

    private fun missing(kind: DesignKind): Nothing {
        val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_NOT_FOUND else PagesErrorCodes.SHAPE_NOT_FOUND
        throw DatapipelinesException(code, "Design not found")
    }

    private fun conflict(kind: DesignKind): Nothing {
        val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_CONFLICT else PagesErrorCodes.SHAPE_CONFLICT
        throw DatapipelinesException(code, "The design changed or the requested transition is invalid")
    }
}
