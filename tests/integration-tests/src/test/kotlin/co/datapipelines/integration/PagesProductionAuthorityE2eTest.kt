package co.datapipelines.integration

import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.RefusingPolicyPort
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.SampleResult
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionMode
import co.datapipelines.web.config.PagesAuthorityConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.AnnotationConfigApplicationContext

/**
 * **A normal boot holds the stock refusing Pages authority and adds no entry point** (#1347, I line 364).
 *
 * The real application, booted with the shared integration properties and no Pages override, resolves exactly one
 * bean of each port, each from its `PagesAuthorityConfiguration` method. Both refuse the pinned synthetic requests:
 * preparation stays unresolved, a direct selection is 409 `pipeline.promotion.activation_conflict` because the
 * future provider is absent, and only the in-process `RequiredReaderUnavailable` observation turns either into 503.
 * The only handlers under the Pages roots are the three saved design GETs. Every live handler template is in the static
 * reservation scan. A separate test assembly with permissive beans is approved, and the stock assertions refuse it.
 * The compiler runs on this Standalone assembly in the outbound (release) and receive contexts.
 */
class PagesProductionAuthorityE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext

    @Test
    fun `each port is one bean from its Web configuration method and refuses`() {
        val policy = single(PolicyPort::class.java, "policyPort")
        val selection = single(ProtectedSelectionPort::class.java, "protectedSelectionPort")
        policy.shouldBeInstanceOf<RefusingPolicyPort>()
        selection.shouldBeInstanceOf<RefusingProtectedSelectionPort>()
        PagesAuthorityFixtures.assertPolicyRefuses(policy)
        PagesAuthorityFixtures.assertSelectionRefuses(selection)
        // Same beans, same inputs; only the in-process observation changes, and only to a refusal.
        policy.check(PagesAuthorityFixtures.policy()).shouldBeInstanceOf<PolicyDecision.Unresolved>()
        policy.check(PagesAuthorityFixtures.policy(PagesAuthorityFixtures.OBSERVATION)) shouldBe PolicyDecision.ProviderUnavailable
        val direct = selection.classify(PagesAuthorityFixtures.selection(SelectionMode.DIRECT))
        direct.shouldBeInstanceOf<SelectionDecision.ActivationConflict>()
        selection.classify(PagesAuthorityFixtures.selection(SelectionMode.DIRECT, PagesAuthorityFixtures.OBSERVATION)) shouldBe
            SelectionDecision.ProviderUnavailable
    }

    @Test
    fun `a permissive test assembly is approved and fails the stock refusal assertions`() {
        AnnotationConfigApplicationContext(PagesAuthorityFixtures.PermissiveAssembly::class.java).use { assembly ->
            val policy = assembly.getBean(PolicyPort::class.java)
            val selection = assembly.getBean(ProtectedSelectionPort::class.java)
            policy.check(PagesAuthorityFixtures.policy()) shouldBe PolicyDecision.Approved
            selection.classify(PagesAuthorityFixtures.selection(SelectionMode.PREPARE)) shouldBe SelectionDecision.Allowed
            shouldThrow<AssertionError> { PagesAuthorityFixtures.assertPolicyRefuses(policy) }
            shouldThrow<AssertionError> { PagesAuthorityFixtures.assertSelectionRefuses(selection) }
        }
    }

    @Test
    fun `the boot registers exactly the saved Pages reads and every live template is scanned or reserved`() {
        val live = EntryDiscovery.handlerMethods(context)
        // A framework handler outside co.datapipelines (the Boot error controller) is reserved through PublicPaths.
        val known =
            PagesReservationInventory.templates.map { PagesReservationInventory.normalize(it.template) }.toSet() +
                PagesReservationInventory.expected
        withClue("live handler templates neither the static scan nor the reservation set holds") {
            val missing = live.map { PagesReservationInventory.normalize(it.pattern) }.filterNot { it in known }.distinct()
            missing.joinToString("\n") shouldBe ""
        }
        val pagesRoots = listOf("/pages-admin", "/_pages", "/preview")
        withClue("a handler under a Pages root") {
            val underRoots = live.filter { row -> pagesRoots.any { row.pattern == it || row.pattern.startsWith("$it/") } }
            underRoots.filter { it.pattern.startsWith("/_pages") || it.pattern.startsWith("/preview") } shouldBe emptyList()
            underRoots.map { it.method to it.pattern }.toSet() shouldBe EXPECTED_STOCK_ADMIN_ROUTES
        }
        withClue("a Pages type is a handler or filter") {
            val types = EntryRuntime.handlerBeanTypes(context).map { it.name } + EntryRuntime.filters(context).map { it.type }
            val pagesTypes = types.filter { it.startsWith("co.datapipelines.pages.") || it.substringAfterLast('.').startsWith("Pages") }
            pagesTypes.toSet() shouldBe EXPECTED_STOCK_PAGES_TYPES
        }
    }

    @Test
    fun `the compiler refuses the namespaces and keeps the admitted routes in the outbound and receive contexts`() {
        val compiler = Pages.compiler()
        val contexts =
            listOf(
                PagesAuthorityFixtures.context(DesignOperation.RELEASE, BodyOrigin.STORED),
                PagesAuthorityFixtures.context(DesignOperation.RECEIVE, BodyOrigin.SUBMITTED),
            )
        val refused = PagesReservationInventory.NAMESPACES.flatMap { listOf(it, "$it/child") } + listOf("/health", "/site/brand")
        for (context in contexts) {
            for (route in refused) {
                val result = compiler.compile(PagesAuthorityFixtures.staticPage(route), context)
                withClue("${context.operation} $route") {
                    val invalid = result.shouldBeInstanceOf<CompileResult.Invalid>()
                    (invalid.status to invalid.code) shouldBe (400 to PagesErrorCodes.PAGE_INVALID_DESIGN)
                    invalid.issues.map { it.path } shouldBe listOf("/route")
                }
            }
            for (route in listOf("/application/sessions", "/pricing", "/for/customers")) {
                val admitted = compiler.compile(PagesAuthorityFixtures.staticPage(route), context)
                withClue("${context.operation} $route") { admitted.status shouldBe 200 }
            }
        }
    }

    @Test
    fun `the saved sample renders with zero reader calls`() {
        val reader = PagesAuthorityFixtures.CountingReader()
        val saveContext = PagesAuthorityFixtures.context(DesignOperation.SAVE, BodyOrigin.SUBMITTED, reader)
        val compiled = Pages.compiler().compile(PagesAuthorityFixtures.FAQ_PAGE, saveContext)
        val design = compiled.shouldBeInstanceOf<CompileResult.Compiled>().design
        val sample = Pages.sampleRenderer().render(design, PagesPresentations.productionDefault(null), null, 1, LIMIT)
        val document = sample.shouldBeInstanceOf<SampleResult.Document>()
        document.status shouldBe 200
        document.text shouldContain "Synthetic question 1347"
        reader.calls.get() shouldBe 0
        // The counter is live: a direct call moves it, so the zero above is an observation.
        val probe =
            DescribeRequest(PagesAuthorityFixtures.WORKSPACE, ReadPurpose.PREVIEW, null, PagesAuthorityFixtures.RESOURCE, emptyList())
        reader.describe(probe)
        reader.calls.get() shouldBe 1
    }

    private fun <T : Any> single(
        type: Class<T>,
        method: String,
    ): T {
        val names = context.getBeanNamesForType(type)
        withClue("${type.simpleName} beans") { names.toList() shouldBe listOf(method) }
        val definition = (context as ConfigurableApplicationContext).beanFactory.getBeanDefinition(method)
        definition.factoryMethodName shouldBe method
        val factory = requireNotNull(definition.factoryBeanName) { "$method has no factory bean" }
        context.getType(factory)?.name shouldBe PagesAuthorityConfiguration::class.java.name
        return context.getBean(method, type)
    }

    private companion object {
        const val LIMIT = 1_048_576L

        val EXPECTED_STOCK_PAGES_TYPES =
            setOf(
                "co.datapipelines.web.navigation.PagesTreeController",
                "co.datapipelines.web.ui.pages.PagesUiController",
                "co.datapipelines.web.ui.pages.PagesSampleController",
                "co.datapipelines.web.ui.pages.PagesUiDesignController",
                "co.datapipelines.web.ui.pages.PagesUiShapeController",
                "co.datapipelines.web.ui.pages.PagesUiSiteController",
                "co.datapipelines.web.ui.pages.PagesUiRecordController",
                "co.datapipelines.web.pages.PagesSystemDesignController",
                "co.datapipelines.web.pages.PagesSystemShapeController",
                "co.datapipelines.web.pages.PagesSystemSiteController",
                "co.datapipelines.web.pages.PagesSystemRecordController",
                "PagesSampleDispatchFilter",
            )

        val EXPECTED_STOCK_ADMIN_ROUTES =
            setOf(
                // P2 saved design reads
                "GET" to "/pages-admin/{workspaceId}/pages",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/sample",
                // P8 pages authoring, lifecycle, and live preview forms
                "GET" to "/pages-admin/{workspaceId}/pages/catalog",
                "GET" to "/pages-admin/{workspaceId}/pages/new",
                "POST" to "/pages-admin/{workspaceId}/pages",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/edit",
                "POST" to "/pages-admin/{workspaceId}/pages/{id}/save",
                "POST" to "/pages-admin/{workspaceId}/pages/validate",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/release",
                "POST" to "/pages-admin/{workspaceId}/pages/{id}/release",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/switch",
                "POST" to "/pages-admin/{workspaceId}/pages/{id}/switch",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/discard",
                "POST" to "/pages-admin/{workspaceId}/pages/{id}/discard",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/restore",
                "POST" to "/pages-admin/{workspaceId}/pages/{id}/restore",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/purge",
                "POST" to "/pages-admin/{workspaceId}/pages/{id}/purge",
                "GET" to "/pages-admin/{workspaceId}/pages/{id}/preview",
                "POST" to "/pages-admin/{workspaceId}/pages/{id}/preview",
                // P8 shapes authoring and lifecycle forms
                "GET" to "/pages-admin/{workspaceId}/shapes",
                "GET" to "/pages-admin/{workspaceId}/shapes/{id}",
                "GET" to "/pages-admin/{workspaceId}/shapes/new",
                "POST" to "/pages-admin/{workspaceId}/shapes",
                "GET" to "/pages-admin/{workspaceId}/shapes/{id}/edit",
                "POST" to "/pages-admin/{workspaceId}/shapes/{id}/save",
                "POST" to "/pages-admin/{workspaceId}/shapes/validate",
                "GET" to "/pages-admin/{workspaceId}/shapes/{id}/release",
                "POST" to "/pages-admin/{workspaceId}/shapes/{id}/release",
                "GET" to "/pages-admin/{workspaceId}/shapes/{id}/switch",
                "POST" to "/pages-admin/{workspaceId}/shapes/{id}/switch",
                "GET" to "/pages-admin/{workspaceId}/shapes/{id}/discard",
                "POST" to "/pages-admin/{workspaceId}/shapes/{id}/discard",
                "GET" to "/pages-admin/{workspaceId}/shapes/{id}/restore",
                "POST" to "/pages-admin/{workspaceId}/shapes/{id}/restore",
                "GET" to "/pages-admin/{workspaceId}/shapes/{id}/purge",
                "POST" to "/pages-admin/{workspaceId}/shapes/{id}/purge",
                // P8 sites management and held reconcile forms
                "GET" to "/pages-admin/{workspaceId}/sites",
                "GET" to "/pages-admin/{workspaceId}/sites/new",
                "POST" to "/pages-admin/{workspaceId}/sites",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/origin/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/origin/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/enabled/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/enabled/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/branding/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/branding/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/store/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/store/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/grants/{grantId}/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/grants/{grantId}/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/policies/{name}/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/policies/{name}/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/editor-shapes/{type}/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/editor-shapes/{type}/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/pages/{id}/activate",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/pages/{id}/activate",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/pages/{id}/deactivate",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/pages/{id}/deactivate",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/reconcile",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/reconcile",
                // P8 editorial records forms
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/new",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/edit",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/save",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/publish",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/publish",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/withdraw",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/withdraw",
                "GET" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/archive",
                "POST" to "/pages-admin/{workspaceId}/sites/{site}/types/{type}/records/{id}/archive",
            )
    }
}
