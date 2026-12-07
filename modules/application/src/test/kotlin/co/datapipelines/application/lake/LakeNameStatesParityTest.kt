package co.datapipelines.application.lake

import co.datapipelines.datasources.LakeRegisteredTable
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.datasources.SqlTableReferenceExtractor
import co.datapipelines.datasources.WrittenTableReference
import co.datapipelines.pipeline.DatasourceFacts
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #792 §B — the lake question ([LakeNameStates]) and the per-step check ([LakePromotionCheck.refuseUnavailable]) decide
 * every POSITION alike: the same registry, the same default catalog, the same engine facts and the same written position
 * on both sides. For each case the index row the scan would write is built by the REAL resolver against the case's
 * registry (a resolved row, an unresolved row, or for `NotATable` no row), handed through a fake index to the real check
 * with a [RegisteredLakeTableAvailability] over the same registry fake; the written form goes to the real [LakeNameStates]
 * over the same fakes. Not covered, by design: a body that renders differently on the target, and the two resolver
 * inputs the wire does not carry (a CTE position, time travel).
 *
 * The thirteenth case is #1163's pair, in both index orders: X writes `a`.`b`.`c` (namespace `a`, `b`, registered), Y
 * writes the ONE quoted schema `a.b` and table `c` (namespace `a.b`, not registered). Both print `a.b.c`; both sides ask Y.
 */
class LakeNameStatesParityTest {
    private val workspace = UUID.randomUUID()
    private val version = ScannedVersion(workspace, ReleaseFamily.PIPELINE, UUID.randomUUID(), 1)
    private val registries =
        mapOf(
            "lake_main" to listOf(LakeTableIdentity(listOf("north"), "events"), LakeTableIdentity(listOf("south"), "orders")),
            "lake_file" to listOf(LakeTableIdentity(listOf("north"), "events")),
            "lake_empty" to emptyList(),
            "lake_pair" to listOf(LakeTableIdentity(listOf("a", "b"), "c")),
        )
    private val defaults = mapOf("lake_main" to "lakecat", "lake_pair" to "lakecat")
    private val catalog =
        LakeTableCatalog { name ->
            registries[name].orEmpty().map { LakeRegisteredTable(it.namespace, it.table, "parquet", "s3://b/${it.table}", null, null) }
        }
    private val extractor = mockk<SqlTableReferenceExtractor>()

    init {
        every { extractor.engineFacts() } returns ENGINE
    }

    private val states =
        LakeNameStates(
            DatasourceRegistry { name, _ -> if (name in registries) DatasourceFacts(Dialect.LAKE) else null },
            catalog,
            LakeDefaultCatalogs { name, _ -> defaults[name] },
            extractor,
        )

    /** One literal position: its datasource, its written parts, the index row the scan writes, and the target's state. */
    private data class Case(
        val number: Int,
        val datasource: String,
        val catalog: String?,
        val schema: String?,
        val table: String,
        /** `resolved <dotted>`, `unresolved`, or `none` (NotATable: no row). */
        val indexRow: String,
        val state: String,
    )

    @Test
    fun `twelve positions - the question's state and the per-step check agree, six refused and six admitted`() {
        val outcomes =
            CASES.map { case ->
                withClue("case ${case.number}") {
                    val row = indexRow(case.datasource, case.catalog, case.schema, case.table)
                    describe(row) shouldBe case.indexRow
                    val asked = LakeNameStates.Asked(case.datasource, case.catalog, case.schema, case.table)
                    val state = states.states(workspace, listOf(asked)).single().state
                    state shouldBe case.state
                    val refusal = check(listOfNotNull(row))
                    val refused = state == "absent" || state == "unresolved"
                    (refusal != null) shouldBe refused
                    refusal?.let { rows(it).single()["state"] shouldBe state }
                    refused
                }
            }

        outcomes.count { it } shouldBe 6
        outcomes.count { !it } shouldBe 6
    }

    /**
     * #1163's pair, both index orders: the question answers X `available` and Y `absent`, each with its identity, and the
     * real per-step check refuses with ONE row, `a.b.c`, `absent` — Y is a different identity and is asked.
     */
    @Test
    fun `the pair that prints alike - both sides ask Y, in both orders`() {
        val x = LakeNameStates.Asked("lake_pair", "a", "b", "c")
        val y = LakeNameStates.Asked("lake_pair", null, "a.b", "c")
        listOf(listOf(x, y), listOf(y, x)).forEach { order ->
            withClue("order ${order.map { it.schema }}") {
                val answers = states.states(workspace, order).associateBy { it.asked }
                answers.getValue(x).state shouldBe "available"
                answers.getValue(x).identity shouldBe LakeTableIdentity(listOf("a", "b"), "c")
                answers.getValue(y).state shouldBe "absent"
                answers.getValue(y).identity shouldBe LakeTableIdentity(listOf("a.b"), "c")

                val rows = order.mapIndexed { i, name -> checkNotNull(indexRow(name.datasource, name.catalog, name.schema, name.table, i)) }
                val refusal = checkNotNull(check(rows)) { "the per-step check admitted the pair" }
                println("event=792.parity_pair order=${order.map { it.schema }} unavailable=${rows(refusal)}")
                rows(refusal).map { it["table"] to it["state"] } shouldBe listOf("a.b.c" to "absent")
            }
        }
    }

    /** The row the scan would index for this written position, by the real resolver; null for `NotATable`. */
    private fun indexRow(
        datasource: String,
        writtenCatalog: String?,
        writtenSchema: String?,
        writtenTable: String,
        ordinal: Int = 0,
    ): LakeTableReference? {
        val written =
            WrittenTableReference(writtenCatalog, writtenSchema, writtenTable, statementIndex = 0, timeTravel = false, cte = false)
        val defaultCatalog = if (writtenCatalog != null) defaults[datasource] else null
        val resolved =
            when (val r = LakeTableReferenceResolver.resolve(written, registries.getValue(datasource), ENGINE, defaultCatalog)) {
                LakeTableReferenceResolver.Resolution.NotATable -> return null
                LakeTableReferenceResolver.Resolution.Unresolved -> null
                is LakeTableReferenceResolver.Resolution.Resolved -> r.identity
            }
        return LakeTableReference(
            ordinal = ordinal,
            nodeId = "read",
            selector = null,
            templateId = "t/read.sql",
            templateVersion = 1,
            datasourceName = datasource,
            writtenCatalog = writtenCatalog,
            writtenSchema = writtenSchema,
            writtenTable = writtenTable,
            resolved = resolved,
            timeTravel = false,
            statementIndex = 0,
        )
    }

    private fun describe(row: LakeTableReference?): String =
        when {
            row == null -> "none"
            row.resolved == null -> "unresolved"
            else -> "resolved " + checkNotNull(row.resolved).let { (it.namespace + it.table).joinToString(".") }
        }

    /** The real per-step check over [rows] as one landed version's index; its refusal, or null when it admits. */
    private fun check(rows: List<LakeTableReference>): DatapipelinesException? {
        val index = mockk<LakeReferenceIndexRepository>()
        every { index.references(version) } returns rows
        return runCatching {
            LakePromotionCheck(index, RegisteredLakeTableAvailability(catalog))
                .refuseUnavailable(listOf(LakePromotionCheck.Landed(version, "p/read")), PromotionRoutes.of(emptyMap()))
        }.exceptionOrNull()?.let { it as DatapipelinesException }
    }

    @Suppress("UNCHECKED_CAST")
    private fun rows(e: DatapipelinesException) = e.details["unavailable"] as List<Map<String, Any?>>

    private companion object {
        val ENGINE = SqlTableReferenceExtractor.EngineFacts(internalViews = setOf("duckdb_tables", "pragma_version"))

        val CASES =
            listOf(
                Case(1, "lake_main", null, "NORTH", "Events", "resolved north.events", "available"),
                Case(2, "lake_main", "lakecat", "north", "trips", "resolved north.trips", "absent"),
                Case(3, "lake_main", null, null, "orders", "unresolved", "unresolved"),
                Case(4, "lake_file", null, null, "trips", "resolved north.trips", "absent"),
                Case(5, "lake_file", "x", "north", "events", "unresolved", "not_checked"),
                Case(6, "lake_main", null, "information_schema", "tables", "none", "not_checked"),
                Case(7, "lake_empty", null, null, "events", "unresolved", "unresolved"),
                Case(8, "lake_main", null, "south", "events", "resolved south.events", "absent"),
                Case(9, "lake_main", "other", "north", "events", "resolved other.north.events", "absent"),
                Case(10, "lake_file", null, "north", "events", "resolved north.events", "available"),
                Case(11, "lake_file", "x", null, "events", "resolved north.events", "available"),
                Case(12, "lake_main", "x", null, "orders", "unresolved", "not_checked"),
            )
    }
}
