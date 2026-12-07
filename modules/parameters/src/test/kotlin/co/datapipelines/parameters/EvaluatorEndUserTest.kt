package co.datapipelines.parameters

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.parameters.EvaluatorFixtures.attempt
import co.datapipelines.parameters.EvaluatorFixtures.selections
import co.datapipelines.parameters.EvaluatorFixtures.templateSelect
import co.datapipelines.parameters.EvaluatorFixtures.version
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #1135 A.2 and the Security section's sharing case — the end user's id inside the evaluator (D3): it reaches THIS
 * evaluation's bind and never its render context; absent, the statement that binds it is refused before the driver
 * (never bound as null); a selection of that name refuses the whole request before any selector; two evaluations at the
 * same moment for two end users each bind their own value and get their own options (G2).
 */
class EvaluatorEndUserTest {
    private val selectors = ScriptedSelectors()

    private fun evaluator() = ParameterEvaluator(selectors, SelectorPool(4, 64))

    private val children = version(templateSelect("child", template = "acme/school/my_children.sql"))

    @Test
    fun `the value reaches the selector's bind, and only the bind - never the render context`() {
        selectors["acme/school/my_children.sql"] = { ScriptedSelectors.options("K1") }
        evaluator().evaluateBlocking(
            EvaluatorFixtures.WORKSPACE,
            children,
            emptyMap(),
            attempt(),
            EvaluationScope(null, EndUserBind("alice")),
        )
        val request = selectors.requests.single()
        request.binds[SetEndUser.NAME] shouldBe IdentityBind("alice")
        // r3 F3: the bound argument never renders its value.
        request.binds[SetEndUser.NAME].toString() shouldBe "IdentityBind(redacted)"
        (SetEndUser.NAME in request.context) shouldBe false
    }

    @Test
    fun `absent, the bind is not in the map, so the statement is refused before the driver - never bound as null`() {
        evaluator().evaluateBlocking(EvaluatorFixtures.WORKSPACE, children, emptyMap(), attempt())
        val binds = selectors.requests.single().binds
        (SetEndUser.NAME in binds) shouldBe false
        // The runner's own translation of a statement that binds it, over exactly these binds: refused, nothing positional.
        SelectorBinds
            .translate("SELECT id AS value FROM kids WHERE parent = :end_user_id ORDER BY 1", Dialect.POSTGRES, binds, 2_100)
            .shouldBeInstanceOf<SelectorBinds.Translation.Missing>()
            .name shouldBe SetEndUser.NAME
    }

    @Test
    fun `a selection named end_user_id refuses the whole request before any selector - with or without an end user`() {
        listOf(null, EndUserBind("alice")).forEach { endUser ->
            val refused =
                shouldThrow<DatapipelinesException> {
                    evaluator().evaluateBlocking(
                        EvaluatorFixtures.WORKSPACE,
                        children,
                        selections(SetEndUser.NAME to "mallory"),
                        attempt(),
                        EvaluationScope(null, endUser),
                    )
                }
            refused.code shouldBe ParameterErrorCodes.EVALUATE_UNKNOWN_PARAMETER
            refused.details["unknown"] shouldBe listOf(SetEndUser.NAME)
        }
        selectors.requests.size shouldBe 0
    }

    @Test
    fun `a stored set that still carries a parameter of the reserved name cannot take that selection either`() {
        val legacy = version("""{ "name": "end_user_id", "label": "Old", "type": "STRING", "kind": "INPUT" }""")
        shouldThrow<DatapipelinesException> {
            evaluator().evaluateBlocking(EvaluatorFixtures.WORKSPACE, legacy, selections(SetEndUser.NAME to "mallory"), attempt())
        }.code shouldBe ParameterErrorCodes.EVALUATE_UNKNOWN_PARAMETER
    }

    /**
     * #1135 r3 F3 — a selector failure in an evaluation that carries the end user's id: the driver's text (which quotes
     * the bound value) is withheld from the error's message and details, and so from the session's JSON projection of the
     * answer — the projection #1133 will hand an embedding session, exercised here in isolation. The same failure in an
     * ordinary evaluation keeps its bounded technical detail. On the reviewed tip the driver's text crossed in both.
     */
    @Test
    fun `an identity-carrying failure withholds the driver's text from every projection - an ordinary one keeps its detail`() {
        val driver = "ERROR: invalid input syntax for type integer: \"IDENTITY-EVAL-58-DRIVER-MARK\""
        selectors["acme/school/my_children.sql"] =
            { SelectorRun.Failed("pipeline.node.query_execution_failed", driver, mapOf("sql_state" to "22P02")) }
        val carried =
            evaluator().evaluateBlocking(
                EvaluatorFixtures.WORKSPACE,
                children,
                emptyMap(),
                attempt(),
                EvaluationScope(null, EndUserBind("IDENTITY-EVAL-58")),
            )
        val withheld =
            carried.parameters
                .single()
                .state.errors
                .single()
        withheld.code shouldBe "pipeline.node.query_execution_failed"
        withheld.message shouldBe "The technical detail is withheld: this evaluation carried the end user's id."
        withheld.details["sql_state"] shouldBe "22P02"
        val session = EvaluateResponseJson.write(carried).toString()
        session shouldNotContain "IDENTITY-EVAL-58"
        session shouldNotContain "DRIVER-MARK"
        val ordinary = evaluator().evaluateBlocking(EvaluatorFixtures.WORKSPACE, children, emptyMap(), attempt())
        ordinary.parameters
            .single()
            .state.errors
            .single()
            .message shouldContain "DRIVER-MARK"
    }

    @Test
    fun `G2 - two evaluations pending together at bind time each bind their own end user and get their own options`() {
        val observations = overlap()
        assertOwn(observations)
    }

    @Test
    fun `G2 falsified - a mismatched observation fails the bind assertion, a mismatched option fails the option assertion`() {
        val real = overlap()
        val swappedBinds = real.mapValues { (who, seen) -> seen.copy(bound = real.getValue(other(who)).bound) }
        shouldThrow<AssertionError> {
            assertOwn(
                swappedBinds,
            )
        }.message.orEmpty().let { withClue(it) { it.contains("bound") shouldBe true } }
        val swappedOptions = real.mapValues { (who, seen) -> seen.copy(options = real.getValue(other(who)).options) }
        shouldThrow<AssertionError> { assertOwn(swappedOptions) }.message.orEmpty().let {
            withClue(it) { it.contains("options") shouldBe true }
        }
    }

    /** What one evaluation's selector saw at bind time and what its response offered. */
    private data class Observed(
        val bound: Any?,
        val options: List<Any?>,
    )

    private fun other(who: String) = if (who == ALICE) BOB else ALICE

    /**
     * Two evaluations on two threads, each held at its selector by a two-party barrier: the barrier opens only when BOTH
     * are pending at bind time (each has its binds in hand), then each answers one option derived from its own bind. A
     * barrier that times out fails the run; the pool is shut down whatever happened.
     */
    private fun overlap(): Map<String, Observed> {
        val barrier = CyclicBarrier(2)
        // Keyed by the EVALUATION (each runs in its own workspace), never by the value it bound.
        val seen = ConcurrentHashMap<java.util.UUID, Any?>()
        selectors["acme/school/my_children.sql"] = { request ->
            val bound = (request.binds[SetEndUser.NAME] as IdentityBind).value
            barrier.await(BARRIER_SECONDS, TimeUnit.SECONDS)
            seen[request.workspaceId] = bound
            ScriptedSelectors.options("child-of-$bound")
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                listOf(ALICE, BOB).associateWith { who ->
                    pool.submit<EvaluateResponse> {
                        val set =
                            version(templateSelect("child", template = "acme/school/my_children.sql"), workspace = WORKSPACES.getValue(who))
                        evaluator().evaluateBlocking(
                            WORKSPACES.getValue(who),
                            set,
                            emptyMap(),
                            attempt(),
                            EvaluationScope(null, EndUserBind(who)),
                        )
                    }
                }
            val responses = futures.mapValues { (_, future) -> future.get(BARRIER_SECONDS * 2, TimeUnit.SECONDS) }
            withClue("both evaluations were pending at bind time together") { barrier.isBroken shouldBe false }
            return responses.mapValues { (who, response) ->
                Observed(
                    seen[WORKSPACES.getValue(who)],
                    response.parameters
                        .single()
                        .state.options
                        .orEmpty()
                        .map { it.value },
                )
            }
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(BARRIER_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun assertOwn(observations: Map<String, Observed>) {
        observations.keys shouldBe setOf(ALICE, BOB)
        observations.forEach { (who, seen) ->
            withClue("$who's evaluation: bound") { seen.bound shouldBe who }
            withClue("$who's evaluation: options") { seen.options shouldBe listOf("child-of-$who") }
        }
    }

    private companion object {
        const val ALICE = "alice"
        const val BOB = "bob"
        const val BARRIER_SECONDS = 10L
        val WORKSPACES =
            mapOf(
                ALICE to java.util.UUID.fromString("defa0000-0000-0000-0000-0000000a1135"),
                BOB to java.util.UUID.fromString("defa0000-0000-0000-0000-0000000b1135"),
            )
    }
}
