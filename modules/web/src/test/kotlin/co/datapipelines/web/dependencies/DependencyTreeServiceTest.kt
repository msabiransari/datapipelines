package co.datapipelines.web.dependencies

import co.datapipelines.application.lens.LensedView
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GraphLimits
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.Node
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations

/**
 * The tree service over a TEST-BUILT registry (A28): the synthetic `test_widget` family and a test transport row reach a
 * projected tree with no change to the walker, the service or the production table — and the handler's order and
 * refusals (#875 G4 §B) hold for it like for a production family.
 */
class DependencyTreeServiceTest {
    private val widgets = StubFamily(TEST_WIDGET)

    private fun service(
        lens: RootLens = RootLens.None,
        view: () -> LensedView = { LensedView.EVERYTHING },
        transactions: TransactionOperations = TransactionOperations.withoutTransaction(),
    ) = treeService(listOf(widgets), listOf(stubRow(TEST_WIDGET, lens = lens)), view = view, transactions = transactions)

    private fun DependencyTreeService.read(
        query: String,
        principal: AuthenticatedPrincipal = member(),
    ) = tree(principal, TEST_WIDGET, query)

    private fun refusal(block: () -> Unit): DatapipelinesException = shouldThrow<DatapipelinesException>(block)

    @Test
    fun `a synthetic family's tree is projected with no walker, service or table change - A28`() {
        val leaf = widgets.put(exact(TEST_WIDGET, "acme/leaf", 2))
        widgets.put(exact(TEST_WIDGET, "acme/root", 1), targets = arrayOf(leaf, exact(TEST_WIDGET, "acme/gone", 4)))

        val tree = service().read("name=acme/root&version=1")

        tree.nodes.map { it.family }.distinct() shouldBe listOf("test_widget")
        tree.nodes.map { it.name to it.resolution } shouldBe
            listOf("acme/root" to "resolved", "acme/leaf" to "resolved", "acme/gone" to "missing")
        tree.nodes.map { it.entityId != null } shouldBe listOf(true, true, false)
        tree.nodes.last().version shouldBe WireNumbered("artifact", 4)
        tree.edges.map { it.sourcePath } shouldBe listOf("/refs/0", "/refs/1")
        tree.complete shouldBe true
        tree.acyclic shouldBe true
        tree.observedAt shouldBe "2026-11-11T00:00:00Z"
    }

    @Test
    fun `a key principal is refused session_required before the request is read`() {
        refusal { service().read("garbage", member(authMethod = AuthMethod.API_KEY)) }.code shouldBe
            PipelineErrorCodes.Auth.SESSION_REQUIRED
        widgets.calls.shouldBeEmpty()
    }

    @Test
    fun `a refused request is request_invalid naming the field and reason - nothing walked`() {
        val refused = refusal { service().read("name=acme/root&version=0") }

        refused.code shouldBe PipelineErrorCodes.Dependencies.REQUEST_INVALID
        refused.details shouldBe mapOf("field" to "version", "reason" to "version_invalid")
        widgets.calls.shouldBeEmpty()
    }

    @Test
    fun `an absent root is the row's not-found code with the one static message`() {
        val absent = refusal { service().read("name=acme/absent&version=1") }

        absent.code shouldBe "test_widget.not_found"
        absent.message shouldBe DependencyTreeService.NOT_FOUND_MESSAGE
        absent.details shouldBe emptyMap()
    }

    @Test
    fun `a lens-free row never obtains a view - an unreachable target cannot fail it`() {
        widgets.put(exact(TEST_WIDGET, "acme/root", 1))
        var views = 0
        val unavailable = {
            views++
            LensedView(ReadLens.NOTHING, ReadLens.NOTHING, LensedView.Unavailable("t", "down"))
        }

        service(view = unavailable).read("name=acme/root&version=1", member(WorkspaceRole.PROMOTER)).nodes.size shouldBe 1
        views shouldBe 0
    }

    @Test
    fun `a lensed row for a promoter with an unreachable target is view unavailable before any read`() {
        val unavailable = { LensedView(ReadLens.NOTHING, ReadLens.NOTHING, LensedView.Unavailable("t", "down")) }

        refusal { service(Lens(), unavailable).read("name=acme/root&version=1", member(WorkspaceRole.PROMOTER)) }.code shouldBe
            PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE
        widgets.calls.shouldBeEmpty()
    }

    @Test
    fun `a root either lens half hides answers exactly as an absent root does`() {
        widgets.put(exact(TEST_WIDGET, "acme/root", 1))
        val absent = refusal { service().read("name=acme/absent&version=1") }
        val promoter = member(WorkspaceRole.PROMOTER)
        val readsBefore = widgets.calls.size

        val hiddenBefore = refusal { service(Lens(request = false)).read("name=acme/root&version=1", promoter) }
        val hiddenAfter = refusal { service(Lens(resolved = false)).read("name=acme/root&version=1", promoter) }

        listOf(hiddenBefore, hiddenAfter).forEach {
            (it.code to it.message) shouldBe (absent.code to absent.message)
            it.details shouldBe absent.details
        }
        // the request half refused before the walk; the resolved half after it
        widgets.calls.size - readsBefore shouldBe 1
    }

    @Test
    fun `a lensed row is not consulted for a principal the lens does not narrow`() {
        widgets.put(exact(TEST_WIDGET, "acme/root", 1))

        service(Lens(request = false, resolved = false)).read("name=acme/root&version=1").nodes.size shouldBe 1
    }

    @Test
    fun `a failed metadata read and a failed transaction are metadata_unavailable, with the cause kept`() {
        widgets.beforeBatch = { _, _ -> throw DataAccessResourceFailureException("connection refused") }
        val failedRead = refusal { service().read("name=acme/root&version=1") }
        val failingTransactions =
            object : TransactionOperations {
                override fun <T : Any?> execute(action: TransactionCallback<T>): T = throw CannotCreateTransactionException("pool closed")
            }
        val failedTransaction = refusal { service(transactions = failingTransactions).read("name=acme/root&version=1") }

        listOf(failedRead, failedTransaction).forEach { it.code shouldBe PipelineErrorCodes.Dependencies.METADATA_UNAVAILABLE }
        failedRead.cause.shouldBeInstanceOf<DataAccessResourceFailureException>()
        failedTransaction.cause.shouldBeInstanceOf<CannotCreateTransactionException>()
    }

    @Test
    fun `a defect is not dressed as an outage - it propagates as itself`() {
        widgets.beforeBatch = { _, _ -> error("provider bug") }

        shouldThrow<IllegalStateException> { service().read("name=acme/root&version=1") }.message shouldBe "provider bug"
    }

    @Test
    fun `a projected tree over max-wire-bytes is response_too_large, never a truncated tree`() {
        widgets.put(exact(TEST_WIDGET, "acme/root", 1))
        val tight = TREE_LIMITS.copy(wireBytes = 64)
        val small = treeService(listOf(widgets), listOf(stubRow(TEST_WIDGET)), limits = tight)

        val tooLarge = refusal { small.read("name=acme/root&version=1") }

        tooLarge.code shouldBe PipelineErrorCodes.Dependencies.RESPONSE_TOO_LARGE
        tooLarge.cause.shouldBeInstanceOf<IllegalStateException>()
    }

    @Test
    fun `a reducible over-budget tree is a 200 with the wire_bytes LIMIT, the root kept - record 11_1`() {
        val tree = wideTree(TREE_LIMITS.copy(wireBytes = REDUCIBLE_BUDGET))

        tree.roots shouldBe listOf("n0")
        tree.nodes.first().name shouldBe "acme/root"
        tree.complete shouldBe false
        tree.acyclic shouldBe null
        tree.diagnostics.last() shouldBe
            WireDiagnostic("LIMIT", null, null, "The wire_bytes limit (4096) was reached; the graph is incomplete.")
        (bytesOf(tree) <= REDUCIBLE_BUDGET) shouldBe true
    }

    @Test
    fun `the reduction keeps the largest node prefix that fits - one node more is over the budget`() {
        wideWorld()
        val full = readWith(TREE_LIMITS)
        val tree = readWith(TREE_LIMITS.copy(wireBytes = REDUCIBLE_BUDGET))
        val kept = tree.nodes.size

        (kept in 2 until full.nodes.size) shouldBe true
        tree.nodes shouldBe full.nodes.take(kept)
        (bytesOf(tree) <= REDUCIBLE_BUDGET) shouldBe true
        (bytesOf(cut(full, kept + 1, tree.diagnostics.last())) > REDUCIBLE_BUDGET) shouldBe true
    }

    @Test
    fun `a reduced tree names only kept nodes and edges - roots, edge ends, diagnostics`() {
        wideWorld(missingEvery = 3)
        val full = readWith(TREE_LIMITS)
        val budget = bytesOf(full) / 2
        val tree = readWith(TREE_LIMITS.copy(wireBytes = budget))
        val nodeIds = tree.nodes.map { it.nodeId }.toSet()
        val edgeIds = tree.edges.map { it.edgeId }.toSet()

        tree.roots.all { it in nodeIds } shouldBe true
        tree.edges.all { it.from in nodeIds && it.to in nodeIds } shouldBe true
        tree.diagnostics.all { (it.nodeId == null || it.nodeId in nodeIds) && (it.edgeId == null || it.edgeId in edgeIds) } shouldBe true
        // in their order, never renumbered: exactly the full tree's kept rows, then the one LIMIT
        tree.edges shouldBe full.edges.filter { it.from in nodeIds && it.to in nodeIds }
        tree.diagnostics.dropLast(1) shouldBe full.diagnostics.filter { it.nodeId == null || it.nodeId in nodeIds }
        // non-vacuous: the cut kept some MISSING diagnostics and dropped others
        withClue("kept ${tree.diagnostics.size - 1} of ${full.diagnostics.size}") {
            ((tree.diagnostics.size - 1) in 1 until full.diagnostics.size) shouldBe true
        }
        (bytesOf(tree) <= budget) shouldBe true
    }

    @Test
    fun `the same over-budget input twice is reduced to byte-identical output`() {
        wideWorld(missingEvery = 3)
        val limits = TREE_LIMITS.copy(wireBytes = REDUCIBLE_BUDGET)

        MAPPER.writeValueAsBytes(readWith(limits)).toList() shouldBe MAPPER.writeValueAsBytes(readWith(limits)).toList()
    }

    @Test
    fun `a payload exactly at the budget is unchanged with no LIMIT - one byte less and it is reduced`() {
        wideWorld()
        val full = readWith(TREE_LIMITS)
        val exactly = bytesOf(full)

        readWith(TREE_LIMITS.copy(wireBytes = exactly)) shouldBe full
        full.diagnostics.none { it.code == "LIMIT" } shouldBe true
        readWith(TREE_LIMITS.copy(wireBytes = exactly - 1)).complete shouldBe false
    }

    @Test
    fun `the roots alone with the LIMIT at the budget are a 200 - one byte under is response_too_large`() {
        wideWorld()
        val rootOnly = readWith(TREE_LIMITS.copy(wireBytes = REDUCIBLE_BUDGET)).let { cut(it, 1, it.diagnostics.last()) }
        // the LIMIT names the budget itself: the floor is the root-only size with a maximum of the same digit count
        val floor = bytesOf(rootOnly.copy(diagnostics = listOf(limitAt(bytesOf(rootOnly)))))
        bytesOf(rootOnly.copy(diagnostics = listOf(limitAt(floor - 1)))) shouldBe floor

        readWith(TREE_LIMITS.copy(wireBytes = floor)).nodes.map { it.nodeId } shouldBe listOf("n0")
        val refused = refusal { readWith(TREE_LIMITS.copy(wireBytes = floor - 1)) }
        refused.code shouldBe PipelineErrorCodes.Dependencies.RESPONSE_TOO_LARGE
        refused.cause.shouldBeInstanceOf<IllegalStateException>()
    }

    @Test
    fun `under a budget that would reduce the tree, a hidden root still answers exactly as an absent one`() {
        wideWorld()
        val tight = TREE_LIMITS.copy(wireBytes = REDUCIBLE_BUDGET)
        val lensed = { lens: RootLens -> treeService(listOf(widgets), listOf(stubRow(TEST_WIDGET, lens = lens)), limits = tight) }
        val promoter = member(WorkspaceRole.PROMOTER)

        val absent = refusal { lensed(Lens()).read("name=acme/absent&version=1", promoter) }
        val hidden = refusal { lensed(Lens(resolved = false)).read("name=acme/root&version=1", promoter) }

        (hidden.code to hidden.message) shouldBe (absent.code to absent.message)
        hidden.details shouldBe absent.details
        lensed(Lens()).read("name=acme/root&version=1", promoter).complete shouldBe false
    }

    // ---- #888 §C: the target marks — asked once, after the walk's transaction, only for an admitted tree ----

    @Test
    fun `888 case 1a - an admitted tree of released pipelines carries exactly the marks the source answers, by node name`() {
        val source = RecordingMarks(pipelineMarks())
        releasedPipelines()

        val tree = marked(source).readTree(PIPELINE_ROOT_QUERY)

        tree.nodes.associate { it.name to it.target } shouldBe
            mapOf(
                "acme/root" to WireTarget("same", 1),
                "acme/leaf" to WireTarget("behind", 1),
                "acme/other" to WireTarget("absent", null),
            )
    }

    @Test
    fun `888 case 1b - the source is asked exactly once for an admitted tree`() {
        val source = RecordingMarks(pipelineMarks())
        releasedPipelines()

        marked(source).readTree(PIPELINE_ROOT_QUERY)

        source.calls.size shouldBe 1
    }

    @Test
    fun `888 case 1c - the source is asked after the metadata transaction has closed`() {
        val transactions = RecordingTransactions()
        val source = RecordingMarks(pipelineMarks()) { transactions.open }
        releasedPipelines()

        marked(source, transactions = transactions).readTree(PIPELINE_ROOT_QUERY)

        withClue("the walk ran inside the recorded transaction") { transactions.executions shouldBe 1 }
        source.calls shouldBe listOf(false)
    }

    @Test
    fun `888 case 2a - a refused request asks the source zero times`() {
        val source = RecordingMarks(pipelineMarks())

        refusal { marked(source).readTree("name=acme/root&version=0") }.code shouldBe PipelineErrorCodes.Dependencies.REQUEST_INVALID

        source.calls.size shouldBe 0
    }

    @Test
    fun `888 case 2b - an absent root asks the source zero times`() {
        val source = RecordingMarks(pipelineMarks())

        val absent = refusal { marked(source).readTree("name=acme/absent&version=1") }
        absent.code shouldBe "pipeline.not_found"
        absent.message shouldBe DependencyTreeService.NOT_FOUND_MESSAGE

        source.calls.size shouldBe 0
    }

    @Test
    fun `888 case 2c - a root the lens hides asks the source zero times`() {
        val source = RecordingMarks(pipelineMarks())
        releasedPipelines()

        val hidden = refusal { marked(source, Lens(resolved = false)).readTree(PIPELINE_ROOT_QUERY, member(WorkspaceRole.PROMOTER)) }
        hidden.code shouldBe "pipeline.not_found"

        source.calls.size shouldBe 0
    }

    @Test
    fun `888 case 2d - an unavailable view asks the source zero times`() {
        val source = RecordingMarks(pipelineMarks())
        val unavailable = { LensedView(ReadLens.NOTHING, ReadLens.NOTHING, LensedView.Unavailable("t", "down")) }

        refusal { marked(source, Lens(), view = unavailable).readTree(PIPELINE_ROOT_QUERY, member(WorkspaceRole.PROMOTER)) }.code shouldBe
            PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE

        source.calls.size shouldBe 0
    }

    @Test
    fun `888 case 2e - a failed metadata read asks the source zero times`() {
        val source = RecordingMarks(pipelineMarks())
        pipelines.beforeBatch = { _, _ -> throw DataAccessResourceFailureException("connection refused") }

        refusal { marked(source).readTree(PIPELINE_ROOT_QUERY) }.code shouldBe PipelineErrorCodes.Dependencies.METADATA_UNAVAILABLE

        source.calls.size shouldBe 0
    }

    @Test
    fun `888 case 3 - A21, a root the lens hides answers the not-found of an absent root, with a source that would mark it`() {
        val source = RecordingMarks(pipelineMarks())
        releasedPipelines()
        val promoter = member(WorkspaceRole.PROMOTER)

        val absent = refusal { marked(source, Lens()).readTree("name=acme/absent&version=1", promoter) }
        val hidden = refusal { marked(source, Lens(resolved = false)).readTree(PIPELINE_ROOT_QUERY, promoter) }

        (hidden.code to hidden.message) shouldBe (absent.code to absent.message)
        hidden.details shouldBe absent.details
        source.calls.size shouldBe 0
    }

    @Test
    fun `888 case 4 - marks change nothing else of the answer - equal byte for byte once every target is removed`() {
        releasedPipelines()

        val markedTree = marked(RecordingMarks(pipelineMarks())).readTree(PIPELINE_ROOT_QUERY)
        val plain = marked(RecordingMarks(TargetMarks.NONE)).readTree(PIPELINE_ROOT_QUERY)

        withClue("non-vacuity: the marked answer carries marks") { markedTree.nodes.count { it.target != null } shouldBeGreaterThan 0 }
        plain.nodes.count { it.target != null } shouldBe 0
        MAPPER.writeValueAsBytes(withoutTargets(markedTree)).toList() shouldBe MAPPER.writeValueAsBytes(plain).toList()
    }

    @Test
    fun `888 case 5a - non-vacuity, the wide marked world is marked on every node and larger than its unmarked answer`() {
        val marks = wideMarkedWorld(pipelines, LEAVES)

        val markedTree = wide(marks, TREE_LIMITS)
        val plain = wide(TargetMarks.NONE, TREE_LIMITS)

        markedTree.nodes.size shouldBe LEAVES + 1
        markedTree.nodes.all { it.target != null } shouldBe true
        bytesOf(markedTree) shouldBeGreaterThan bytesOf(plain)
    }

    @Test
    fun `888 case 5b - at exactly the unmarked size, the unmarked read is whole and the marked read is held to the budget`() {
        val marks = wideMarkedWorld(pipelines, LEAVES)
        val budget = bytesOf(wide(TargetMarks.NONE, TREE_LIMITS))

        val plain = wide(TargetMarks.NONE, TREE_LIMITS.copy(wireBytes = budget))
        plain.complete shouldBe true
        plain.diagnostics.none { it.code == "LIMIT" } shouldBe true
        bytesOf(wide(marks, TREE_LIMITS.copy(wireBytes = budget))) shouldBeLessThanOrEqual budget
    }

    @Test
    fun `888 case 5c - at the unmarked size the marked read is REDUCED - incomplete, the wire_bytes LIMIT, fewer nodes`() {
        val marks = wideMarkedWorld(pipelines, LEAVES)
        val budget = bytesOf(wide(TargetMarks.NONE, TREE_LIMITS))

        val reduced = wide(marks, TREE_LIMITS.copy(wireBytes = budget))

        reduced.complete shouldBe false
        reduced.diagnostics.last() shouldBe limitAt(budget)
        reduced.nodes.size shouldBeLessThan LEAVES + 1
    }

    @Test
    fun `888 case 5d - at the unmarked root-only floor the unmarked read is a 200 and the marked read is response_too_large`() {
        val marks = wideMarkedWorld(pipelines, LEAVES)
        val rootOnly = wide(TargetMarks.NONE, TREE_LIMITS.copy(wireBytes = REDUCIBLE_BUDGET)).let { cut(it, 1, it.diagnostics.last()) }
        val floor = bytesOf(rootOnly.copy(diagnostics = listOf(limitAt(bytesOf(rootOnly)))))
        bytesOf(rootOnly.copy(diagnostics = listOf(limitAt(floor)))) shouldBe floor

        wide(TargetMarks.NONE, TREE_LIMITS.copy(wireBytes = floor)).nodes.map { it.nodeId } shouldBe listOf("n0")
        val refused = refusal { wide(marks, TREE_LIMITS.copy(wireBytes = floor)) }
        refused.code shouldBe PipelineErrorCodes.Dependencies.RESPONSE_TOO_LARGE
    }

    @Test
    fun `888 case 5e - far above both budgets the marked read is whole and every node is marked`() {
        val marks = wideMarkedWorld(pipelines, LEAVES)

        val whole = wide(marks, TREE_LIMITS)

        whole.complete shouldBe true
        whole.nodes.size shouldBe LEAVES + 1
        whole.nodes.all { it.target == WireTarget("same", 1) } shouldBe true
    }

    @Test
    fun `888 case 6 - a source that throws a defect propagates it as itself`() {
        releasedPipelines()
        val failing = TargetMarkSource { error("mark source bug") }

        shouldThrow<IllegalStateException> { marked(failing).readTree(PIPELINE_ROOT_QUERY) }.message shouldBe "mark source bug"
    }

    private val pipelines = StubFamily(FamilyKey.PIPELINE)

    private fun marked(
        source: TargetMarkSource,
        lens: RootLens = RootLens.None,
        view: () -> LensedView = { LensedView.EVERYTHING },
        transactions: TransactionOperations = TransactionOperations.withoutTransaction(),
        limits: GraphLimits = TREE_LIMITS,
    ) = treeService(
        listOf(pipelines),
        listOf(stubRow(FamilyKey.PIPELINE, lens = lens)),
        limits = limits,
        view = view,
        transactions = transactions,
        targetMarks = source,
    )

    private fun DependencyTreeService.readTree(
        query: String,
        principal: AuthenticatedPrincipal = member(),
    ) = tree(principal, FamilyKey.PIPELINE, query)

    private fun wide(
        marks: TargetMarks,
        limits: GraphLimits,
    ) = marked(RecordingMarks(marks), limits = limits).readTree(PIPELINE_ROOT_QUERY)

    /** `acme/root` v1 pinning `acme/leaf` v2 and `acme/other` v1, all released. */
    private fun releasedPipelines() {
        val leaf = pipelines.put(exact(FamilyKey.PIPELINE, "acme/leaf", 2))
        val other = pipelines.put(exact(FamilyKey.PIPELINE, "acme/other", 1))
        pipelines.put(exact(FamilyKey.PIPELINE, "acme/root", 1), Lifecycle.RELEASED, leaf, other)
    }

    /** The target has `acme/root` at 1 with its hash, `acme/leaf` at 1, and no `acme/other`. */
    private fun pipelineMarks(): TargetMarks =
        TargetMarks.of(
            mapOf(
                FamilyKey.PIPELINE to
                    TargetMarks.FamilyFacts.Rows(
                        mapOf(
                            TargetMarks.TargetKey.Id(entityIdOf("acme/root")) to TargetMarks.Release(1, "hash-acme/root-1"),
                            TargetMarks.TargetKey.Id(entityIdOf("acme/leaf")) to TargetMarks.Release(1, "hash-acme/leaf-1"),
                        ),
                    ),
            ),
        )

    private fun withoutTargets(data: DependencyTreeData) = data.copy(nodes = data.nodes.map { it.copy(target = null) })

    /** A recording fake source: every call recorded, with whether the transaction was open at that moment. */
    private class RecordingMarks(
        private val marks: TargetMarks,
        private val transactionOpen: () -> Boolean = { false },
    ) : TargetMarkSource {
        val calls = ArrayList<Boolean>()

        override fun marksFor(principal: AuthenticatedPrincipal): TargetMarks = marks.also { calls.add(transactionOpen()) }
    }

    /** Transaction operations that record when their callback runs. */
    private class RecordingTransactions : TransactionOperations {
        var open = false
        var executions = 0

        override fun <T : Any?> execute(action: TransactionCallback<T>): T? {
            executions++
            open = true
            try {
                return action.doInTransaction(SimpleTransactionStatus())
            } finally {
                open = false
            }
        }
    }

    /** `acme/root` over [LEAVES] leaves — over [REDUCIBLE_BUDGET] unreduced, under it as its root alone; every [missingEvery]th absent. */
    private fun wideWorld(missingEvery: Int = 0) {
        val leaves = (1..LEAVES).map { exact(TEST_WIDGET, "acme/leaf_$it", 1) }
        leaves.forEachIndexed { index, leaf -> if (missingEvery == 0 || index % missingEvery != 0) widgets.put(leaf) }
        widgets.put(exact(TEST_WIDGET, "acme/root", 1), targets = leaves.toTypedArray())
    }

    private fun wideTree(limits: GraphLimits): DependencyTreeData {
        wideWorld()
        return readWith(limits)
    }

    private fun readWith(limits: GraphLimits) =
        treeService(listOf(widgets), listOf(stubRow(TEST_WIDGET)), limits = limits).read("name=acme/root&version=1")

    /** The oracle, built from the FULL tree by the brief's rule: the first [count] nodes, their edges and diagnostics. */
    private fun cut(
        full: DependencyTreeData,
        count: Int,
        limit: WireDiagnostic,
    ): DependencyTreeData {
        val nodes = full.nodes.take(count)
        val ids = nodes.map { it.nodeId }.toSet()
        val edges = full.edges.filter { it.from in ids && it.to in ids }
        val diagnostics = full.diagnostics.filter { it.nodeId == null || it.nodeId in ids } + limit
        return full.copy(nodes = nodes, edges = edges, diagnostics = diagnostics, complete = false, acyclic = null)
    }

    private fun limitAt(maximum: Int) =
        WireDiagnostic("LIMIT", null, null, "The wire_bytes limit ($maximum) was reached; the graph is incomplete.")

    private fun bytesOf(data: DependencyTreeData) = MAPPER.writeValueAsBytes(data).size

    /** A test root lens answering [request] before the walk and [resolved] after it. */
    private class Lens(
        private val request: Boolean = true,
        private val resolved: Boolean = true,
    ) : RootLens.Lensed {
        override fun admitsRequest(
            principal: AuthenticatedPrincipal,
            view: LensedView,
            request: DependenciesRequest,
        ) = this.request

        override fun admitsResolved(
            principal: AuthenticatedPrincipal,
            view: LensedView,
            request: DependenciesRequest,
            root: Node,
        ) = resolved
    }

    private companion object {
        const val LEAVES = 20
        const val REDUCIBLE_BUDGET = 4_096
        const val PIPELINE_ROOT_QUERY = "name=acme/root&version=1"
        val MAPPER = jacksonObjectMapper()

        init {
            require(TEST_WIDGET !in FamilyKey.PRODUCTION) { "test_widget must stay outside production" }
        }
    }
}
