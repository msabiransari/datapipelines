package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Every loss of a staged row, its source, its directory row or its binding, generated (#1337 r7 piece 4, r8 J3): the product
 * of [LegacyLossMatrix.states], every non-empty subset of the rows that exist there, and the next pass. A case is either
 * forbidden by a foreign key in every order, or it holds without binding anyone on two passes and then comes back: row by
 * row (`exact`), or by the audited removal and the whole checkpoint when PostgreSQL refuses the row alone. A V1 link
 * refused after V2 also comes back row by row with the provider derived from its issuer (`exact:v1-link`).
 */
class SharedLoginDirectoryLossMatrixIntegrationTest {
    private data class Case(
        val state: LossState,
        val lost: Set<LossRow>,
        val business: Boolean,
    ) {
        override fun toString() = "$state loses ${lost.joinToString("+")} next=${if (business) "on" else "off"}"
    }

    private data class Result(
        val case: Case,
        val run: String,
        val held: String,
        val restore: String,
        val failure: Throwable? = null,
    )

    private val twins = ConcurrentHashMap<Triple<LossState, Boolean, Boolean>, List<String>>()

    @Test
    fun `every generated loss holds, binds nobody and comes back only by the two documented ways`() {
        val bed = LegacyLossBed()
        val installations = LegacyLossMatrix.states.associateWith { LossInstallationState(it, bed.build(it)) }
        val cases =
            LegacyLossMatrix.states.flatMap { state ->
                state.losses.flatMap { lost -> state.nextPasses.map { Case(state, lost, it) } }
            }
        val size = LegacyLossMatrix.states.sumOf { ((1 shl it.rows.size) - 1) * it.nextPasses.size }
        val pool = Executors.newFixedThreadPool(WORKERS)
        val results =
            try {
                pool
                    .invokeAll(cases.mapIndexed { index, case -> Callable { judged(index, case, installations.getValue(case.state)) } })
                    .map { it.get() }
            } finally {
                pool.shutdownNow()
            }
        write(results)

        withClue(results.filter { it.failure != null }.joinToString("\n") { "${it.case}: ${it.failure?.message?.take(CLUE_CHARS)}" }) {
            results.count { it.failure != null } shouldBe 0
        }
        val exact = results.count { it.restore == EXACT }
        val v1Link = results.count { it.restore == EXACT_V1_LINK }
        val refused = results.count { it.restore.startsWith(REFUSED) }
        val forbidden = results.count { it.restore == FORBIDDEN }
        println("loss matrix: exact=$exact exact:v1-link=$v1Link refused=$refused forbidden=$forbidden product=$size")
        exact + v1Link + refused + forbidden shouldBe size
        listOf(exact, v1Link, refused, forbidden).forEach { it shouldBeGreaterThan 0 }
    }

    /** The removal is the whole login, not the source row alone: what is left of it holds, and names what to look for. */
    @Test
    fun `a removed person or link whose directory row or binding stayed is held until that is removed as well`() {
        val bed = LegacyLossBed()
        mapOf(
            LossKind.FEDERATED to "HELD:system_inventory_count_mismatch",
            LossKind.LINK to "HELD:business_bindings_unmatched",
        ).forEach { (kind, held) ->
            withClue(kind) {
                val state = LossState(kind, LossStage.BUSINESS_ON, LossCondition.PLAIN)
                val installation = LossInstallationState(state, bed.build(state))
                val db = LossCaseDatabase(installation.db, installation)
                db.delete(listOf(installation.saved.getValue(LossRow.SOURCE))) shouldBe null
                db.db.runbook.decide { release(installation.sourceKind, installation.source, DirectoryRepairRunbook.SOURCE_REMOVED) }
                repeat(PASSES) {
                    db.db.startDirectorySteps(business = true) shouldBe null
                    db.db.readiness() shouldBe held
                }
                db.delete((installation.saved - LossRow.SOURCE - LossRow.STAGED).values.toList()) shouldBe null
                repeat(PASSES) {
                    db.db.startDirectorySteps(business = true) shouldBe null
                    db.db.readiness() shouldBe "READY:-"
                }
                db.db.drop()
            }
        }
    }

    private fun judged(
        index: Int,
        case: Case,
        installation: LossInstallationState,
    ): Result =
        runCatching { judge(index, case, installation) }
            .getOrElse { Result(case, "failed", "-", "failed", it) }

    private fun judge(
        index: Int,
        case: Case,
        installation: LossInstallationState,
    ): Result {
        val db = LossCaseDatabase(installation.db.copyTo("loss_case_$index"), installation)
        val lost = case.lost.map(installation.saved::getValue)
        val needsCheckpoint = installation.withoutReference || (case.business && installation.v1Link)
        val dump = if (needsCheckpoint && LossRow.SOURCE in case.lost) db.db.checkpoint() else null
        val constraints = db.delete(lost)
        if (constraints != null) {
            db.db.drop(*listOfNotNull(dump).toTypedArray())
            return Result(case, "forbidden:${constraints.joinToString("+")}", "-", FORBIDDEN)
        }
        val held = assertHeldTwice(case, db)
        val refusal = db.restoreRows(lost, installation)
        val restore =
            when {
                refusal == null -> {
                    repeat(PASSES) { db.db.startDirectorySteps(case.business) }
                    db.state() shouldContainExactly intactTwin(case, installation)
                    EXACT
                }

                refusal == MISSING_LINK_PROVIDER && installation.v1Link && LossRow.SOURCE in case.lost -> {
                    assertV1LinkRecovery(index, case, db, installation, held, requireNotNull(dump))
                    EXACT_V1_LINK
                }

                else -> {
                    withClue("unexpected restore refusal $refusal; another shape is a question for the brief") {
                        installation.withoutReference shouldBe true
                        (refusal in setOf(IDENTITY_CHECK, RESERVED_CHECK)) shouldBe true
                    }
                    assertRefused(case, db, installation, held)
                    assertRemoved(case, db, installation)
                    assertCheckpointRestored(case, db, installation, requireNotNull(dump))
                    REFUSED + refusal.substringAfter(':')
                }
            }
        db.db.drop(*listOfNotNull(dump).toTypedArray())
        return Result(case, "run", held, restore)
    }

    /** K3. Each repair starts at the same hold after the rejected V1 insert. */
    private fun assertV1LinkRecovery(
        index: Int,
        case: Case,
        db: LossCaseDatabase,
        installation: LossInstallationState,
        held: String,
        dump: String,
    ) {
        val source = installation.saved.getValue(LossRow.SOURCE)
        db.assertLostV1LinkUnbound()
        val before = db.state()
        db.db.startDirectorySteps(case.business).orEmpty() shouldContain "business_auth V3 backfill stopped"
        db.db.readiness() shouldBe held
        db.state() shouldContainExactly before
        db.assertV1LinkRestoreControls(source)
        db.state() shouldContainExactly before

        withHeldLossCopy(db, installation, "loss_v1_restore_$index") { restored ->
            restored.db.runbook.decide {
                restoreV1Link(source.data) shouldBe 1
                if (LossRow.STAGED in case.lost) {
                    installation.staged.restore(this)
                    release(installation.sourceKind, installation.source, installation.staged.outcome)
                }
            }
            restored.assertRestoredV1Link(source)
            repeat(PASSES) { restored.db.startDirectorySteps(case.business) }
            restored.state() shouldContainExactly intactTwin(case, installation)
        }
        withHeldLossCopy(db, installation, "loss_v1_removed_$index") { removed ->
            assertRemoved(case, removed, installation)
            removed.assertLostV1LinkUnbound()
        }
        db.db.restore(dump)
        repeat(PASSES) { db.db.startDirectorySteps(case.business) }
        db.state() shouldContainExactly intactTwin(case, installation)
    }

    private fun withHeldLossCopy(
        db: LossCaseDatabase,
        installation: LossInstallationState,
        name: String,
        check: (LossCaseDatabase) -> Unit,
    ) {
        val copy = db.db.copyTo(name)
        try {
            check(LossCaseDatabase(copy, installation))
        } finally {
            copy.drop()
        }
    }

    /** I1, I2 on the first pass and I3 on the second: the same hold, and no credential given to anyone. */
    private fun assertHeldTwice(
        case: Case,
        db: LossCaseDatabase,
    ): String {
        val bindings = db.bindingIds()
        val recorded = db.recordedBindings()
        val holds =
            (1..PASSES).map { pass ->
                withClue("$case pass $pass") {
                    val stopped = db.db.startDirectorySteps(case.business)
                    if (case.business && !db.v3Applied) {
                        stopped.orEmpty() shouldContain "business_auth V3 backfill stopped"
                    } else {
                        stopped shouldBe null
                    }
                    (db.bindingIds() - bindings).shouldBeEmpty()
                    (db.recordedBindings() - recorded).shouldBeEmpty()
                    requireNotNull(db.db.readiness()).also { it shouldBe "HELD:" + expectedReason(case, db) }
                }
            }
        holds.toSet().size shouldBe 1
        return holds.first()
    }

    /** The reason follows from what was taken, not from what the script says. */
    private fun expectedReason(
        case: Case,
        db: LossCaseDatabase,
    ): String =
        when {
            LossRow.SOURCE in case.lost && LossRow.STAGED !in case.lost -> "legacy_source_missing"
            db.disputes() > 0 -> "inventory_conflicts_outstanding"
            else -> "legacy_inventory_missing"
        }

    /** J3 (1) and (2): the person is still absent, and the failed restore changed nothing. */
    private fun assertRefused(
        case: Case,
        db: LossCaseDatabase,
        installation: LossInstallationState,
        held: String,
    ) = withClue("$case refused restore") {
        db.rowsNaming(installation.source) shouldBe 0
        val before = db.state()
        db.db.startDirectorySteps(case.business)
        db.db.readiness() shouldBe held
        db.state() shouldContainExactly before
    }

    /** J3 (3): the audited removal, compared with a twin that took the same decision before its first pass. */
    private fun assertRemoved(
        case: Case,
        db: LossCaseDatabase,
        installation: LossInstallationState,
    ) = withClue("$case audited removal") {
        db.db.runbook.decide {
            if (LossRow.STAGED in case.lost) installation.staged.restore(this)
            release(installation.sourceKind, installation.source, DirectoryRepairRunbook.SOURCE_REMOVED)
        }
        repeat(PASSES) { db.db.startDirectorySteps(case.business) }
        val staged = installation.staged
        db.db.stagedRecord(installation.source) shouldBe
            "RECONCILED|source_removed|${staged.owner}|${staged.issuer}|${staged.subject}"
        db.rowsNaming(installation.source) shouldBe 0
        (db.db.readiness() in setOf("HELD:legacy_source_missing", "HELD:repair_unaudited")) shouldBe false
        db.state() shouldContainExactly removedTwin(case, installation)
    }

    /** J3 (4): the whole checkpoint over the installation as the removal left it. */
    private fun assertCheckpointRestored(
        case: Case,
        db: LossCaseDatabase,
        installation: LossInstallationState,
        dump: String,
    ) = withClue("$case complete checkpoint") {
        db.db.restore(dump)
        repeat(PASSES) { db.db.startDirectorySteps(case.business) }
        db.state() shouldContainExactly intactTwin(case, installation)
        val person = requireNotNull(db.db.userRow(installation.source))
        person shouldBe installation.saved.getValue(LossRow.SOURCE).data
        person shouldContain "\"auth_identity_id\": null"
        db.db.insertDirectly(DirectReference("human", null, null)) shouldBe "23514"
    }

    private fun intactTwin(
        case: Case,
        installation: LossInstallationState,
    ): List<String> =
        twins.computeIfAbsent(Triple(case.state, case.business, false)) {
            val twin = LossCaseDatabase(installation.db.copyTo("loss_twin_${installation.name}_${case.business}"), installation)
            repeat(PASSES) { twin.db.startDirectorySteps(case.business) }
            twin.state().also { twin.db.drop() }
        }

    private fun removedTwin(
        case: Case,
        installation: LossInstallationState,
    ): List<String> =
        twins.computeIfAbsent(Triple(case.state, case.business, true)) {
            val twin = LossCaseDatabase(installation.db.copyTo("loss_gone_${installation.name}_${case.business}"), installation)
            twin.delete(listOf(installation.saved.getValue(LossRow.SOURCE))) shouldBe null
            twin.db.runbook.decide { release(installation.sourceKind, installation.source, DirectoryRepairRunbook.SOURCE_REMOVED) }
            repeat(PASSES) { twin.db.startDirectorySteps(case.business) }
            twin.state().also { twin.db.drop() }
        }

    private fun write(results: List<Result>) {
        val file = File("build/reports/loss-matrix/loss-matrix.tsv").apply { parentFile.mkdirs() }
        val unreachable =
            LegacyLossMatrix.product.mapNotNull { state -> LegacyLossMatrix.unreachable(state)?.let { "# not a state: $state ($it)" } }
        unreachable.shouldNotBeEmpty()
        val header = listOf("case", "kind", "state", "condition", "lost", "next", "run", "held", "restore").joinToString("\t")
        val rows =
            results.mapIndexed { index, result ->
                val (state, lost, business) = result.case
                val next = if (business) "business-on" else "business-off"
                listOf(
                    index + 1,
                    state.kind,
                    state.stage,
                    state.condition,
                    lost.joinToString("+"),
                    next,
                    result.run,
                    result.held,
                    result.restore,
                ).joinToString("\t")
            }
        file.writeText((listOf(header) + rows + unreachable).joinToString("\n", postfix = "\n"))
    }

    private companion object {
        const val WORKERS = 6
        const val PASSES = 2
        const val CLUE_CHARS = 1_500
        const val EXACT = "exact"
        const val EXACT_V1_LINK = "exact:v1-link"
        const val REFUSED = "refused:"
        const val FORBIDDEN = "forbidden"
        const val IDENTITY_CHECK = "23514:chk_users_human_auth_identity"
        const val RESERVED_CHECK = "23514:chk_users_human_reserved_email"
    }
}
