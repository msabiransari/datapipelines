package co.datapipelines.web.ui.pages

import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.SampleResult
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.NavigationRow
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.web.api.ApiExceptionHandler
import co.datapipelines.web.navigation.PagesTreeController
import co.datapipelines.web.ui.UiExceptionHandler
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * #1349 P-15: the five landed `page.read` reads (System tree and search, the saved-pages collection and detail, and the
 * sample) repeated at ready, held and unavailable on an enrolled deployment. Each read goes through its real controller,
 * the production advices and the real continuity over a directory witness journal: a READY workspace discloses, a HELD one
 * answers 409 page.recovery_hold, and a PENDING reservation or an unreachable witness answers 503 page.unavailable.
 * A refused read never reaches the design rows or the sample renderer and never writes the journal.
 */
class PageReadContinuityTest {
    @TempDir
    lateinit var root: Path

    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val ready = UUID.randomUUID()
    private val held = UUID.randomUUID()
    private val pending = UUID.randomUUID()
    private val page = UUID.randomUUID()
    private val hash = "a".repeat(64)
    private var reachable = true
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var mvc: MockMvc
    private val jdbc = mockk<JdbcOperations>()
    private val saved = mockk<SavedPages>()
    private val access = mockk<PrivatePageAccess>()

    @BeforeEach
    fun enroll() {
        Files.createFile(root.resolve("writer.lock"))
        history = DirectoryWitness(root, identity)
        history.provision(1L, "enrolled".toByteArray())
        peer = WorkspaceAuthority(history)
        for (workspace in listOf(ready, held, pending)) peer.join(observe(workspace))
        peer.close(observe(held))
        val joined = checkNotNull(observe(pending).markers)
        peer.reserve(observe(pending), UUID.randomUUID(), ParticipantMarkers(joined.metadata.copy(committedSequence = 1L), null))
        val continuity =
            WorkspaceContinuity(
                identity.installation,
                { scope -> check(reachable) { "witness unreachable" }.let { peer.observe(scope) } },
                { scope -> mapOf(scope.workspaceId to peer.observe(scope).markers?.metadata) },
            )
        val disclosure = PrivateDisclosure(saved, continuity)
        val documents = SampleDocuments(OrgContext.of("Dollar", "$", "01-01", "monday", "UTC"))
        mvc =
            MockMvcBuilders
                .standaloneSetup(
                    PagesTreeController(access, DesignBrowser(jdbc, true, continuity)),
                    PagesUiController(disclosure),
                    PagesSampleController(disclosure, documents),
                ).setControllerAdvice(UiExceptionHandler(), ApiExceptionHandler())
                .build()
        every { access.view(any()) } returns LensedView(ReadLens.NOTHING, ReadLens.NOTHING, pages = ReadLens.Everything)
        every { jdbc.execute(any<ConnectionCallback<Any>>()) } returns listOf(NavigationRow("home/landing", "landing", page, 1, null))
        every { saved.audience(any(), any(), any()) } returns ReadLens.Everything
        every { saved.choices(any(), any()) } returns listOf(SavedChoice(page, "home/landing", 1, DesignStatus.RELEASED, hash, true))
        every { saved.sample(any(), any(), any()) } answers {
            SampleResult.Document("<p>sample</p>".toByteArray(), 200, null, "default-src 'none'")
        }
        every { saved.verifyDisclosure(any(), any(), any()) } returns Unit
        every { saved.checkTime(any()) } returns Unit
    }

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    @Test
    fun `a ready workspace answers all five reads from the rows the pin admitted`() {
        observe(ready).state shouldBe WorkspacePrefix.State.READY
        val answers = reads(ready)
        answers.map { it.response.status } shouldBe listOf(200, 200, 200, 200, 200)
        answers[0].response.contentAsString shouldContain "home/landing"
        answers[1].response.contentAsString shouldContain "home/landing"
        answers[2].modelAndView?.model?.get("choices") shouldBe
            listOf(SavedChoice(page, "home/landing", 1, DesignStatus.RELEASED, hash, true))
        answers[4].response.contentAsString shouldBe "<p>sample</p>"
        verify(exactly = 2) { jdbc.execute(any<ConnectionCallback<Any>>()) }
        verify(exactly = 2) { saved.choices(any(), any()) }
        verify(exactly = 1) { saved.sample(any(), any(), any()) }
    }

    @Test
    fun `a held workspace refuses all five reads with 409 before any design row or sample is read`() {
        observe(held).state shouldBe WorkspacePrefix.State.HELD
        refusedWithoutRows(held, 409, PagesErrorCodes.PAGE_RECOVERY_HOLD)
    }

    @Test
    fun `a pending reservation and an unreachable witness refuse all five reads with 503`() {
        observe(pending).state shouldBe WorkspacePrefix.State.PENDING
        refusedWithoutRows(pending, 503, PagesErrorCodes.PAGE_UNAVAILABLE)
        reachable = false
        refusedWithoutRows(ready, 503, PagesErrorCodes.PAGE_UNAVAILABLE)
        reachable = true
        reads(ready).map { it.response.status } shouldBe listOf(200, 200, 200, 200, 200)
    }

    private fun refusedWithoutRows(
        workspace: UUID,
        status: Int,
        code: String,
    ) {
        clearMocks(jdbc, saved, answers = false)
        val head = history.read().head
        val answers = reads(workspace)
        answers.map { it.response.status } shouldBe listOf(status, status, status, status, status)
        for (answer in answers.take(2)) answer.response.contentAsString shouldContain "\"code\":\"$code\""
        answers[4].response.contentAsString shouldContain "<"
        verify(exactly = 0) { jdbc.execute(any<ConnectionCallback<Any>>()) }
        verify(exactly = 0) { saved.choices(any(), any()) }
        verify(exactly = 0) { saved.sample(any(), any(), any()) }
        history.read().head shouldBe head
    }

    private fun reads(workspace: UUID): List<MvcResult> {
        authenticate(workspace)
        val pages = "/pages-admin/$workspace/pages"
        return listOf(
            mvc.get("/api/system/v1/workspaces/$workspace/pages/tree").andReturn(),
            mvc.get("/api/system/v1/workspaces/$workspace/pages/tree/search") { param("q", "landing") }.andReturn(),
            mvc.get(pages).andReturn(),
            mvc.get("$pages/$page").andReturn(),
            mvc
                .get("$pages/$page/sample") {
                    param("version", "1")
                    param("hash", hash)
                }.andReturn(),
        )
    }

    private fun observe(workspace: UUID): WorkspacePrefix = peer.observe(ContinuityScope(identity.installation, workspace))

    private fun authenticate(workspace: UUID) {
        val principal =
            AuthenticatedPrincipal(
                actor,
                "reader@test.invalid",
                "Reader",
                AuthMethod.OIDC,
                workspace = WorkspaceContext(workspace, "pages"),
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }
}
