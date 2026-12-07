package co.datapipelines.parameters

import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.Datasource
import co.datapipelines.parameters.EvaluatorFixtures.attempt
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * #1135 r5 F3 at runtime — the REAL [SelectorRunner] over real template rows and real pools: a STORED set version whose
 * picker reads the end user on an H2 datasource (written before the rule, so no validator saw it) gives that picker the
 * existing safe field failure `pipeline.node.query_execution_failed` with no options, and leases no H2 connection for it.
 * Its ordinary H2 sibling and a PostgreSQL reader keep their normal options. The conditional reader whose selected arm
 * omits the bind today is refused just the same: the rule reads the pinned closure, not today's render. (`VALUE` is a
 * keyword in H2, so the H2 queries quote the column label.)
 */
class SelectorRunnerEndUserH2Test {
    private lateinit var customers: CustomerRegistry
    private lateinit var harness: ParametersHarness
    private val workspace = ParametersTestDb.WORKSPACE
    private val h2Url = "jdbc:h2:mem:school_${UUID.randomUUID().toString().replace("-", "")};DB_CLOSE_DELAY=-1"
    private val h2Keeper = DriverManager.getConnection(h2Url, "sa", "")

    @BeforeEach
    fun seed() {
        ParametersTestDb.reset()
        CustomerDb.seed()
        h2Keeper.createStatement().use {
            it.execute("CREATE TABLE kids (parent VARCHAR(64), name VARCHAR(64)); INSERT INTO kids VALUES ('alice', 'Kid A')")
        }
        customers = CustomerRegistry(CustomerDb.datasource())
        customers.register(
            Datasource(
                name = H2,
                displayName = H2,
                dialect = Dialect.H2,
                jdbcUrl = h2Url,
                credentialKind = CredentialKind.NONE,
            ),
        )
        harness = ParametersHarness(customers = customers)
    }

    @AfterEach
    fun close() {
        customers.close()
        harness.engines.close()
        h2Keeper.close()
    }

    private fun evaluator() = ParameterEvaluator(SelectorRunner(harness.engines, customers, ParametersConfig()), SelectorPool(4, 64))

    private fun select(
        name: String,
        ref: TemplateRef,
        datasource: String,
    ) = """{ "name": "$name", "label": "L", "type": "STRING", "kind": "SELECT", "cardinality": "SINGLE", "required": false,
             "source": { "template": { "id": "${ref.id}", "version": ${ref.version} }, "datasource": "$datasource" } }"""

    @Test
    fun `a stored H2 reader fails its field before any lease, its H2 sibling and a PostgreSQL reader keep their options`() {
        val reader =
            harness.template(
                "acme/school/my_children.sql",
                "SELECT name AS \"value\", name AS \"display_value\", FALSE AS \"is_default\" FROM kids WHERE parent = :end_user_id",
            )
        val conditional =
            harness.template(
                "acme/school/maybe_children.sql",
                "SELECT name AS \"value\", name AS \"display_value\", FALSE AS \"is_default\" FROM kids" +
                    "<#if show_mine??> WHERE parent = :end_user_id</#if>",
            )
        val ordinary =
            harness.template(
                "acme/school/all_children.sql",
                "SELECT name AS \"value\", name AS \"display_value\", FALSE AS \"is_default\" FROM kids",
            )
        val pgReader =
            harness.template(
                "acme/sales/mine.sql",
                "SELECT code AS value, name AS display_value, is_home AS is_default FROM sel.country WHERE :end_user_id IS NOT NULL",
            )
        val stored =
            EvaluatorFixtures.version(
                select("child", reader, H2),
                select("maybe", conditional, H2),
                select("all", ordinary, H2),
                select("country", pgReader, CustomerDb.WAREHOUSE),
                workspace = workspace,
            )
        val leasesBefore = customers.leases.get()
        val response =
            evaluator().evaluateBlocking(workspace, stored, emptyMap(), attempt(), EvaluationScope(null, EndUserBind("alice")))

        listOf("child", "maybe").forEach { name ->
            val state = response.parameters.single { it.definition.name == name }.state
            withClue(name) {
                state.errors.map { it.code } shouldBe listOf(PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED)
                state.errors.single().details["reason"] shouldBe "end_user_unsupported"
                (state.options ?: emptyList()).shouldBeEmpty()
                state.value shouldBe null
                state.errors
                    .single()
                    .message
                    .contains("alice") shouldBe false
            }
        }
        response.parameters.single { it.definition.name == "all" }.state.let {
            it.errors.shouldBeEmpty()
            it.options?.map { option -> option.value } shouldBe listOf("Kid A")
        }
        response.parameters
            .single { it.definition.name == "country" }
            .state.errors
            .shouldBeEmpty()
        response.valid shouldBe false
        withClue("only the H2 sibling and the PostgreSQL reader leased a connection") { customers.leases.get() - leasesBefore shouldBe 2 }
    }

    private companion object {
        const val H2 = "h2_school"
    }
}
