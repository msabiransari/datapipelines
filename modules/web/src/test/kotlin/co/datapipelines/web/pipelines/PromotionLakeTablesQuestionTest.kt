package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.requestlimits.StrictRequestBodies
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #792 §C — the SENDER's question ([PromotionLakeTablesQuestion]) over a fake index and a fake client. The index fake
 * RECORDS every read (and fails the test on a read of a version the plan does not release); the client fake ANSWERS
 * whenever it is called, by the asked row's written table, and records every call. The plan is built with #523's types.
 */
class PromotionLakeTablesQuestionTest {
    private val workspace = UUID.fromString("7920b000-0000-4000-8000-000000000001")
    private val index = HashMap<ScannedVersion, List<LakeTableReference>>()
    private val forbidden = HashSet<ScannedVersion>()
    private val reads = mutableListOf<ScannedVersion>()
    private val calls = mutableListOf<List<PromotionWire.LakeTableStatesRow>>()

    /** The client's answer per written table (state, resolved namespace + table); anything else is `available`. */
    private val answers = HashMap<String, Pair<String, List<String>?>>()
    private var reverseAnswers = false
    private var failOnCall: Int? = null

    private val question =
        PromotionLakeTablesQuestion(
            { version ->
                check(version !in forbidden) { "the gather read $version, which the plan does not release" }
                reads += version
                index[version].orEmpty()
            },
            { name, rows ->
                name shouldBe "acme"
                calls += rows
                if (failOnCall == calls.size) throw UNREACHABLE
                PromotionWire.LakeTableStatesAnswer(rows.map(::answerOf).let { if (reverseAnswers) it.reversed() else it })
            },
        )

    private fun answerOf(row: PromotionWire.LakeTableStatesRow): PromotionWire.LakeTableStatesAnswerRow {
        val (state, resolved) = answers[row.written.table] ?: ("available" to listOf("lk", row.written.table))
        return PromotionWire.LakeTableStatesAnswerRow(
            row.datasource,
            row.written,
            state,
            resolved?.let { PromotionWire.LakeIdentity(it.dropLast(1), it.last()) },
        )
    }

    @Test
    fun `a target whose inventory does not say it can answer is never asked and the index is never read`() {
        val plan = plan(pipe(1, "acme/p", 1))
        seed(1, 1, ref(0, "events"))

        listOf(null, false).forEach { member -> question.refuseUnavailable(workspace, "acme", inventory(member), plan) }
        question.refuseUnavailable(workspace, "acme", inventory(null).copy(lakeTableStates = null), plan)

        reads.shouldBeEmpty()
        calls.shouldBeEmpty()
    }

    @Test
    fun `a plan with no pipeline or parameter set step reads nothing and asks nothing, a route key id included`() {
        val api = PlannedStep(FamilyKey.API_ENDPOINT, listOf(PlannedObject(ROUTE, ROUTE)), listOf(release(ROUTE, 1, ROUTE)))
        val others =
            listOf(
                PlannedStep(FamilyKey.TEMPLATE, listOf(obj(1, "acme/t.sql")), listOf(release(id(1), 1, "acme/t.sql"))),
                PlannedStep(FamilyKey.DASHBOARD, listOf(obj(2, "acme/d")), listOf(release(id(2), 1, "acme/d"))),
            )

        ask(PromotionPlan(listOf(api)))
        ask(PromotionPlan(others))
        ask(plan(pipe(3, "acme/p", 1)))

        calls.shouldBeEmpty()
        reads shouldBe listOf(version(3, 1))
    }

    @Test
    fun `an API step beside a pipeline step - only the pipeline's releases are read and only its row is asked`() {
        seed(1, 1, ref(0, "events"))
        val api = PlannedStep(FamilyKey.API_ENDPOINT, listOf(PlannedObject(ROUTE, ROUTE)), listOf(release(ROUTE, 1, ROUTE)))

        ask(PromotionPlan(listOf(api) + pipe(1, "acme/p", 1)))

        reads shouldBe listOf(version(1, 1))
        calls.single().map { it.written.table } shouldBe listOf("events")
    }

    @Test
    fun `the gather - one row per written form, in plan then release then ordinal order, and only the planned versions`() {
        seed(1, 1, ref(1, "b_two"), ref(0, "a_one"))
        seed(1, 2, ref(0, "a_one"), ref(1, "c_three"))
        seed(2, 4, ref(0, "child_only"))
        forbidden += version(1, 3)
        index[version(1, 3)] = listOf(ref(0, "never"))

        ask(plan(pipe(1, "acme/parent", 1, 2), pipe(2, "acme/child", 4)))

        calls.single().map { it.written.table } shouldBe listOf("b_two", "a_one", "c_three", "child_only")
        reads shouldBe listOf(version(1, 1), version(1, 2), version(2, 4))
    }

    @Test
    fun `a parameter set's selector is the only reader - asked, and its offender carries the selector and no node`() {
        seed(1, 2, ref(0, "zones", node = null, selector = "zone"), family = ReleaseFamily.PARAMETER_SET)
        answers["zones"] = "absent" to listOf("lk", "zones")

        val offender = offenders(refusal(plan(paramSet(1, "acme/s", 2)))).single()

        offender["family"] shouldBe "parameter_set"
        details(offender) shouldBe mapOf("datasource" to "lake_main", "table" to "lk.zones", "state" to "absent", "selector" to "zone")
    }

    /** #523's tied step: objects A then B, releases sent B1, A1, B2; B1's release still bears B's old name. */
    @Test
    fun `a tied step - each reader is its own object at its own release, never the step's first object`() {
        tiedStep()
        answers["one"] = "absent" to listOf("lk", "one")
        answers["two"] = "absent" to listOf("lk", "two")

        val offenders = offenders(refusal(PromotionPlan(listOf(TIED))))

        reads shouldBe listOf(version(2, 1), version(1, 1), version(2, 2))
        calls.single().map { it.written.table } shouldBe listOf("one", "two", "three")
        offenders.map { listOf(it["id"], it["name"], it["version"], details(it)["node_id"]) } shouldBe
            listOf(listOf(id(2), "acme/b", 1, "b1_read"), listOf(id(1), "acme/a", 1, "a1_two"))
    }

    @Test
    fun `a tied step - a table only B2 reads names B at version 2`() {
        tiedStep()
        answers["three"] = "absent" to listOf("lk", "three")

        val offender = offenders(refusal(PromotionPlan(listOf(TIED)))).single()

        listOf(offender["id"], offender["name"], offender["version"]) shouldBe listOf(id(2), "acme/b", 2)
    }

    @Test
    fun `batches of at most 500 keys, one after the other, no key twice and none left out`() {
        listOf(500 to listOf(500), 501 to listOf(500, 1), 1_001 to listOf(500, 500, 1)).forEach { (n, sizes) ->
            withClue("$n keys") {
                calls.clear()
                index.clear()
                seed(1, 1, *(0 until n).map { ref(it, "t$it") }.toTypedArray())

                ask(plan(pipe(1, "acme/p", 1)))

                calls.map { it.size } shouldBe sizes
                calls.flatten().map { it.written.table } shouldBe (0 until n).map { "t$it" }
            }
        }
    }

    @Test
    fun `the two-step 501-name plan - two calls, one offender, step 2's`() {
        seed(1, 1, *(0 until 500).map { ref(it, "t$it") }.toTypedArray())
        seed(2, 3, ref(0, "t500", node = "late"))
        answers["t500"] = "absent" to listOf("lk", "t500")

        val refusal = refusal(plan(pipe(1, "acme/a", 1), pipe(2, "acme/b", 3)))

        calls.map { it.size } shouldBe listOf(500, 1)
        refusal.details["total"] shouldBe 1
        refusal.details["listed"] shouldBe 1
        val offender = offenders(refusal).single()
        listOf(offender["id"], offender["version"], details(offender)["node_id"], details(offender)["table"]) shouldBe
            listOf(id(2), 3, "late", "lk.t500")
    }

    @Test
    fun `a finding in each of two batches - both asked, both listed, and one identity over two batches is one offender`() {
        seed(1, 1, *(0 until 501).map { ref(it, "t$it") }.toTypedArray())
        answers["t3"] = "absent" to listOf("lk", "t3")
        answers["t500"] = "absent" to listOf("lk", "t500")

        val both = refusal(plan(pipe(1, "acme/p", 1)))

        calls.size shouldBe 2
        both.details["total"] shouldBe 2
        offenders(both).map { details(it)["table"] } shouldBe listOf("lk.t3", "lk.t500")

        calls.clear()
        answers.clear()
        index.clear()
        seed(1, 1, *(0 until 500).map { ref(it, "t$it") }.toTypedArray(), ref(500, "T0", node = "upper"))
        answers["t0"] = "absent" to listOf("lk", "shared")
        answers["T0"] = "absent" to listOf("LK", "SHARED")
        val one = refusal(plan(pipe(1, "acme/p", 1)))
        calls.size shouldBe 2
        offenders(one).single().let { details(it)["node_id"] shouldBe "n0" }
    }

    @Test
    fun `a failed second request is thrown as the client raised it although the first found a missing table`() {
        seed(1, 1, *(0 until 501).map { ref(it, "t$it") }.toTypedArray())
        answers["t0"] = "absent" to listOf("lk", "t0")
        failOnCall = 2

        shouldThrow<ApiException> { ask(plan(pipe(1, "acme/p", 1))) } shouldBe UNREACHABLE
        calls.size shouldBe 2

        calls.clear()
        failOnCall = 1
        shouldThrow<ApiException> { ask(plan(pipe(1, "acme/p", 1))) } shouldBe UNREACHABLE
        calls.size shouldBe 1
    }

    @Test
    fun `available, not_checked and a later word admit the press, absent and unresolved refuse it in plan order`() {
        seed(1, 1, ref(0, "fine"), ref(1, "skip"), ref(2, "later"))
        answers["skip"] = "not_checked" to null
        answers["later"] = "later_word" to null
        ask(plan(pipe(1, "acme/p", 1)))

        seed(2, 1, ref(0, "bare", schema = null))
        seed(3, 1, ref(0, "gone"))
        answers["bare"] = "unresolved" to null
        answers["gone"] = "absent" to null
        val refusal = refusal(plan(pipe(3, "acme/c", 1), pipe(2, "acme/b", 1)))

        offenders(refusal).map { details(it)["state"] to details(it)["table"] } shouldBe
            listOf("absent" to "lk.gone", "unresolved" to "bare")
    }

    /**
     * Two written forms the target resolved to ONE identity (`events` by step 1's selector, `north.events` by step 2's
     * node): one offender, read by the earliest key. The same with the answer's rows reversed is byte for byte the same;
     * with the step order swapped the reader is the node.
     */
    @Test
    fun `one identity written two ways is one offender, read by the earliest key, whatever the answer's order`() {
        seed(1, 1, ref(0, "events", schema = null, node = null, selector = "pick"), family = ReleaseFamily.PARAMETER_SET)
        seed(2, 1, ref(0, "events", schema = "north", node = "read"))
        answers["events"] = "absent" to listOf("north", "events")
        val setFirst = { plan(paramSet(1, "acme/s", 1), pipe(2, "acme/p", 1)) }

        val first = offenders(refusal(setFirst())).single()
        reverseAnswers = true
        val reversed = offenders(refusal(setFirst())).single()
        reverseAnswers = false
        val swapped =
            offenders(refusal(plan(pipe(2, "acme/p", 1), paramSet(1, "acme/s", 1))))
                .single()

        details(first) shouldBe mapOf("datasource" to "lake_main", "table" to "north.events", "state" to "absent", "selector" to "pick")
        StrictRequestBodies.MAPPER.writeValueAsString(reversed) shouldBe StrictRequestBodies.MAPPER.writeValueAsString(first)
        details(swapped)["node_id"] shouldBe "read"
    }

    @Test
    fun `identities are compared by segments without case, never by a dotted string`() {
        seed(1, 1, ref(0, "c", schema = "a.b", node = "x"), ref(1, "b.c", schema = "a", node = "y"))
        answers["c"] = "absent" to listOf("a.b", "c")
        answers["b.c"] = "absent" to listOf("a", "b.c")
        offenders(refusal(plan(pipe(1, "acme/p", 1)))).map { details(it)["table"] } shouldBe
            listOf("a.b.c", "a.b.c")

        index.clear()
        seed(1, 1, ref(0, "Trips", schema = "North", node = "x"), ref(1, "trips", schema = "north", node = "y"))
        answers["Trips"] = "absent" to listOf("North", "Trips")
        answers["trips"] = "absent" to listOf("north", "trips")
        offenders(refusal(plan(pipe(1, "acme/p", 1)))).map { details(it)["node_id"] } shouldBe listOf("x")
    }

    /** #1163's pair from the sender's side, both key orders: X available, Y absent → ONE offender, Y's, `a.b.c`. */
    @Test
    fun `the pair that prints alike - one offender, Y's, in both key orders`() {
        val x = ref(0, "c", catalog = "a", schema = "b", node = "x")
        val y = ref(1, "c", schema = "a.b", node = "y")
        listOf(listOf(x, y), listOf(y.copy(ordinal = 0), x.copy(ordinal = 1))).forEach { rows ->
            index.clear()
            seed(1, 1, *rows.toTypedArray())
            val pairAnswers = { row: PromotionWire.LakeTableStatesRow ->
                val (state, namespace) = if (row.written.catalog == "a") "available" to listOf("a", "b") else "absent" to listOf("a.b")
                PromotionWire.LakeTableStatesAnswerRow(row.datasource, row.written, state, PromotionWire.LakeIdentity(namespace, "c"))
            }
            val pair =
                PromotionLakeTablesQuestion(
                    { index[it].orEmpty() },
                    { _, asked -> PromotionWire.LakeTableStatesAnswer(asked.map(pairAnswers)) },
                )

            val refusal =
                shouldThrow<ApiException> { pair.refuseUnavailable(workspace, "acme", inventory(true), plan(pipe(1, "acme/p", 1))) }

            offenders(refusal).map { details(it)["table"] to details(it)["node_id"] } shouldBe listOf("a.b.c" to "y")
        }
    }

    /** Two keys with different states and readers, the answer's rows reversed: the offender is paired by identity. */
    @Test
    fun `an offender is paired with its answer by identity, never by position - asserted whole`() {
        seed(1, 1, ref(0, "trips", node = "n1"))
        seed(2, 1, ref(0, "events", node = "n2"))
        answers["trips"] = "absent" to listOf("north", "trips")
        reverseAnswers = true

        val offender = offenders(refusal(plan(pipe(1, "acme/one", 1), pipe(2, "acme/two", 1)))).single()

        offender shouldBe
            linkedMapOf(
                "category" to "lake_table_unavailable",
                "code" to PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE,
                "family" to "pipeline",
                "id" to id(1),
                "name" to "acme/one",
                "version" to 1,
                "details" to linkedMapOf("datasource" to "lake_main", "table" to "north.trips", "state" to "absent", "node_id" to "n1"),
            )
    }

    @Test
    fun `an absent answer with no resolved shows the written parts joined`() {
        seed(1, 1, ref(0, "trips", catalog = "cat", schema = "north"))
        answers["trips"] = "absent" to null

        details(offenders(refusal(plan(pipe(1, "acme/p", 1)))).single())["table"] shouldBe "cat.north.trips"
    }

    @Test
    fun `the list is never cut - 51, 500 in one batch, 501 over two, and the message names five`() {
        listOf(51, 500, 501).forEach { n ->
            withClue("$n missing") {
                calls.clear()
                index.clear()
                seed(1, 1, *(0 until n).map { ref(it, "t$it", node = "n$it") }.toTypedArray())
                (0 until n).forEach { answers["t$it"] = "absent" to listOf("lk", "t$it") }

                val refusal = refusal(plan(pipe(1, "acme/p", 1)))

                refusal.details["total"] shouldBe n
                refusal.details["listed"] shouldBe n
                offenders(refusal).size shouldBe n
                offenders(refusal).last().let { details(it)["node_id"] to details(it)["table"] } shouldBe ("n${n - 1}" to "lk.t${n - 1}")
                refusal.message!!.substringBefore(" State absent").shouldEndWith("lk.t0, lk.t1, lk.t2, lk.t3, lk.t4, …).")
            }
        }
    }

    /** §C's offender, byte for byte, from a plan seeded with its values. */
    @Test
    fun `the offender of the brief, byte for byte`() {
        val reader = "0b9f6c1e-5a52-4d0e-9a57-3c1f2e8d7a10"
        index[ScannedVersion(workspace, ReleaseFamily.PIPELINE, UUID.fromString(reader), 3)] = listOf(ref(0, "trips", node = "read_trips"))
        answers["trips"] = "absent" to listOf("north", "trips")
        val name = "acme/lake/events_read"
        val step = PlannedStep(FamilyKey.PIPELINE, listOf(PlannedObject(reader, name)), listOf(release(reader, 3, name)))

        val refusal = refusal(PromotionPlan(listOf(step)))

        refusal.code shouldBe "pipeline.promotion.lake_table_unavailable"
        StrictRequestBodies.MAPPER.writeValueAsString(offenders(refusal).single()) shouldBe
            """{"category":"lake_table_unavailable","code":"pipeline.promotion.lake_table_unavailable","family":"pipeline",""" +
            """"id":"0b9f6c1e-5a52-4d0e-9a57-3c1f2e8d7a10","name":"acme/lake/events_read","version":3,""" +
            """"details":{"datasource":"lake_main","table":"north.trips","state":"absent","node_id":"read_trips"}}"""
        refusal.message shouldBe
            "The plan reads 1 lake table name(s) the target cannot serve (north.trips). State absent: the table is not registered " +
            "on the target; register it there. State unresolved: the name is written without a namespace and the target's " +
            "registry for that datasource does not hold exactly one; register the table there if that registry is empty, " +
            "otherwise release a version that writes the namespace. Nothing was sent."
    }

    private fun tiedStep() {
        seed(2, 1, ref(0, "one", node = "b1_read"))
        seed(1, 1, ref(0, "one", node = "a1_one"), ref(1, "two", node = "a1_two"))
        seed(2, 2, ref(0, "three", node = "b2_read"))
    }

    private fun ask(plan: PromotionPlan) = question.refuseUnavailable(workspace, "acme", inventory(true), plan)

    private fun refusal(plan: PromotionPlan): ApiException = shouldThrow<ApiException> { ask(plan) }

    private fun seed(
        objectNumber: Int,
        version: Int,
        vararg rows: LakeTableReference,
        family: ReleaseFamily = ReleaseFamily.PIPELINE,
    ) {
        index[ScannedVersion(workspace, family, UUID.fromString(id(objectNumber)), version)] = rows.toList()
    }

    private fun version(
        objectNumber: Int,
        version: Int,
    ) = ScannedVersion(workspace, ReleaseFamily.PIPELINE, UUID.fromString(id(objectNumber)), version)

    @Suppress("UNCHECKED_CAST")
    private fun offenders(e: ApiException) = e.details["offenders"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun details(offender: Map<String, Any?>) = offender["details"] as Map<String, Any?>

    private companion object {
        const val ROUTE = "POST /acme/orders"
        val UNREACHABLE =
            ApiException(PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE, "unreachable", mapOf("reason" to "ConnectException"))

        /** #523's tied step: objects A (`acme/a`) then B (`acme/b`), releases B1 (bearing `acme/b_old`), A1, B2. */
        val TIED =
            PlannedStep(
                FamilyKey.PIPELINE,
                listOf(obj(1, "acme/a"), obj(2, "acme/b")),
                listOf(release(id(2), 1, "acme/b_old"), release(id(1), 1, "acme/a"), release(id(2), 2, "acme/b")),
            )

        fun id(n: Int) = "7920c000-0000-4000-8000-%012d".format(n)

        fun obj(
            n: Int,
            name: String,
        ) = PlannedObject(id(n), name)

        fun release(
            id: String,
            version: Int,
            name: String,
        ) = PlannedRelease(id, version, "h-$version", name, emptyList())

        /** One step of ONE object and its releases at [versions]. */
        fun step(
            family: FamilyKey,
            owned: Pair<PlannedObject, List<Int>>,
        ) = PlannedStep(family, listOf(owned.first), owned.second.map { release(owned.first.id, it, owned.first.name) })

        fun plan(vararg steps: PlannedStep) = PromotionPlan(steps.toList())

        fun pipe(
            n: Int,
            name: String,
            vararg versions: Int,
        ) = step(FamilyKey.PIPELINE, obj(n, name) to versions.toList())

        fun paramSet(
            n: Int,
            name: String,
            vararg versions: Int,
        ) = step(FamilyKey.PARAMETER_SET, obj(n, name) to versions.toList())

        fun inventory(member: Boolean?) =
            PromotionWire.Inventory(deployment = "uat", authoringEnabled = false, workspace = "acme", lakeTableStates = member)

        fun ref(
            ordinal: Int,
            table: String,
            schema: String? = "lk",
            catalog: String? = null,
            node: String? = "n$ordinal",
            selector: String? = null,
        ) = LakeTableReference(
            ordinal = ordinal,
            nodeId = node,
            selector = selector,
            templateId = "t/read.sql",
            templateVersion = 1,
            datasourceName = "lake_main",
            writtenCatalog = catalog,
            writtenSchema = schema,
            writtenTable = table,
            resolved = null,
            timeTravel = false,
            statementIndex = 0,
        )
    }
}
