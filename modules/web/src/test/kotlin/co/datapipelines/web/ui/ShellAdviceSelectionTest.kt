package co.datapipelines.web.ui

import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.pipeline.NavigationFamily
import co.datapipelines.pipeline.ReadLens
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.ControllerAdviceBean
import org.springframework.web.servlet.View
import org.springframework.web.servlet.ViewResolver
import org.springframework.web.servlet.view.RedirectView
import java.util.Locale
import java.util.UUID

/**
 * #652 — the runtime half of the shell partition (the source half lives in
 * [ShellPageGuardTest]): the four shell advices are selected by
 * `assignableTypes = [ShellPage::class]`, so
 *
 * 1. every advice's [ControllerAdviceBean] applies to a `ShellPage` controller and to NO
 *    `@RestController` (the exact regression #652 fixed: `annotations = [Controller::class]`
 *    matched REST through its meta-annotation);
 * 2. through the advice pipeline, a JSON handler pays none of the shell reads
 *    (`UserRepository.findById`, `WorkspaceService.listOwn`) and a shell page pays them —
 *    pinned through standalone MockMvc, the same mechanism
 *    `RequestMappedHandlerAdapter` runs in production for `@ModelAttribute` advices.
 *
 * 3. #1190 — the promoter lens behind `navCounts` is asked when a VIEW first reads a count: a
 *    redirecting shell POST (no view rendered) asks it zero times, a view reading two counts
 *    asks it exactly once and shows the admitted names' sizes, and an unavailable or failing
 *    lens renders the view with no count and no error.
 *
 * Falsified at birth (F1): reverting ONE advice's selector to
 * `annotations = [Controller::class]` turns the applicability arm (and the JSON-cost arm,
 * once re-registered) red. #1190: putting the eager `lens.viewFor(principal)` back into
 * `AppShellAdvice.navCounts` turns the redirect arm red on its lens counter.
 */
class ShellAdviceSelectionTest {
    @BeforeEach
    fun authenticate() {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "a@b.c",
                "A",
                AuthMethod.OIDC,
                workspace = null,
            )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    @AfterEach
    fun clearPrincipal() {
        SecurityContextHolder.clearContext()
    }

    /** Arm (a): the selector, as Spring itself resolves it — the authoritative applicability answer. */
    @Test
    fun `the four advices apply to ShellPage controllers and to no REST controller`() {
        val advices = registeredAdvices()
        val violations = mutableListOf<String>()
        if (advices.size != 4) {
            violations += "expected the four shell advices, Spring reported ${advices.size}: " +
                advices.joinToString { it.beanType?.simpleName ?: "?" }
        }
        for (advice in advices) {
            if (advice.isApplicableToBeanType(RestStubController::class.java)) {
                violations += "${advice.beanType?.simpleName} applies to a @RestController — its selector left the ShellPage partition"
            }
            if (!advice.isApplicableToBeanType(PageStubController::class.java)) {
                violations += "${advice.beanType?.simpleName} does not apply to a ShellPage controller"
            }
        }
        violations.shouldBeEmpty()
    }

    /** Arm (b): through the pipeline, JSON pays zero shell reads; a shell page pays exactly one. */
    @Test
    fun `a JSON handler pays no shell read, a shell page pays exactly one`() {
        val userRepository = mockk<UserRepository>()
        val workspaceService = mockk<WorkspaceService>()
        val userReads = mutableListOf<UUID>()
        val workspaceLists = mutableListOf<AuthenticatedPrincipal>()
        every { userRepository.findById(capture(userReads)) } returns mockk(relaxed = true)
        every { workspaceService.listOwn(capture(workspaceLists)) } returns emptyList()

        val advices = shellAdvices(userRepository, workspaceService)
        mockMvcFor(RestStubController(), advices)
            .perform(get(REST_STUB_PATH))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
        withClue(
            "the shell advices (${advices.joinToString { it::class.simpleName!! }}) ran for a JSON handler: " +
                "a REST request paid ${userReads.size} users read(s) and ${workspaceLists.size} workspace list(s)",
        ) {
            userReads.shouldBeEmpty()
            workspaceLists.shouldBeEmpty()
        }

        mockMvcFor(PageStubController(), advices)
            .perform(get(PAGE_STUB_PATH))
            .andExpect(status().isOk)
        userReads.shouldHaveSize(1)
        workspaceLists.shouldHaveSize(1)
    }

    /** Arm (c), #1190: a redirect asks no lens; a view's two count reads ask it once, for the admitted sizes. */
    @Test
    fun `a redirecting shell POST asks no lens, a view reading two counts asks it once`() {
        authenticateLensed()
        val lens = CountingLens { ADMITTED }
        val mvc = viewMockMvc(lens)

        mvc
            .perform(post(LENS_REDIRECT_PATH))
            .andExpect(status().is3xxRedirection)
            .andExpect(redirectedUrl(LENS_VIEW_PATH))
        // The lens counter, never the Counts value: comparing, hashing or printing it would force the read.
        withClue("a redirecting shell POST renders no view, so it must ask the promoter lens zero times") {
            lens.calls shouldBe 0
        }

        mvc
            .perform(get(LENS_VIEW_PATH))
            .andExpect(status().isOk)
            .andExpect(content().string("pipelines=2;templates=1"))
        withClue("one render reading two counts asks the lens once") { lens.calls shouldBe 1 }
    }

    /** Arm (d), #1190 R5: an unavailable lens, and one that throws mid-render, show no count and break nothing. */
    @Test
    fun `an unavailable or failing lens renders the view with no count`() {
        authenticateLensed()
        val unavailable =
            CountingLens {
                LensedView(
                    ReadLens.NOTHING,
                    ReadLens.NOTHING,
                    unavailable = LensedView.Unavailable("https://prod.example", "connect_refused"),
                )
            }
        val failing = CountingLens { error("target unreachable") }

        for (lens in listOf(unavailable, failing)) {
            viewMockMvc(lens)
                .perform(get(LENS_VIEW_PATH))
                .andExpect(status().isOk)
                .andExpect(content().string("pipelines=-;templates=-"))
            lens.calls shouldBe 1
        }
    }

    /** A promoter with a workspace — the principal the lens narrows (`isLensed`). */
    private fun authenticateLensed() {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "p@b.c",
                "P",
                AuthMethod.OIDC,
                workspace = WorkspaceContext(UUID.randomUUID(), "acme", WorkspaceRole.PROMOTER),
            )
        check(principal.isLensed) { "the arm needs a lensed principal" }
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    /**
     * The lens stub controller behind the four advices, with live counts LARGER than any admitted set (9, 27), so a
     * header that showed the live count instead of the admitted size would read differently.
     */
    private fun viewMockMvc(lens: CountingLens): MockMvc {
        val userRepository = mockk<UserRepository>()
        val workspaceService = mockk<WorkspaceService>()
        every { userRepository.findById(any()) } returns mockk(relaxed = true)
        every { workspaceService.listOwn(any()) } returns emptyList()
        val live: Map<NavigationFamily, (UUID) -> Int> =
            mapOf(NavigationFamily.PIPELINES to { _ -> LIVE_PIPELINES }, NavigationFamily.TEMPLATES to { _ -> LIVE_TEMPLATES })
        val navCounts = NavCounts(live)
        return MockMvcBuilders
            .standaloneSetup(LensStubController())
            .setControllerAdvice(*shellAdvices(userRepository, workspaceService, navCounts, lens))
            .setViewResolvers(CountsViewResolver)
            .build()
    }

    private fun shellAdvices(
        userRepository: UserRepository,
        workspaceService: WorkspaceService,
        navCounts: NavCounts = NavCounts(emptyMap()),
        lens: PromoterLens =
            PromoterLens {
                LensedView(
                    pipelines = ReadLens.Everything,
                    templates = ReadLens.Everything,
                    parameterSets = ReadLens.Everything,
                    visualizations = ReadLens.Everything,
                    dashboards = ReadLens.Everything,
                )
            },
    ): Array<Any> =
        arrayOf(
            AppShellAdvice(
                userRepository,
                navCounts,
                lens,
            ),
            UiWorkspaceAdvice(workspaceService, mockk(relaxed = true)),
            ReleaseFlashAdvice(mockk(relaxed = true)),
            SiteOriginAdvice(),
        )

    /** The four advices as Spring sees them, over a real bean factory. */
    private fun registeredAdvices(): List<ControllerAdviceBean> {
        val userRepository = mockk<UserRepository>()
        val workspaceService = mockk<WorkspaceService>()
        every { userRepository.findById(any()) } returns mockk(relaxed = true)
        every { workspaceService.listOwn(any()) } returns emptyList()
        val context = AnnotationConfigApplicationContext()
        shellAdvices(userRepository, workspaceService).forEachIndexed { index, advice ->
            context.beanFactory.registerSingleton("shellAdvice$index", advice)
        }
        context.refresh()
        return ControllerAdviceBean.findAnnotatedBeans(context)
    }

    private fun mockMvcFor(
        controller: Any,
        advices: Array<Any>,
    ): MockMvc =
        MockMvcBuilders
            .standaloneSetup(controller)
            .setControllerAdvice(*advices)
            .build()

    @RestController
    class RestStubController {
        @GetMapping(REST_STUB_PATH)
        fun restJson(): Map<String, String> = mapOf("ok" to "true")
    }

    @Controller
    class PageStubController : ShellPage {
        @GetMapping(PAGE_STUB_PATH)
        @ResponseBody
        @Suppress("FunctionOnlyReturningConstant") // the body is irrelevant — the request's ADVICE reads are the assertion
        fun page(): String = "page"
    }

    /** A lens that counts how many times it was asked. */
    private class CountingLens(
        private val answer: () -> LensedView,
    ) : PromoterLens {
        var calls = 0
            private set

        override fun viewFor(principal: AuthenticatedPrincipal): LensedView {
            calls++
            return answer()
        }
    }

    /** #1190 — a shell controller with a redirecting POST (renders no view) and a GET rendering [COUNTS_VIEW]. */
    @Controller
    class LensStubController : ShellPage {
        @PostMapping(LENS_REDIRECT_PATH)
        fun press(): String = "redirect:$LENS_VIEW_PATH"

        @GetMapping(LENS_VIEW_PATH)
        fun page(): String = COUNTS_VIEW
    }

    /** Resolves [COUNTS_VIEW] to a view that reads TWO count properties, and `redirect:` names as the shell's resolver does. */
    private object CountsViewResolver : ViewResolver {
        override fun resolveViewName(
            viewName: String,
            locale: Locale,
        ): View? =
            when {
                viewName.startsWith(REDIRECT_PREFIX) -> RedirectView(viewName.removePrefix(REDIRECT_PREFIX))
                viewName == COUNTS_VIEW -> CountsView
                else -> null
            }
    }

    /** The layout's use of the attribute, cut to two reads: an omitted count prints `-`, never a zero. */
    private object CountsView : View {
        override fun getContentType(): String = MediaType.TEXT_PLAIN_VALUE

        override fun render(
            model: Map<String, *>?,
            request: HttpServletRequest,
            response: HttpServletResponse,
        ) {
            val counts = model?.get("navCounts") as NavCounts.Counts
            response.contentType = MediaType.TEXT_PLAIN_VALUE
            response.writer.write("pipelines=${counts.pipelines ?: "-"};templates=${counts.templates ?: "-"}")
        }
    }

    companion object {
        private const val REST_STUB_PATH = "/shell-guard/rest"
        private const val PAGE_STUB_PATH = "/shell-guard/page"
        private const val LENS_REDIRECT_PATH = "/shell-guard/lens/press"
        private const val LENS_VIEW_PATH = "/shell-guard/lens/page"
        private const val COUNTS_VIEW = "shell-guard/counts"
        private const val REDIRECT_PREFIX = "redirect:"
        private const val LIVE_PIPELINES = 9
        private const val LIVE_TEMPLATES = 27

        /** Two narrowed arms (2 and 1 admitted names); the other three admit everything and have no live source here. */
        private val ADMITTED =
            LensedView(
                pipelines = ReadLens.Only(setOf("a/x", "a/y")),
                templates = ReadLens.Only(setOf("t")),
                parameterSets = ReadLens.Everything,
                visualizations = ReadLens.Everything,
                dashboards = ReadLens.Everything,
            )
    }
}
