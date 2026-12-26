package co.datapipelines.web.ui

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.application.lens.LensedView
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.pipeline.NavigationFamily
import co.datapipelines.pipeline.ReadLens
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * #554, #574 — the resource browser header's admitted counts: one catalog-size read per family on
 * every call (no cache since #574), the lensed arms answered from the view, an unreadable count
 * omitted (null) and never remembered. The sources are recording lambdas, not mocks: what is asserted
 * is the reads that HAPPENED (a missing read would show as a count, an extra one as a tally).
 */
class NavCountsTest {
    private val workspace = UUID.randomUUID()
    private val reads = mutableListOf<Pair<NavigationFamily, UUID>>()
    private var failing = false

    private val values =
        mapOf(
            NavigationFamily.PIPELINES to 9,
            NavigationFamily.TEMPLATES to 27,
            NavigationFamily.DASHBOARDS to 4,
            NavigationFamily.VISUALIZATIONS to 12,
            NavigationFamily.PARAMETER_SETS to 3,
            NavigationFamily.PAGES to 17,
        )

    private val counts =
        NavCounts(
            sources =
                NavigationFamily.entries.associateWith { family ->
                    { ws: UUID ->
                        reads += family to ws
                        if (failing) error("count read failed")
                        values.getValue(family)
                    }
                },
        )

    @Test
    fun `every family's live catalog size lands on its own property`() {
        counts.forWorkspace(workspace) shouldBe NavCounts.Counts(9, 27, dashboards = 4, visualizations = 12, parameterSets = 3, pages = 17)
        reads.map { it.first }.toSet() shouldBe NavigationFamily.entries.toSet()
        reads.map { it.second }.toSet() shouldBe setOf(workspace)
    }

    @ParameterizedTest
    @EnumSource(NavigationFamily::class)
    fun `Counts of a family answers that family's property`(family: NavigationFamily) {
        NavCounts.Counts.of(values).of(family) shouldBe values.getValue(family)
        NavCounts.Counts.NONE.of(family) shouldBe null
    }

    @Test
    fun `every render reads, so a count changed between two renders is the second render's answer`() {
        val pipelines = intArrayOf(9)
        val live = NavCounts(mapOf(NavigationFamily.PIPELINES to { _: UUID -> pipelines[0] }))
        live.forWorkspace(workspace).pipelines shouldBe 9

        // #574: a create between two renders, no clock involved — the next render already counts it.
        pipelines[0] = 10
        live.forWorkspace(workspace).pipelines shouldBe 10
    }

    @Test
    fun `each render reads every family once for the workspace it names`() {
        val other = UUID.randomUUID()
        counts.forWorkspace(workspace).pipelines
        counts.forWorkspace(workspace).templates
        counts.forWorkspace(other).dashboards
        reads.count { it.second == workspace } shouldBe 2 * NavigationFamily.entries.size
        reads.count { it.second == other } shouldBe NavigationFamily.entries.size
    }

    @Test
    fun `nothing is read until a value is, and one render's every value costs one read per family`() {
        val rendered = counts.forWorkspace(workspace)
        // #574: the shell advice builds this on JSON requests too, which never read a value.
        reads shouldBe emptyList()

        rendered.pipelines shouldBe 9
        rendered.templates shouldBe 27
        rendered.of(NavigationFamily.PARAMETER_SETS) shouldBe 3
        rendered.pipelines shouldBe 9
        reads.size shouldBe NavigationFamily.entries.size
    }

    @Test
    fun `a failed read omits every live count and is not remembered`() {
        failing = true
        counts.forWorkspace(workspace) shouldBe NavCounts.Counts.NONE

        failing = false
        reads.clear()
        counts.forWorkspace(workspace).templates shouldBe 27
        reads.isEmpty() shouldBe false
    }

    @Test
    fun `no workspace and an unavailable lens both answer no count without a read`() {
        counts.forWorkspace(null) shouldBe NavCounts.Counts.NONE
        val unavailable =
            LensedView(
                ReadLens.NOTHING,
                ReadLens.NOTHING,
                unavailable = LensedView.Unavailable("https://prod.example", "connect_refused"),
            )
        counts.forWorkspace(workspace, unavailable) shouldBe NavCounts.Counts.NONE
        reads shouldBe emptyList()
    }

    @Test
    fun `a narrowed or unavailable Pages view invokes no live design count in either overload`() {
        val narrow = LensedView(ReadLens.Everything, ReadLens.Everything, pages = ReadLens.Only(setOf("q", "help/q")), shapes = null)
        val absent = LensedView(ReadLens.Everything, ReadLens.Everything, pages = null, shapes = ReadLens.Everything)
        absent.pages shouldBe ReadLens.NOTHING
        absent.unavailableFamilies shouldBe setOf("page")
        narrow.shapes shouldBe ReadLens.NOTHING
        narrow.unavailableFamilies shouldBe setOf("shape")
        counts.forWorkspace(workspace, narrow).pages shouldBe 2
        counts.forWorkspace(workspace) { narrow }.pages shouldBe 2
        counts.forWorkspace(workspace, absent).pages shouldBe null
        counts.forWorkspace(workspace) { absent }.pages shouldBe null
        val empty = LensedView(ReadLens.Everything, ReadLens.Everything, pages = ReadLens.NOTHING)
        counts.forWorkspace(workspace, empty).pages shouldBe 0
        counts.forWorkspace(workspace) { empty }.pages shouldBe 0
        reads.filter { it.first == NavigationFamily.PAGES } shouldBe emptyList()
        reads.count { it.first == NavigationFamily.PIPELINES } shouldBe 6
        counts.forWorkspace(workspace).pages shouldBe 17
        reads.count { it.first == NavigationFamily.PAGES } shouldBe 1
    }

    @Test
    fun `a narrowed arm answers the size of its admitted set over the live count`() {
        val view = LensedView(ReadLens.Only(setOf("a/x", "a/y")), ReadLens.Everything, dashboards = ReadLens.Only(emptySet()))

        counts.forWorkspace(workspace, view) shouldBe
            NavCounts.Counts(2, 27, dashboards = 0, visualizations = 12, parameterSets = 3)
    }

    @Test
    fun `a view narrowing all five families answers from the view alone`() {
        val view =
            LensedView(
                ReadLens.Only(setOf("p")),
                ReadLens.Only(setOf("t1", "t2")),
                parameterSets = ReadLens.Only(emptySet()),
                visualizations = ReadLens.Only(setOf("v")),
                dashboards = ReadLens.Only(setOf("d1", "d2", "d3")),
            )

        counts.forWorkspace(workspace, view) shouldBe NavCounts.Counts(1, 2, dashboards = 3, visualizations = 1, parameterSets = 0)
        reads shouldBe emptyList()
    }

    @Test
    fun `a narrowed arm's count survives a failed live read`() {
        failing = true
        val view = LensedView(ReadLens.Only(setOf("a/x")), ReadLens.Everything)

        counts.forWorkspace(workspace, view) shouldBe NavCounts.Counts(1, null)
    }

    @Test
    fun `a family without a source has no count`() {
        val partial = NavCounts(mapOf(NavigationFamily.PIPELINES to { _: UUID -> 5 }))

        partial.forWorkspace(workspace) shouldBe NavCounts.Counts(5, null)
    }

    // ---- #1190: the lens itself is asked on the first read

    @Test
    fun `a deferred lens is not asked until a value is read, then once for every value of the render`() {
        var asked = 0
        val rendered =
            counts.forWorkspace(workspace) {
                asked++
                LensedView(ReadLens.Only(setOf("a/x", "a/y")), ReadLens.Everything, dashboards = ReadLens.Only(emptySet()))
            }
        // A redirecting handler renders no view: neither the lens nor a count source is asked.
        asked shouldBe 0
        reads shouldBe emptyList()

        rendered.pipelines shouldBe 2
        rendered.templates shouldBe 27
        rendered.dashboards shouldBe 0
        rendered.parameterSets shouldBe 3
        asked shouldBe 1
        reads.map { it.first }.toSet() shouldBe
            setOf(NavigationFamily.TEMPLATES, NavigationFamily.VISUALIZATIONS, NavigationFamily.PARAMETER_SETS)
    }

    @Test
    fun `a deferred lens answers what the same view answers when handed over at once`() {
        val narrowedAll =
            LensedView(
                ReadLens.Only(setOf("p")),
                ReadLens.Only(setOf("t1", "t2")),
                parameterSets = ReadLens.Only(emptySet()),
                visualizations = ReadLens.Only(setOf("v")),
                dashboards = ReadLens.Only(setOf("d1", "d2", "d3")),
            )
        val unavailable =
            LensedView(
                ReadLens.NOTHING,
                ReadLens.NOTHING,
                unavailable = LensedView.Unavailable("https://prod.example", "connect_refused"),
            )

        counts.forWorkspace(workspace) { narrowedAll } shouldBe
            NavCounts.Counts(1, 2, dashboards = 3, visualizations = 1, parameterSets = 0)
        counts.forWorkspace(workspace) { unavailable } shouldBe NavCounts.Counts.NONE
        reads shouldBe emptyList()
        counts.forWorkspace(workspace) { LensedView.EVERYTHING } shouldBe counts.forWorkspace(workspace, LensedView.EVERYTHING)
    }

    @Test
    fun `no workspace asks no deferred lens`() {
        var asked = 0
        counts.forWorkspace(null) {
            asked++
            LensedView.EVERYTHING
        } shouldBe NavCounts.Counts.NONE
        asked shouldBe 0
        reads shouldBe emptyList()
    }

    /** R5 — a lens that throws in the middle of the layout omits every count; it never breaks the page. */
    @Test
    fun `a deferred lens that throws omits every count, logs one WARN and is not remembered`() {
        var failingLens = true
        val lens = {
            if (failingLens) error("target answer for secret-host") else LensedView.EVERYTHING
        }

        lateinit var rendered: NavCounts.Counts
        val logged =
            capturingLogEvents(LoggerFactory.getLogger(NavCounts::class.java) as Logger) {
                rendered = counts.forWorkspace(workspace, lens)
                rendered.pipelines shouldBe null
                rendered.templates shouldBe null
            }

        rendered shouldBe NavCounts.Counts.NONE
        reads shouldBe emptyList()
        logged shouldHaveSize 1
        logged.single().level shouldBe Level.WARN
        logged.single().formattedMessage shouldContain workspace.toString()
        logged.single().formattedMessage shouldContain IllegalStateException::class.java.name
        logged.single().formattedMessage shouldNotContain "secret-host"

        failingLens = false
        counts.forWorkspace(workspace, lens).templates shouldBe 27
    }
}
