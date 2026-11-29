package co.datapipelines.mcp

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The BACKWARD half of the served dashboards error reference (#1127). The forward half is
 * [co.datapipelines.integration.DashboardErrorReferenceE2eTest]: every row the reference
 * documents is provoked on the wire and named. This one holds the reference to the artifacts
 * whose codes it names — every code literal the dashboard catalog, the embedded client bundle
 * and the reference relay carry is either documented in `skill/dashboards-errors.md` or named
 * below with why it cannot be. A code deleted from the reference goes red here before a host's
 * team ever meets it on the wire; a code ADDED to those artifacts without a row goes red here
 * the same way (the scan, not a golden, is the truth — prose may move freely).
 *
 * Sources are read as repo-tree text (like [DocSetGoldenTest] reads the narrative resources):
 * a source scan names the constant, the catalog does not have to be on this module's test
 * classpath. Registered in the lane check's cross-module guards because it reads beyond its
 * own module — `visualization`'s catalog, `web`'s client bundle, `pipeline-contract`'s catalog
 * and the `examples` relay.
 */
class DashboardErrorReferenceCoverageTest {
    private val root = SpecFiles.root

    /** The served reference itself — the raw resource the walk serves rendered (codes are identical). */
    private val reference: String =
        File(root, "modules/mcp-server/src/main/resources/skill/dashboards-errors.md").readText()

    /** `visualization`'s catalog — the runtime's own error constants (pipeline-contract §13.23's twin). */
    private val dashboardCatalog: String =
        File(root, "modules/visualization/src/main/kotlin/co/datapipelines/visualization/DashboardErrorCodes.kt")
            .readText()

    /** `pipeline-contract`'s catalog — where the platform codes the reference borrows are defined. */
    private val platformCatalog: String =
        File(root, "modules/pipeline-contract/src/main/kotlin/co/datapipelines/pipeline/PipelineErrorCodes.kt")
            .readText()

    /** The embedded client SDK's bundle (the SDK module and the four renderer family files it loads). */
    private val clientBundle: List<File> =
        listOf(File(root, "modules/web/src/main/resources/static/js/datapipelines-dashboard.js")) +
            File(root, "modules/web/src/main/resources/static/js/dashboards")
                .listFiles { f: File -> f.name.endsWith(".js") }!!
                .toList()

    /** The reference relay the host's team stands in front of the four routes. */
    private val relay: String = File(root, "examples/dashboard-proxy/proxy.mjs").readText()

    /**
     * Catalog constants the reference intentionally does not document, by prefix, with the why.
     * These are the authoring and lifecycle surfaces: §13.23's own reference holds them
     * (DashboardErrorCodesSpecDriftTest, in both directions). A prefix here may not swallow a
     * documented code — the overlap check below forces the prefix list to narrow when a code
     * becomes runtime-reachable and gains a row.
     */
    private val catalogCannotReach: Map<String, String> =
        mapOf(
            "dashboard.version." to "the lifecycle — versioning verbs, not the runtime routes; §13.23's own reference holds it",
            "dashboard.release." to "the release closure's own surface; §13.23's own reference holds it",
            "dashboard.import." to "import/promotion, not the runtime routes; §13.23's own reference holds it",
            "dashboard.authoring." to "the deployment authoring switch, not the runtime routes; §13.23's own reference holds it",
            "dashboard.binding." to "the key-kind binding surface (key creation), not the runtime routes; §13.23's own reference holds it",
        )

    /** The save-time document's codes — a closed list, not a prefix (§13.23's own reference holds them). */
    private val saveTimeDocument: Set<String> =
        setOf(
            "dashboard.validation.name_invalid",
            "dashboard.validation.new_root_requires_confirmation",
            "dashboard.validation.name_taken",
            "dashboard.validation.duplicate_name",
            "dashboard.validation.unknown_object",
            "dashboard.validation.parent_action_binding",
            "dashboard.validation.scope_omits_consumer",
            "dashboard.validation.source_not_released",
            "dashboard.validation.parameter_unbound",
            "dashboard.validation.too_many_invocations",
            "dashboard.validation.layout_invalid",
            "dashboard.validation.dependency_not_found",
        )

    /** Client literals that are not error surfaces — the success event, surfaced nowhere as an error. */
    private val clientCannotReach: Map<String, String> =
        mapOf(
            "parameters.applied" to "the apply SUCCESS event (severity info), not an error surface",
        )

    /**
     * The platform codes the reference borrows outside its own catalog — Table 1's cross-family
     * rows and the stream table's closed pipeline codes. Each must exist in `pipeline-contract`'s
     * catalog (the typo guard: a misspelled anchor is red) and stay documented in the reference
     * (the deletion guard: G1 of #1127's gate set).
     */
    private val borrowedPlatformCodes: List<String> =
        listOf(
            "auth.api_key.missing",
            "auth.api_key.invalid",
            "auth.api_key.expired",
            "rate_limit.exceeded",
            "rate_limit.unavailable",
            "request.body_too_large",
            "endpoint.key_kind_refused",
            "endpoint.not_acceptable",
            "pipeline.execution.invalid_parameter_type",
            "pipeline.execution.aborted",
            "pipeline.execution.not_found",
            "pipeline.execution.timeout",
            "pipeline.execution.instance_lost",
            "pipeline.script.row_shape_mismatch",
        )

    private val codeRegex = Regex("\"([a-z0-9_]+(?:\\.[a-z0-9_]+)+)\"")

    @Test
    fun `every catalog constant is documented or cannot-reach`() {
        val constants =
            codeRegex
                .findAll(dashboardCatalog)
                .map { it.groupValues[1] }
                .filter { it.startsWith("dashboard.") }
                .toList()
        constants shouldHaveAtLeastSize 40 // non-vacuity: the scan saw the real catalog
        for (code in constants) {
            val cannotReach =
                catalogCannotReach.entries.firstOrNull { code.startsWith(it.key) } != null ||
                    code in saveTimeDocument
            when {
                code in reference -> {
                    withClue("$code is documented AND cannot-reach — the prefix list is stale, narrow it") {
                        cannotReach shouldBe false
                    }
                }

                else -> {
                    withClue("$code is neither documented in the reference nor on a cannot-reach list") {
                        cannotReach shouldBe true
                    }
                }
            }
        }
    }

    @Test
    fun `every client bundle code literal is documented`() {
        val families =
            listOf(
                "dashboard",
                "endpoint",
                "proxy",
                "rate_limit",
                "auth",
                "request",
                "pipeline",
                "actions",
                "parameters",
                "session",
                "transport",
                "host",
                "init",
                "bootstrap",
                "render",
                "stream",
            )
        val literals =
            clientBundle
                .flatMap { f -> codeRegex.findAll(f.readText()).map { it.groupValues[1] } }
                .filter { code -> families.any { code == it || code.startsWith("$it.") } }
                .toSet()
        literals shouldHaveAtLeastSize 30 // non-vacuity: the scan saw the real bundle
        for (code in literals.sorted()) {
            if (code in clientCannotReach) {
                withClue("$code is documented in the reference AND on the client cannot-reach list — stale") {
                    (code in reference) shouldBe false
                }
                continue
            }
            withClue("the client bundle surfaces $code but the reference documents it nowhere") {
                reference shouldContain code
            }
        }
    }

    @Test
    fun `every relay code is documented`() {
        val literals =
            codeRegex
                .findAll(relay)
                .map { it.groupValues[1] }
                .filter { it.startsWith("proxy.") }
                .toSet()
        literals shouldHaveAtLeastSize 8 // non-vacuity: the scan saw the real relay
        for (code in literals.sorted()) {
            withClue("the relay answers $code but the reference documents it nowhere") {
                reference shouldContain code
            }
        }
    }

    @Test
    fun `the platform codes the reference borrows exist and stay documented`() {
        for (code in borrowedPlatformCodes) {
            withClue("$code is not a pipeline-contract constant — a misspelled anchor") {
                platformCatalog shouldContain "\"$code\""
            }
            withClue("the reference dropped $code — a row or a closed stream code vanished") {
                reference shouldContain code
            }
        }
    }
}
