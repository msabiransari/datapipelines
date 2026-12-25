package co.datapipelines.integration

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.util.UUID

/** One row at the checkpoint: where it lives, the column and value that name it, and its values. */
internal data class SavedRow(
    val table: String,
    val key: String,
    val id: UUID,
    val data: String,
)

internal const val MISSING_LINK_PROVIDER = "23502:provider_id"

/** What block E needs to put a staged row back, and the decision that had settled it. */
internal data class SavedStagedRow(
    val source: UUID,
    val kind: LossKind,
    val owner: UUID,
    val email: String?,
    val issuer: String,
    val subject: String,
    val witnessed: Pair<String, String>,
    val outcome: String,
) {
    fun restore(decision: DirectoryRepairRunbook.Decision) =
        if (kind == LossKind.LINK) {
            decision.restoreLink(source, owner, issuer, subject)
        } else {
            decision.restorePerson(source, requireNotNull(email), issuer, subject, witnessed)
        }
}

/** A built [LossState], read once: what each of its rows holds, and every ID that existed before the loss. */
internal class LossInstallationState(
    state: LossState,
    installation: LossInstallation,
) {
    val db = installation.db
    val source = installation.source
    val sourceKind = state.kind.sourceKind
    val name = "${state.kind}_${state.stage}_${state.condition}".lowercase()
    private val reader = db.ownerConnection()
    val saved: Map<LossRow, SavedRow> = LossRow.entries.mapNotNull { row -> read(state, row)?.let { row to it } }.toMap()
    val staged: SavedStagedRow = stagedRow(state)

    /** V3 ran on this installation before the loss, so no later start runs its backfill again. */
    val v3Applied: Boolean =
        state.stage.hasBusiness &&
            "3" in reader.queryForList("SELECT version FROM business_auth.flyway_schema_history WHERE success", String::class.java)

    /** The property that decides a refused restore: the person had no directory reference at the checkpoint. */
    val withoutReference: Boolean =
        state.kind != LossKind.LINK && saved[LossRow.SOURCE]?.data?.contains("\"auth_identity_id\": null") == true

    val v1Link: Boolean =
        state.kind == LossKind.LINK &&
            saved[LossRow.SOURCE]?.let { !LOSS_ROW_JSON.readTree(it.data).has("provider_id") } == true

    val knownIds: Set<String> = UUID_TEXT.findAll(directoryState(reader).joinToString("\n")).map { it.value }.toSet()

    init {
        withClue("$state holds the rows it is said to hold") { saved.keys shouldBe state.rows }
    }

    private fun read(
        state: LossState,
        row: LossRow,
    ): SavedRow? {
        val person = state.kind != LossKind.LINK
        return when (row) {
            LossRow.STAGED -> {
                row("public.auth_directory_inventory", "source_id", source)
            }

            LossRow.SOURCE -> {
                row(if (person) "public.users" else "business_auth.identity_links", "id", source)
            }

            LossRow.DIRECTORY -> {
                if (person) row("public.auth_identities", "local_account_id", source) else null
            }

            LossRow.BINDING -> {
                reader
                    .queryForList(
                        "SELECT b.id FROM public.auth_identity_bindings b JOIN public.auth_directory_inventory i ON i.source_id = ? " +
                            "WHERE b.side = i.side AND b.local_account_id = i.owner_id AND b.subject = i.raw_subject",
                        UUID::class.java,
                        source,
                    ).singleOrNull()
                    ?.let { row("public.auth_identity_bindings", "id", it) }
            }
        }
    }

    private fun row(
        table: String,
        key: String,
        id: UUID,
    ): SavedRow? =
        reader
            .queryForList("SELECT to_jsonb(t)::text FROM $table t WHERE $key = ?", String::class.java, id)
            .singleOrNull()
            ?.let { SavedRow(table, key, id, it) }

    private fun stagedRow(state: LossState): SavedStagedRow =
        reader
            .query(
                "SELECT owner_id, normalized_email, raw_issuer, raw_subject, witnessed_issuer, witnessed_subject " +
                    "FROM public.auth_directory_inventory WHERE source_id = ?",
                { rows, _ ->
                    SavedStagedRow(
                        source,
                        state.kind,
                        rows.getObject("owner_id", UUID::class.java),
                        rows.getString("normalized_email"),
                        rows.getString("raw_issuer"),
                        rows.getString("raw_subject"),
                        rows.getString("witnessed_issuer") to rows.getString("witnessed_subject"),
                        if (state.condition == LossCondition.SOURCE_REMOVED) {
                            DirectoryRepairRunbook.SOURCE_REMOVED
                        } else {
                            DirectoryRepairRunbook.RELEASED
                        },
                    )
                },
                source,
            ).single()
}

/** One case's own copy of an installation. Rows are taken and put back by the migration login and read by the owner. */
internal class LossCaseDatabase(
    val db: UpgradedInstallation,
    private val installation: LossInstallationState,
) {
    val v3Applied get() = installation.v3Applied
    private val reader = db.ownerConnection()
    private val migrator = requireNotNull(db.jdbc.dataSource)

    /** Deletes [rows] in the first order PostgreSQL accepts; when it accepts none, the constraints that refused them. */
    fun delete(rows: List<SavedRow>): Set<String>? {
        val refusals =
            orders(rows).map { order ->
                val refusal =
                    inTransaction { jdbc ->
                        order.forEach {
                            jdbc.update("DELETE FROM ${it.table} WHERE ${it.key} = ?", it.id) shouldBe
                                1
                        }
                    }
                refusal ?: return null
            }
        refusals.forEach { withClue("every order fails on a foreign key") { it.substringBefore(':') shouldBe "23503" } }
        return refusals.map { it.substringAfter(':') }.toSortedSet()
    }

    /** The verified restore, row by row in the runbook's order; what refused the source, or null when every row went back. */
    fun restoreRows(
        lost: List<SavedRow>,
        installation: LossInstallationState,
    ): String? {
        val (staged, others) = lost.partition { it == installation.saved[LossRow.STAGED] }
        val first = if (installation.sourceKind == "system_user") "public.auth_identities" else "public.auth_identity_bindings"
        val refusal =
            inTransaction { jdbc ->
                others
                    .sortedBy {
                        if (it.table == first) {
                            0
                        } else if (it == installation.saved[LossRow.SOURCE]) {
                            1
                        } else {
                            2
                        }
                    }.forEach {
                        jdbc.update(
                            "INSERT INTO ${it.table} SELECT * FROM jsonb_populate_record(NULL::${it.table}, ?::jsonb)",
                            it.data,
                        ) shouldBe
                            1
                    }
            }
        if (refusal == null && staged.isNotEmpty()) {
            db.runbook.decide {
                installation.staged.restore(this)
                release(installation.sourceKind, installation.source, installation.staged.outcome)
            }
        }
        return refusal
    }

    fun bindingIds(): Set<String> =
        reader
            .queryForList("SELECT id::text FROM public.auth_identity_bindings", String::class.java)
            .map {
                checkNotNull(it) { "the query selects only non-null values" }
            }.toSet()

    /** Which staged row records which binding. */
    fun recordedBindings(): Set<String> =
        reader
            .queryForList(
                "SELECT source_id || ':' || binding_id FROM public.auth_directory_inventory WHERE binding_id IS NOT NULL",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
            .toSet()

    fun disputes(): Long = count("public.auth_directory_inventory WHERE disposition LIKE 'CONFLICT%'")

    fun assertLostV1LinkUnbound() {
        count("business_auth.identity_links WHERE id = '${installation.source}'") shouldBe 0
        reader.queryForList(
            "SELECT id FROM public.auth_identity_bindings WHERE side = 'business' AND local_account_id = ? AND subject = ?",
            UUID::class.java,
            installation.staged.owner,
            installation.staged.subject,
        ) shouldBe emptyList()
    }

    fun assertV1LinkRestoreControls(source: SavedRow) {
        val issuer = installation.staged.issuer
        val wrongProvider =
            reader
                .queryForList(
                    "SELECT id::text FROM public.auth_providers WHERE protocol = 'oidc' AND issuer_uri <> ? ORDER BY id LIMIT 1",
                    String::class.java,
                    issuer,
                ).single()
        val wrongRow =
            (LOSS_ROW_JSON.readTree(source.data) as ObjectNode).put("provider_id", wrongProvider).put("provider_protocol", "oidc")
        restoreRows(listOf(source.copy(data = wrongRow.toString())), installation) shouldBe "23503:fk_business_identity_links_provider"
        assertLostV1LinkUnbound()
        val missingIssuer = (LOSS_ROW_JSON.readTree(source.data) as ObjectNode).put("issuer", "https://no-loss-provider.invalid")
        db.runbook.decide { restoreV1Link(missingIssuer.toString()) shouldBe 0 }
        assertLostV1LinkUnbound()
    }

    fun assertRestoredV1Link(source: SavedRow) {
        reader.queryForObject(
            "SELECT (to_jsonb(l) - ARRAY['provider_id', 'provider_protocol'])::text FROM business_auth.identity_links l WHERE id = ?",
            String::class.java,
            source.id,
        ) shouldBe source.data
        val provider =
            reader
                .queryForList(
                    "SELECT id FROM public.auth_providers WHERE protocol = 'oidc' AND issuer_uri = ?",
                    UUID::class.java,
                    installation.staged.issuer,
                ).single()
        reader.queryForObject(
            "SELECT provider_id FROM business_auth.identity_links WHERE id = ?",
            UUID::class.java,
            source.id,
        ) shouldBe provider
    }

    /** The person or link itself, and every directory row and binding that names the person. */
    fun rowsNaming(person: UUID): Long =
        listOf("users WHERE id", "auth_identities WHERE local_account_id", "auth_identity_bindings WHERE local_account_id")
            .sumOf { count("public.$it = '$person'") }

    /** The whole directory without clocks, revisions and decision records; an ID made after the checkpoint reads `new`. */
    fun state(): List<String> =
        directoryState(reader)
            .map { line ->
                UUID_TEXT.replace(line) {
                    if (it.value in
                        installation.knownIds
                    ) {
                        it.value
                    } else {
                        "new"
                    }
                }
            }.sorted()

    private fun count(from: String): Long = requireNotNull(reader.queryForObject("SELECT count(*) FROM $from", Long::class.java))

    /** The SQLSTATE and its constraint or NOT NULL column, or null after commit. */
    private fun inTransaction(work: (JdbcTemplate) -> Unit): String? =
        try {
            TransactionTemplate(DataSourceTransactionManager(migrator)).executeWithoutResult { work(db.jdbc) }
            null
        } catch (refused: DataAccessException) {
            val cause = refused.mostSpecificCause as SQLException
            val detail = if (cause.sqlState == "23502") NOT_NULL_COLUMN else CONSTRAINT
            "${cause.sqlState}:${detail.find(cause.message.orEmpty())?.groupValues?.get(1)}"
        }

    private fun orders(rows: List<SavedRow>): List<List<SavedRow>> =
        if (rows.isEmpty()) listOf(emptyList()) else rows.flatMap { first -> orders(rows - first).map { listOf(first) + it } }

    private companion object {
        val CONSTRAINT = Regex("constraint \"([a-z_]+)\"")
        val NOT_NULL_COLUMN = Regex("null value in column \"([a-z_]+)\"")
    }
}

/** The login that owns the server: what another session sees. */
internal fun UpgradedInstallation.ownerConnection() = JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, ref.username, ref.password))

private val UUID_TEXT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val LOSS_ROW_JSON = jacksonObjectMapper()
private const val MOVING =
    "ARRAY['created_at','updated_at','revoked_at','generation','revision','decision_audit_id','decision_revision'," +
        "'decision_previous_disposition','decision_outcome']"

/** The phase and its counts, both checks, and every person, directory row, binding, staged row and link. */
private fun directoryState(jdbc: JdbcTemplate): List<String> {
    val links = jdbc.queryForObject("SELECT to_regclass('business_auth.identity_links') IS NOT NULL", Boolean::class.java) == true
    val rows =
        listOf(
            "SELECT 'readiness ' || concat_ws('|', phase, COALESCE(hold_reason, '-'), expected_system_count, observed_system_count, " +
                "expected_business_count, observed_business_count, outstanding_conflicts, quarantined_count, baseline_identity_digest) " +
                "FROM public.auth_directory_readiness",
            "SELECT 'check ' || conname || ' ' || convalidated FROM pg_catalog.pg_constraint " +
                "WHERE conrelid = 'public.users'::regclass AND contype = 'c'",
            "SELECT 'person ' || (to_jsonb(u) - $MOVING)::text FROM public.users u",
            "SELECT 'directory ' || (to_jsonb(i) - $MOVING)::text FROM public.auth_identities i",
            "SELECT 'binding ' || (to_jsonb(b) - $MOVING)::text FROM public.auth_identity_bindings b",
            // A removed source keeps its record; what was once found out about it is not part of what a restore puts back.
            "SELECT 'staged ' || (CASE WHEN conflict_detail = 'source_removed' THEN to_jsonb(s) - $MOVING - " +
                "ARRAY['identity_id','binding_id','provider_id','provider_revision','namespace_kind','namespace_value'] " +
                "ELSE to_jsonb(s) - $MOVING END)::text FROM public.auth_directory_inventory s",
        ) + if (links) listOf("SELECT 'link ' || (to_jsonb(l) - $MOVING)::text FROM business_auth.identity_links l") else emptyList()
    return rows.flatMap { jdbc.queryForList(it, String::class.java).map { checkNotNull(it) { "the query selects only non-null values" } } }
}
