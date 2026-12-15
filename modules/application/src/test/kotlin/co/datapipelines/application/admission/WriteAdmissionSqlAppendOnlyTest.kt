package co.datapipelines.application.admission

import co.datapipelines.application.TestRepoFiles
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Append-only and guarded-update guard for `write_fences`, `write_admissions`, and
 * `write_admission_fences` across all production SQL in `modules/application/src/main/kotlin`
 * (#1285 §A.1, following `ScheduleTrailAppendOnlyTest`).
 *
 * Because metadata retains V70's table DML grants and V53's lake-only trigger rule, this guard
 * enforces at build time that production code contains:
 * - Zero DELETE or TRUNCATE statements against any of the three tables.
 * - Zero UPDATE statements against `write_admission_fences`.
 * - Guarded UPDATEs only on `write_fences` (matching `fence_key`, `epoch`, and `closed = FALSE`)
 *   and on `write_admissions` (matching `decision_id`, `command_digest`, and `state = 'admitted'`,
 *   modifying only `state`, `receipt_ref`, `settled_at`).
 */
class WriteAdmissionSqlAppendOnlyTest {
    @Test
    fun `production SQL obeys append-only and guarded-update rules with nonzero expected sites`() {
        val sources =
            File(TestRepoFiles.root, "modules/application/src/main/kotlin")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { it.name to it.readText() }

        val audit = auditSources(sources)
        withClue("Forbidden SQL on write admission tables:\n${audit.violations.joinToString("\n")}") {
            audit.violations.shouldBeEmpty()
        }
        withClue("Expected nonzero INSERT sites for write_fences") { audit.fenceInserts shouldBeGreaterThan 0 }
        withClue("Expected nonzero INSERT sites for write_admissions") { audit.admissionInserts shouldBeGreaterThan 0 }
        withClue("Expected nonzero INSERT sites for write_admission_fences") { audit.linkInserts shouldBeGreaterThan 0 }
        withClue("Expected nonzero guarded UPDATE sites for write_fences") { audit.guardedFenceUpdates shouldBeGreaterThan 0 }
        withClue("Expected the one guarded reopen of a continuing fence (#1286)") { audit.guardedFenceReopens shouldBe 1 }
        withClue("Expected nonzero guarded UPDATE sites for write_admissions") { audit.guardedAdmissionUpdates shouldBeGreaterThan 0 }
    }

    @Test
    fun `positive controls reject planted delete, unguarded update, and terminal row overwrite`() {
        val plantedDelete =
            auditSources(mapOf("Planted.kt" to """val sql = "DELETE FROM write_admissions WHERE decision_id = :id""""))
        plantedDelete.violations.shouldNotBeEmpty()

        val plantedLinkUpdate =
            auditSources(mapOf("Planted.kt" to """val sql = "UPDATE write_admission_fences SET epoch = 2 WHERE decision_id = :id""""))
        plantedLinkUpdate.violations.shouldNotBeEmpty()

        val unguardedFenceUpdate =
            auditSources(mapOf("Planted.kt" to """val sql = "UPDATE write_fences SET closed = TRUE WHERE fence_key = :fenceKey""""))
        unguardedFenceUpdate.violations.shouldNotBeEmpty()

        // #1286: a reopen that does not require the fence's own transition id is refused, and so is one that moves the epoch.
        val foreignReopen =
            auditSources(
                mapOf(
                    "Planted.kt" to
                        "val sql = \"UPDATE write_fences SET closed = FALSE, transition_id = NULL " +
                        "WHERE fence_key = :k AND epoch = :e AND closed = TRUE\"",
                ),
            )
        foreignReopen.violations.shouldNotBeEmpty()
        val epochReopen =
            auditSources(
                mapOf(
                    "Planted.kt" to
                        "val sql = \"UPDATE write_fences SET closed = FALSE, transition_id = NULL, epoch = 1 " +
                        "WHERE fence_key = :k AND epoch = :e AND closed = TRUE AND transition_id = :t\"",
                ),
            )
        epochReopen.violations.shouldNotBeEmpty()

        val terminalOverwrite =
            auditSources(
                mapOf(
                    "Planted.kt" to
                        """val sql = "UPDATE write_admissions SET state = 'cancelled', settled_at = NOW() WHERE decision_id = :id"""",
                ),
            )
        terminalOverwrite.violations.shouldNotBeEmpty()

        val immutableColumnOverwrite =
            auditSources(
                mapOf(
                    "Planted.kt" to
                        """
                        val sql = "UPDATE write_admissions SET state = :state, subject_id = :s
                         WHERE decision_id = :decisionId AND command_digest = :commandDigest AND state = 'admitted'"
                        """.trimIndent(),
                ),
            )
        immutableColumnOverwrite.violations.shouldNotBeEmpty()
    }

    private data class AuditResult(
        val violations: List<String>,
        val fenceInserts: Int,
        val admissionInserts: Int,
        val linkInserts: Int,
        val guardedFenceUpdates: Int,
        val guardedFenceReopens: Int,
        val guardedAdmissionUpdates: Int,
    )

    private fun auditSources(sources: Map<String, String>): AuditResult {
        val violations = mutableListOf<String>()
        var fenceInserts = 0
        var admissionInserts = 0
        var linkInserts = 0
        var guardedFenceUpdates = 0
        var guardedFenceReopens = 0
        var guardedAdmissionUpdates = 0

        for ((file, raw) in sources) {
            val normalized = raw.replace(WHITESPACE, " ")
            FORBIDDEN_DML.findAll(normalized).forEach { violations += "$file: forbidden DML '${it.value}'" }
            fenceInserts += FENCE_INSERT.findAll(normalized).count()
            admissionInserts += ADMISSION_INSERT.findAll(normalized).count()
            linkInserts += LINK_INSERT.findAll(normalized).count()

            for (match in FENCE_UPDATE_STMT.findAll(normalized)) {
                when {
                    isGuardedFenceUpdate(match.value) -> guardedFenceUpdates++
                    isGuardedFenceReopen(match.value) -> guardedFenceReopens++
                    else -> violations += "$file: unguarded write_fences update '${match.value.take(SNIPPET_LIMIT)}'"
                }
            }
            for (match in ADMISSION_UPDATE_STMT.findAll(normalized)) {
                if (isGuardedAdmissionUpdate(match.value)) {
                    guardedAdmissionUpdates++
                } else {
                    violations += "$file: unguarded or immutable write_admissions update '${match.value.take(SNIPPET_LIMIT)}'"
                }
            }
        }
        return AuditResult(
            violations = violations,
            fenceInserts = fenceInserts,
            admissionInserts = admissionInserts,
            linkInserts = linkInserts,
            guardedFenceUpdates = guardedFenceUpdates,
            guardedFenceReopens = guardedFenceReopens,
            guardedAdmissionUpdates = guardedAdmissionUpdates,
        )
    }

    private fun isGuardedFenceUpdate(stmt: String): Boolean {
        val setClause = stmt.substringAfter("SET ", "").substringBefore(" WHERE ", "")
        val whereClause = stmt.substringAfter(" WHERE ", "")
        val assigned = assignedColumns(setClause)
        return assigned == ALLOWED_FENCE_SET &&
            whereClause.contains("fence_key =") &&
            whereClause.contains("epoch =") &&
            whereClause.contains("closed = FALSE", ignoreCase = true)
    }

    /**
     * #1286: the one reopen of a continuing fence after a completed switch or reduction. It may only clear `closed` and
     * `transition_id`, and only on the fence its own transition closed, at that transition's advanced epoch.
     */
    private fun isGuardedFenceReopen(stmt: String): Boolean {
        val setClause = stmt.substringAfter("SET ", "").substringBefore(" WHERE ", "")
        val whereClause = stmt.substringAfter(" WHERE ", "")
        return assignedColumns(setClause) == ALLOWED_REOPEN_SET &&
            setClause.contains("closed = FALSE", ignoreCase = true) &&
            setClause.contains("transition_id = NULL", ignoreCase = true) &&
            whereClause.contains("fence_key =") &&
            whereClause.contains("epoch =") &&
            whereClause.contains("closed = TRUE", ignoreCase = true) &&
            whereClause.contains("transition_id = :")
    }

    private fun isGuardedAdmissionUpdate(stmt: String): Boolean {
        val setClause = stmt.substringAfter("SET ", "").substringBefore(" WHERE ", "")
        val whereClause = stmt.substringAfter(" WHERE ", "")
        val assigned = assignedColumns(setClause)
        return assigned == ALLOWED_ADMISSION_SET &&
            whereClause.contains("decision_id =") &&
            whereClause.contains("command_digest =") &&
            whereClause.contains("state = 'admitted'")
    }

    private fun assignedColumns(setClause: String): Set<String> =
        setClause
            .split(',')
            .mapNotNull { part -> part.substringBefore('=').trim().takeIf { it.isNotEmpty() } }
            .toSet()

    private companion object {
        const val SNIPPET_LIMIT = 140
        val WHITESPACE = Regex("\\s+")
        val ALLOWED_FENCE_SET = setOf("epoch", "closed", "transition_id")
        val ALLOWED_REOPEN_SET = setOf("closed", "transition_id")
        val ALLOWED_ADMISSION_SET = setOf("state", "receipt_ref", "settled_at")

        val FORBIDDEN_DML =
            Regex(
                "(?i)(DELETE\\s+FROM\\s+(?:public\\.)?(?:write_fences|write_admissions|write_admission_fences)" +
                    "|TRUNCATE\\s+(?:TABLE\\s+)?(?:public\\.)?(?:write_fences|write_admissions|write_admission_fences)" +
                    "|UPDATE\\s+(?:public\\.)?write_admission_fences\\b)",
            )
        val FENCE_INSERT = Regex("(?i)INSERT\\s+INTO\\s+(?:public\\.)?write_fences\\b")
        val ADMISSION_INSERT = Regex("(?i)INSERT\\s+INTO\\s+(?:public\\.)?write_admissions\\b")
        val LINK_INSERT = Regex("(?i)INSERT\\s+INTO\\s+(?:public\\.)?write_admission_fences\\b")
        val FENCE_UPDATE_STMT = Regex("(?i)UPDATE\\s+(?:public\\.)?write_fences\\s+SET\\b[^\"]*")
        val ADMISSION_UPDATE_STMT = Regex("(?i)UPDATE\\s+(?:public\\.)?write_admissions\\s+SET\\b[^\"]*")
    }
}
