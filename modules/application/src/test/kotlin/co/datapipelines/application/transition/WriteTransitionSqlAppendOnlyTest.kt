package co.datapipelines.application.transition

import co.datapipelines.application.TestRepoFiles
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Append-only and guarded-write guard for V73's tables across all production SQL in `modules/application/src/main/kotlin`
 * (#1286 §A.1, D1; the sibling of `WriteAdmissionSqlAppendOnlyTest`). The runtime login keeps V70's full table DML, so
 * this build-time scan is what holds:
 *
 * - `write_transitions`, `write_transition_fences`, `write_transition_decisions`: never deleted or truncated; fences and
 *   decisions never updated; a transition updated only from `pending` (state, active revision, completion time) or once
 *   from `exchanged_at IS NULL` on a completed one.
 * - `write_recovery_work`: deleted only under the claim's lease token; every update carries the lease token, the
 *   unleased-or-expired predicate, or is the `SKIP LOCKED` claim.
 * - `write_restore_holds`: never deleted or truncated; upserted to active advancing `hold_epoch` with every release
 *   column cleared, or released once from `active = TRUE AND hold_epoch = :expectedEpoch` with checkpoints and key pin.
 * - `write_hold_permits`: advances from `in_flight` to `uncertain` or from either state to `quiesced`.
 *   Mutations use the exact permit key and epoch; paired release deletes only named `quiesced` rows.
 */
class WriteTransitionSqlAppendOnlyTest {
    @Test
    fun `production SQL obeys the transition, work-queue, hold and permit write rules at every expected site`() {
        val sources =
            File(TestRepoFiles.root, "modules/application/src/main/kotlin")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { it.name to it.readText() }
        val audit = audit(sources)
        withClue("Forbidden SQL on V73 tables:\n${audit.violations.joinToString("\n")}") { audit.violations.shouldBeEmpty() }
        withClue("guarded write sites by kind: ${audit.sites}") {
            audit.sites shouldBe
                mapOf(
                    "hold_place" to 1,
                    "hold_release" to 1,
                    "permit_delete" to 2,
                    "permit_uncertain" to 1,
                    "permit_quiesced" to 1,
                    "transition_finish" to 1,
                    "transition_exchange" to 1,
                    "work_delete" to 1,
                    "work_update" to 5,
                )
        }
    }

    @Test
    fun `positive controls reject planted deletes, unguarded updates, missing hold_epoch guards and timer-based permit deletes`() {
        val planted =
            listOf(
                "\"DELETE FROM write_transitions WHERE transition_id = :id\"",
                "\"TRUNCATE write_transition_decisions\"",
                "\"UPDATE write_transition_fences SET advanced_epoch = 3 WHERE transition_id = :id\"",
                "\"UPDATE write_transitions SET state = 'pending' WHERE transition_id = :id\"",
                "\"UPDATE write_transitions SET exchanged_at = NULL WHERE transition_id = :id AND state = 'completed'\"",
                "\"UPDATE write_recovery_work SET next_attempt_at = now() WHERE decision_id = :id\"",
                "\"DELETE FROM write_recovery_work WHERE decision_id = :id\"",
                "\"UPDATE write_transitions SET state = :state, target_ref = :t WHERE transition_id = :id AND state = 'pending'\"",
                "\"UPDATE write_transitions SET provisioned_fence_key = :k WHERE transition_id = :id AND state = 'completed'\"",
                "\"UPDATE write_transitions SET exchanged_at = now() \" + " +
                    "\"WHERE transition_id = :id AND state = 'completed' AND exchanged_at IS NULL\"",
                "\"DELETE FROM write_restore_holds WHERE datasource_id = :ds\"",
                "\"TRUNCATE TABLE public.write_restore_holds\"",
                "\"UPDATE write_restore_holds SET active = FALSE WHERE datasource_id = :ds AND active = TRUE\"",
                "\"UPDATE write_restore_holds SET active = FALSE, reactivated_at = now(), metadata_checkpoint_at = :m, \" + " +
                    "\"writer_checkpoint_at = :w, key_pin_sha256 = :k WHERE datasource_id = :ds AND active = TRUE\"",
                "\"INSERT INTO write_restore_holds (datasource_id, reason) VALUES (:ds, :r) \" + " +
                    "\"ON CONFLICT (datasource_id) DO UPDATE SET active = TRUE, reactivated_at = NULL, \" + " +
                    "\"metadata_checkpoint_at = NULL, writer_checkpoint_at = NULL, key_pin_sha256 = NULL\"",
                "\"TRUNCATE TABLE public.write_hold_permits\"",
                "\"DELETE FROM write_hold_permits WHERE datasource_id = :ds\"",
                "\"DELETE FROM write_hold_permits WHERE datasource_id = :ds AND deadline_at <= pg_catalog.clock_timestamp()\"",
                "\"UPDATE write_hold_permits SET state = 'in_flight' WHERE permit_id = :permitId AND datasource_id = :ds\"",
                "\"UPDATE write_hold_permits SET state = 'uncertain' WHERE datasource_id = :ds\"",
            )
        planted.forEach { sql ->
            withClue(sql) { audit(mapOf("Planted.kt" to "val sql = $sql")).violations.shouldNotBeEmpty() }
        }
    }

    @Test
    fun `positive controls reject unguarded permit state changes and paired deletes`() {
        val planted =
            listOf(
                "DELETE FROM write_hold_permits WHERE datasource_id = :ds AND permit_id IN (:permitIds)",
                "UPDATE write_hold_permits SET state = 'uncertain' WHERE $SINGLE_PERMIT_GUARD",
                "UPDATE write_hold_permits SET $QUIESCENCE_ASSIGNMENTS " +
                    "WHERE $SINGLE_PERMIT_GUARD AND state IN ('in_flight', 'uncertain') AND deadline_at <= pg_catalog.clock_timestamp()",
                "UPDATE write_hold_permits SET $QUIESCENCE_ASSIGNMENTS WHERE state IN ('in_flight', 'uncertain')",
            )
        planted.forEach { sql ->
            withClue(sql) { audit(mapOf("Planted.kt" to "val sql = \"$sql\"")).violations.shouldNotBeEmpty() }
        }
    }

    private data class Audit(
        val violations: List<String>,
        val sites: Map<String, Int>,
    )

    private fun audit(sources: Map<String, String>): Audit {
        val violations = mutableListOf<String>()
        val sites = sortedMapOf<String, Int>()
        sources.forEach { (file, raw) -> auditFile(file, raw, violations, sites) }
        return Audit(violations, sites)
    }

    private fun auditFile(
        file: String,
        raw: String,
        violations: MutableList<String>,
        sites: MutableMap<String, Int>,
    ) {
        for (literal in literals(raw)) {
            val sql = literal.replace(WHITESPACE, " ").trim()
            FORBIDDEN.findAll(sql).forEach { violations += "$file: forbidden '${it.value}'" }
            val kind = classify(sql) ?: continue
            if (kind.startsWith("!")) {
                violations += "$file: ${kind.drop(1)} '${sql.take(SNIPPET)}'"
            } else {
                sites.merge(kind, 1, Int::plus)
            }
        }
    }

    /** The guarded-write kind of one SQL literal, `!reason` for a violation, or null when it writes none of these tables. */
    private fun classify(sql: String): String? {
        val transitionUpdate = TRANSITION_UPDATE.find(sql)?.value
        val holdUpdate = HOLD_UPDATE.find(sql)?.value
        val permitUpdate = PERMIT_UPDATE.find(sql)?.value
        return when {
            transitionUpdate != null -> classifyTransition(transitionUpdate)
            holdUpdate != null -> classifyHold(holdUpdate)
            permitUpdate != null -> classifyPermitUpdate(permitUpdate)
            PERMIT_DELETE.find(sql) != null -> classifyPermitDelete(sql)
            WORK_DELETE.find(sql) != null -> if (sql.contains("AND lease_id = :lease")) "work_delete" else "!work delete without lease"
            WORK_UPDATE.find(sql) != null -> if (workUpdateGuarded(sql)) "work_update" else "!work update without lease or claim guard"
            else -> null
        }
    }

    private fun assignedColumns(stmt: String): Set<String> =
        stmt
            .substringAfter("SET ")
            .substringBefore(" WHERE ")
            .split(", ")
            .map { it.substringBefore(" =").trim() }
            .toSet()

    private fun classifyHold(stmt: String): String {
        val placed =
            stmt.contains("SET active = TRUE") &&
                stmt.contains("hold_epoch = write_restore_holds.hold_epoch + 1") &&
                RELEASE_COLUMNS.all { stmt.contains("$it = NULL") }
        val where = stmt.substringAfter(" WHERE ", "")
        val released =
            stmt.contains("SET active = FALSE") &&
                assignedColumns(stmt) == RELEASE_COLUMNS + "active" &&
                where.contains("datasource_id = :ds") &&
                where.contains("active = TRUE") &&
                where.contains("AND hold_epoch = :expectedEpoch")
        return when {
            placed && !stmt.contains(" WHERE ") -> "hold_place"
            released -> "hold_release"
            else -> "!unguarded write_restore_holds write"
        }
    }

    private fun classifyPermitUpdate(stmt: String): String {
        val set = stmt.substringAfter(" SET ").substringBefore(" WHERE ")
        val where = stmt.substringAfter(" WHERE ", "")
        return when {
            set == "state = 'uncertain'" && where == "$SINGLE_PERMIT_GUARD AND state = 'in_flight'" -> "permit_uncertain"
            set == QUIESCENCE_ASSIGNMENTS && where == "$SINGLE_PERMIT_GUARD AND state IN ('in_flight', 'uncertain')" -> "permit_quiesced"
            else -> "!unguarded write_hold_permits update"
        }
    }

    private fun classifyPermitDelete(sql: String): String {
        val where = sql.substringAfter(" WHERE ", "")
        return when (where) {
            SINGLE_PERMIT_GUARD, "datasource_id = :ds AND permit_id IN (:permitIds) AND state = 'quiesced'" -> "permit_delete"
            else -> "!unguarded or timer-based write_hold_permits delete"
        }
    }

    private fun classifyTransition(stmt: String): String {
        val set = assignedColumns(stmt)
        val where = stmt.substringAfter(" WHERE ", "")
        return when {
            set == FINISH_SET && where.contains("transition_id = :id") && where.contains("state = 'pending'") -> "transition_finish"
            set == EXCHANGE_SET && EXCHANGE_GUARDS.all(where::contains) -> "transition_exchange"
            else -> "!unguarded write_transitions update"
        }
    }

    private fun workUpdateGuarded(sql: String): Boolean =
        sql.contains("lease_id = :lease") ||
            (
                sql.contains("(lease_id IS NULL OR lease_until < pg_catalog.clock_timestamp())") &&
                    (sql.contains("FOR UPDATE SKIP LOCKED") || sql.contains("decision_id IN (:ids)"))
            )

    private fun literals(source: String): List<String> =
        TRIPLE.findAll(source).map { it.groupValues[1] }.toList() +
            SINGLE.findAll(source.replace(TRIPLE, "")).map { it.groupValues[1] }.toList()

    private companion object {
        const val SNIPPET = 140
        val WHITESPACE = Regex("\\s+")
        val TRIPLE = Regex("\"\"\"(.*?)\"\"\"", RegexOption.DOT_MATCHES_ALL)
        val SINGLE = Regex("\"((?:[^\"\\\\\\n]|\\\\.)*)\"")
        val FORBIDDEN =
            Regex(
                "(?i)(DELETE\\s+FROM\\s+(?:public\\.)?write_(?:transition(?:s|_fences|_decisions)|restore_holds)\\b" +
                    "|TRUNCATE\\s+(?:TABLE\\s+)?(?:public\\.)?write_(?:transition(?:s|_fences|_decisions)" +
                    "|recovery_work|restore_holds|hold_permits)\\b" +
                    "|UPDATE\\s+(?:public\\.)?write_transition_(?:fences|decisions)\\b)",
            )
        val TRANSITION_UPDATE = Regex("(?i)UPDATE\\s+(?:public\\.)?write_transitions\\s+SET\\b.*")
        val WORK_UPDATE = Regex("(?i)UPDATE\\s+(?:public\\.)?write_recovery_work\\b")
        val WORK_DELETE = Regex("(?i)DELETE\\s+FROM\\s+(?:public\\.)?write_recovery_work\\b")
        val PERMIT_UPDATE = Regex("(?i)UPDATE\\s+(?:public\\.)?write_hold_permits\\s+SET\\b.*")
        val PERMIT_DELETE = Regex("(?i)DELETE\\s+FROM\\s+(?:public\\.)?write_hold_permits\\b")
        val FINISH_SET = setOf("state", "active_revision", "completed_at", "provisioned_fence_key")
        val EXCHANGE_SET = setOf("exchanged_at")
        val EXCHANGE_GUARDS = listOf("exchanged_at IS NULL", "state = 'completed'", "pg_catalog.clock_timestamp() < proof_expires_at")
        val HOLD_UPDATE =
            Regex("(?i)(UPDATE\\s+(?:public\\.)?write_restore_holds\\s+SET\\b|INSERT\\s+INTO\\s+(?:public\\.)?write_restore_holds\\b).*")
        val RELEASE_COLUMNS = setOf("reactivated_at", "metadata_checkpoint_at", "writer_checkpoint_at", "key_pin_sha256")
        const val SINGLE_PERMIT_GUARD = "permit_id = :permitId AND datasource_id = :ds AND hold_epoch = :holdEpoch"
        const val QUIESCENCE_ASSIGNMENTS = "state = 'quiesced', quiesced_at = pg_catalog.clock_timestamp()"
    }
}
