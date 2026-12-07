package co.datapipelines.application.lake

import co.datapipelines.datasources.LakeRegisteredTable
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.datasources.SqlTableReferenceExtractor
import co.datapipelines.pipeline.DatasourceFacts
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.typesystem.Dialect
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #792 §B — [LakeNameStates] over fakes of its four collaborators. The lake registry fake COUNTS its reads per name, the
 * dialect lookup and the default catalog record theirs, and the engine's facts are a mock whose calls are counted.
 *
 * The deployment is §A.2's: workspace `acme` sees `lake_main` (LAKE, default catalog `lakecat`, registered `north.events`
 * and `south.orders`), `lake_file` (LAKE, no default catalog known, registered `north.events`) and `pg_ops` (not LAKE); no
 * datasource is named `lake_none`.
 */
class LakeNameStatesTest {
    private val acme = UUID.randomUUID()
    private val other = UUID.randomUUID()

    /** The datasources visible per workspace: name → dialect. */
    private val visible =
        mutableMapOf(
            acme to mutableMapOf("lake_main" to Dialect.LAKE, "lake_file" to Dialect.LAKE, "pg_ops" to Dialect.POSTGRES),
            other to mutableMapOf<String, Dialect>(),
        )
    private val registry =
        mutableMapOf(
            "lake_main" to listOf(table("north", "events"), table("south", "orders")),
            "lake_file" to listOf(table("north", "events")),
        )
    private val registryReads = mutableListOf<String>()
    private val dialectReads = mutableListOf<String>()
    private val catalogReads = mutableListOf<String>()

    /** The default catalog per datasource name, as `LakeDefaultCatalogs` would derive it; `lake_file`'s is unknown. */
    private val defaults = mutableMapOf("lake_main" to "lakecat")
    private val extractor = mockk<SqlTableReferenceExtractor>()

    init {
        every { extractor.engineFacts() } returns ENGINE
    }

    private val states =
        LakeNameStates(
            DatasourceRegistry { name, workspaceId ->
                dialectReads += name
                visible[workspaceId]?.get(name)?.let { DatasourceFacts(it) }
            },
            LakeTableCatalog { name ->
                registryReads += name
                registry[name].orEmpty()
            },
            LakeDefaultCatalogs { name, _ ->
                catalogReads += name
                defaults[name]
            },
            extractor,
        )

    @Test
    fun `the nine rows of the literal question answer the nine states and identities`() {
        val answers = states.states(acme, NINE)

        answers.map { it.asked } shouldBe NINE
        answers.map { it.state } shouldBe
            listOf("available", "absent", "unresolved", "absent", "not_checked", "not_checked", "not_checked", "absent", "available")
        answers.map { it.identity } shouldBe
            listOf(
                LakeTableIdentity(listOf("north"), "events"),
                LakeTableIdentity(listOf("north"), "trips"),
                null,
                LakeTableIdentity(listOf("north"), "trips"),
                null,
                null,
                null,
                null,
                LakeTableIdentity(listOf("north"), "events"),
            )
    }

    /**
     * The privacy pair: ONE input, two observations — no `lake_shadow` anywhere, then a LAKE `lake_shadow` visible to
     * ANOTHER workspace whose registry holds `north.events`. Both answers are `absent` with no identity, equal, and the
     * registry was never read for `lake_shadow`. Controls through the same fakes: `pg_ops` is `not_checked` with no
     * registry read, `lake_main`'s row 1 is `available` with ONE read.
     */
    @Test
    fun `a datasource the workspace does not see says nothing - absent, no identity, no registry read`() {
        val asked = listOf(LakeNameStates.Asked("lake_shadow", null, "north", "events"))

        val nowhere = states.states(acme, asked)
        visible.getValue(other)["lake_shadow"] = Dialect.LAKE
        registry["lake_shadow"] = listOf(table("north", "events"))
        val elsewhere = states.states(acme, asked)
        val controls = states.states(acme, listOf(NINE[6], NINE[0]))

        nowhere.single().state shouldBe "absent"
        nowhere.single().identity shouldBe null
        elsewhere shouldBe nowhere
        registryReads.count { it == "lake_shadow" } shouldBe 0
        catalogReads.count { it == "lake_shadow" } shouldBe 0
        controls.map { it.state } shouldBe listOf("not_checked", "available")
        registryReads.count { it == "pg_ops" } shouldBe 0
        registryReads.count { it == "lake_main" } shouldBe 1
    }

    /**
     * The counting case: 500 rows that all resolve, 250 over each of two visible lake datasources — one registry read per
     * NAME, the default catalog at most once per datasource (and not at all when no row writes a catalog), the engine's
     * facts at most once; a request with no row of a lake datasource never asks for the engine's facts.
     */
    @Test
    fun `one registry read per datasource name, the default catalog and the engine facts at most once`() {
        visible.getValue(acme)["lake_two"] = Dialect.LAKE
        defaults["lake_two"] = "lakecat"
        registry["lake_two"] = (0 until 250).map { table("north", "t$it") }
        registry["lake_main"] = (0 until 250).map { table("north", "t$it") }
        val withCatalog =
            (0 until 250).map { LakeNameStates.Asked("lake_main", "lakecat", "north", "t$it") } +
                (0 until 250).map { LakeNameStates.Asked("lake_two", "lakecat", "north", "t$it") }

        val answers = states.states(acme, withCatalog)

        answers.map { it.state }.distinct() shouldBe listOf("available")
        registryReads shouldBe listOf("lake_main", "lake_two")
        catalogReads shouldBe listOf("lake_main", "lake_two")
        verify(exactly = 1) { extractor.engineFacts() }

        registryReads.clear()
        catalogReads.clear()
        states.states(acme, withCatalog.map { it.copy(catalog = null) }).map { it.state }.distinct() shouldBe listOf("available")
        registryReads shouldBe listOf("lake_main", "lake_two")
        catalogReads.shouldBeEmpty()

        states.states(acme, listOf(NINE[6], NINE[7]))
        verify(exactly = 2) { extractor.engineFacts() }
    }

    @Test
    fun `the same row twice is answered twice, equally`() {
        val answers = states.states(acme, listOf(NINE[0], NINE[0]))

        answers.size shouldBe 2
        answers[0] shouldBe answers[1]
    }

    @Test
    fun `an empty list is an empty answer and reads nothing`() {
        states.states(acme, emptyList()).shouldBeEmpty()

        dialectReads.shouldBeEmpty()
        registryReads.shouldBeEmpty()
        catalogReads.shouldBeEmpty()
        verify(exactly = 0) { extractor.engineFacts() }
    }

    private companion object {
        /** `LakeTableReferenceResolverTest`'s engine facts. */
        val ENGINE = SqlTableReferenceExtractor.EngineFacts(internalViews = setOf("duckdb_tables", "pragma_version"))

        /** §A.2's nine rows, in order. */
        val NINE =
            listOf(
                LakeNameStates.Asked("lake_main", null, "NORTH", "Events"),
                LakeNameStates.Asked("lake_main", "lakecat", "north", "trips"),
                LakeNameStates.Asked("lake_main", null, null, "orders"),
                LakeNameStates.Asked("lake_file", null, null, "trips"),
                LakeNameStates.Asked("lake_file", "x", "north", "events"),
                LakeNameStates.Asked("lake_main", null, "information_schema", "tables"),
                LakeNameStates.Asked("pg_ops", null, "public", "users"),
                LakeNameStates.Asked("lake_none", null, "north", "events"),
                LakeNameStates.Asked("lake_file", "x", null, "events"),
            )

        fun table(
            namespace: String,
            name: String,
        ) = LakeRegisteredTable(listOf(namespace), name, "parquet", "s3://b/$namespace/$name", null, null)
    }
}
