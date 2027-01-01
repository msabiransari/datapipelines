package co.datapipelines.integration

import co.datapipelines.pages.AuthorityOperation
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PolicyRequest
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.RequiredReaderUnavailable
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionMode
import co.datapipelines.pages.SelectionRequest
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.TemporaryReason
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The synthetic inputs and the refusal assertions of the DP Pages authority checks (#1347). The same pinned
 * resource and requests feed the stock beans of a normal boot and the permissive beans of the test assembly, so
 * the only difference between the two runs is the bean.
 */
object PagesAuthorityFixtures {
    const val WORKSPACE: String = "ws-synthetic-1347"

    val RESOURCE: DesignPin = DesignPin("page", "Faq", 1, true, "a".repeat(DIGEST_LENGTH))

    val OBSERVATION: RequiredReaderUnavailable = RequiredReaderUnavailable("pages-policy-provider")

    fun policy(observation: RequiredReaderUnavailable? = null): PolicyRequest =
        PolicyRequest(
            WORKSPACE,
            "site:community",
            AuthorityOperation.PREPARE,
            PagesChannel.UI,
            ReadPurpose.SITE_READ,
            RESOURCE,
            emptyList(),
            observation,
        )

    fun selection(
        mode: SelectionMode,
        observation: RequiredReaderUnavailable? = null,
    ): SelectionRequest =
        SelectionRequest(WORKSPACE, mode, PagesChannel.UI, RESOURCE, listOf(RESOURCE), emptyList(), emptyList(), emptyMap(), observation)

    /** The stock policy answer: preparation is unresolved, nothing is approved, the observation gives 503. */
    fun assertPolicyRefuses(port: PolicyPort) {
        withClue("private preparation must stay unresolved") { port.check(policy()).shouldBeInstanceOf<PolicyDecision.Unresolved>() }
        for (operation in AuthorityOperation.entries) {
            val decision = port.check(policy().copy(operation = operation))
            withClue("$operation was approved") { (decision is PolicyDecision.Approved) shouldBe false }
        }
        port.check(policy(OBSERVATION)) shouldBe PolicyDecision.ProviderUnavailable
    }

    /** The stock selection answer: preparation unresolved, a direct change 409 with uncertain impact, the observation 503. */
    fun assertSelectionRefuses(port: ProtectedSelectionPort) {
        port.classify(selection(SelectionMode.PREPARE)).shouldBeInstanceOf<SelectionDecision.UnresolvedRequirement>()
        val direct =
            withClue("a direct selection must be refused before any write") {
                port.classify(selection(SelectionMode.DIRECT)).shouldBeInstanceOf<SelectionDecision.ActivationConflict>()
            }
        (direct.status to direct.code) shouldBe (409 to "pipeline.promotion.activation_conflict")
        for (mode in SelectionMode.entries) port.classify(selection(mode, OBSERVATION)) shouldBe SelectionDecision.ProviderUnavailable
    }

    /** A static page body at [route]: one heading, no bindings, no parameters. */
    fun staticPage(route: String): ByteArray =
        """
        {"name":"About","site":"community","route":"$route","title":"About us",
         "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
         "parameters":{},"bindings":{}}
        """.trimIndent().toByteArray(Charsets.UTF_8)

    /** A record list with one synthetic saved sample. */
    val FAQ_PAGE: ByteArray =
        """
        {"name":"Faq","site":"community","route":"/questions","title":"Questions",
         "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[{"id":"entries","component":"table@1","binding":"faq",
           "props":{"caption":"Questions","columns":[{"field":"question","label":"Question"}]}}]},
         "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}},
         "demo":{"inputs":{},"rows":{"faq":[{"question":"Synthetic question 1347","answer":"Synthetic answer"}]}}}
        """.trimIndent().toByteArray(Charsets.UTF_8)

    private val FAQ_SHAPE =
        """
        {"name":"FaqEntry","fields":[
          {"id":"question","label":"Question","type":"STRING","nullable":false},
          {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
         "projections":{"public":["question","answer"],"editor":["question","answer"]}}
        """.trimIndent()

    /** Resolves the one synthetic shape; no pipeline exists. */
    object Resolver : DesignResolver {
        override fun shape(
            workspaceId: String,
            reference: ObjectReference,
        ): ShapeResolution =
            if (reference.name == "FaqEntry" && reference.version == 1) {
                val pin = DesignPin("shape", "FaqEntry", 1, true, "b".repeat(DIGEST_LENGTH))
                ShapeResolution.Resolved(pin, FAQ_SHAPE.toByteArray(Charsets.UTF_8))
            } else {
                ShapeResolution.NotFound
            }

        override fun pipeline(
            workspaceId: String,
            reference: ObjectReference,
        ): PipelineResolution = PipelineResolution.NotFound
    }

    /** A source reader that counts every describe and read and answers none of them. */
    class CountingReader : SourceReader {
        val calls = AtomicInteger()

        override fun describe(request: DescribeRequest): DescribeOutcome {
            calls.incrementAndGet()
            return DescribeOutcome.ProviderUnavailable
        }

        override fun read(request: ReadRequest): ReadOutcome {
            calls.incrementAndGet()
            return ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "synthetic")
        }
    }

    fun context(
        operation: DesignOperation,
        origin: BodyOrigin,
        reader: SourceReader = CountingReader(),
    ): CompileContext =
        CompileContext(
            WORKSPACE,
            DesignKind.PAGE,
            operation,
            origin,
            DesignLimits(),
            Resolver,
            reader,
            PagesPresentations.productionDefault(null),
        )

    /** The permissive beans of the separate test assembly; a test configuration, so no normal boot scans it. */
    @TestConfiguration(proxyBeanMethods = false)
    class PermissiveAssembly {
        @Bean
        fun policyPort(): PolicyPort = PolicyPort { PolicyDecision.Approved }

        @Bean
        fun protectedSelectionPort(): ProtectedSelectionPort = ProtectedSelectionPort { SelectionDecision.Allowed }
    }

    private const val DIGEST_LENGTH = 64
}
