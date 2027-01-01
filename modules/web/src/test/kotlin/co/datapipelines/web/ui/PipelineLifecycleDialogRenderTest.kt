package co.datapipelines.web.ui

import co.datapipelines.pipeline.PageBlockers
import co.datapipelines.pipeline.PageVersionPin
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.SiteGrantPin
import co.datapipelines.web.ui.ReleaseDialogFixtures.blocking
import co.datapipelines.web.ui.ReleaseDialogFixtures.draft
import co.datapipelines.web.ui.ReleaseDialogFixtures.plan
import co.datapipelines.web.ui.ReleaseDialogFixtures.released
import co.datapipelines.web.ui.ReleaseDialogFixtures.root
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.time.Instant
import java.util.UUID

/**
 * The lifecycle DIALOGS' render contract (ui-screens §4.3d, 102) — Thymeleaf, no Spring
 * context, the DatasourceDetailRenderTest harness shape.
 *
 * The one rule this file pins, per dialog × per branch: **a refused branch renders NO
 * button** (the 094 §B discipline — a refusal cannot be clicked past), the allowed branch
 * renders exactly one, and the two irreversible dialogs carry the typed confirm (§5.1:
 * the field, the expectation, and a button that starts DISABLED).
 */
@Suppress("LargeClass") // one dialog family: every verb's render, its blockers (#786 B.4 adds APIs and schedules)
class PipelineLifecycleDialogRenderTest {
    @Test
    fun `release - a clean draft offers the button and states the lock`() {
        val html = renderRelease(plan = plan(ROOT, released("template", "demo/x.sql", 3)))

        html shouldContain "Release v3?"
        html shouldContain "the current version and locks it."
        html shouldContain ">Release v3</button>"
        // #876 §F.2: the shared plan sits in the form — the RELEASED pin is a chip row, the tree_hash rides beside it.
        html shouldContain "data-release-plan"
        html shouldContain "data-release-row=\"released\" data-node-id=\"n-template-demo-x.sql-3\""
        html shouldContain "name=\"tree_hash\" value=\"${ReleaseDialogFixtures.TREE_HASH}\""
        html shouldContain "data-release-submittable=\"true\""
    }

    @Test
    fun `release - 876 - a DRAFT dependency is its own checked include_dependencies row, and the button IS rendered`() {
        val html =
            renderRelease(
                plan =
                    plan(
                        ROOT,
                        draft("template", "demo/x.sql", 2, note = ", also pinned by 1 other draft pipeline"),
                        released("template", "demo/y.sql", 1),
                    ),
            )

        // The box: checked by default, posting the plan node's id as include_dependencies (the 142 flag is gone).
        html shouldNotContain "releasePinnedTemplates"
        html shouldContain "name=\"include_dependencies\" value=\"n-template-demo-x.sql-2\" checked required data-consent-input"
        // The family's remark rides the row: the other draft pipelines pinning the template.
        html shouldContain ", also pinned by 1 other draft pipeline<"
        // Both wordings are in the markup — the CSS shows the one the box selects.
        html shouldContain "released with it"
        html shouldContain "release it first"
        html shouldContain "data-release-row=\"released\" data-node-id=\"n-template-demo-y.sql-1\""
        // And the submit exists, consent-gated.
        html shouldContain "data-verb=\"pipeline-release-confirm\" data-consent-submit"
    }

    @Test
    fun `release - 876 - every DRAFT dependency is one row and only a shared one carries the remark`() {
        val html =
            renderRelease(
                plan =
                    plan(
                        ROOT,
                        draft("template", "demo/x.sql", 2),
                        draft("template", "demo/z.sql", 4, note = ", also pinned by 3 other draft pipelines"),
                    ),
            )

        Regex("name=\"include_dependencies\"").findAll(html).count() shouldBe 2
        html shouldContain ", also pinned by 3 other draft pipelines<"
        Regex("data-release-note").findAll(html).count() shouldBe 1
    }

    @Test
    fun `release - 876 - a DRAFT dependency beside a MISSING one is blocking - the submit is rendered DISABLED and no check runs`() {
        val html =
            renderRelease(
                plan = plan(ROOT, draft("template", "demo/x.sql", 2), blocking("template", "gone/missing.sql", 9)),
                hasChecks = true,
            )

        html shouldContain "data-release-row=\"blocking\""
        html shouldContain "MISSING"
        html shouldContain "blocks the release"
        html shouldContain "data-release-submittable=\"false\""
        html shouldContain "data-release-blocked"
        html shouldNotContain "data-verb=\"pipeline-release-confirm\""
        html shouldContain "<button type=\"submit\" disabled data-release-pending"
        html shouldNotContain "data-consent-submit"
        // The checks would answer an enabled footer: they do not run under a blocked plan.
        html shouldNotContain "checks/run"
    }

    /**
     * 7e (transform-nodes design §8.2) — a pinned version that cites a RETIRED learned fact is a
     * WARNING row above the confirm, never a refusal: the row names the pin, the retired fact
     * and its successor, and the Release button is still rendered and enabled. The falsification
     * (handback F-3's twin here) moves the pin into the blocking branch and this case goes red at
     * the button.
     */
    @Test
    fun `release - 7e - a needs_review pin is a warning row above an ENABLED confirm`() {
        val retired = co.datapipelines.pipeline.RetiredFactCitation("fact-old", "superseded", "fact-new")
        val html =
            renderRelease(
                pins =
                    listOf(
                        pin("demo/rainy.jsonata@2", PipelineVersionStatus.RELEASED, retiredFacts = listOf(retired)),
                        pin("demo/x.sql@3", PipelineVersionStatus.RELEASED),
                    ),
                plan = plan(ROOT, released("template", "demo/rainy.jsonata", 2), released("template", "demo/x.sql", 3)),
            )

        html shouldContain "data-release-needs-review"
        html shouldContain "data-needs-review-pin=\"demo/rainy.jsonata@2\""
        html shouldContain "cites a retired fact: fact-old — superseded by fact-new"
        html shouldContain "Releasing is not blocked."
        // One row per needs-review pin: the clean pin carries none.
        html shouldNotContain "data-needs-review-pin=\"demo/x.sql@3\""
        // The confirm is untouched: rendered, and not disabled.
        html shouldContain "data-verb=\"pipeline-release-confirm\""
        html shouldContain ">Release v3</button>"
        val confirm = Regex("<button[^>]*data-verb=\"pipeline-release-confirm\"[^>]*>").find(html)!!.value
        // The standalone `disabled` attribute (hx-disabled-elt is htmx's in-flight guard, not a state).
        Regex("\\sdisabled[\\s>]").containsMatchIn(confirm) shouldBe false
    }

    @Test
    fun `release - 7e - a plain retirement names its reason, and a clean draft renders no warning block`() {
        val plain = co.datapipelines.pipeline.RetiredFactCitation("fact-old", "no longer our policy", null)
        renderRelease(
            pins = listOf(pin("demo/rainy.jsonata@2", PipelineVersionStatus.RELEASED, retiredFacts = listOf(plain))),
        ) shouldContain
            "cites a retired fact: fact-old (retired: no longer our policy)"
        renderRelease(pins = listOf(pin("demo/x.sql@3", PipelineVersionStatus.RELEASED))) shouldNotContain "data-release-needs-review"
    }

    @Test
    fun `release - a MISSING template dependency refuses the same way`() {
        val html = renderRelease(plan = plan(ROOT, blocking("template", "gone/missing.sql", 9)))

        html shouldContain "MISSING"
        html shouldContain "blocks the release"
        html shouldNotContain "data-verb=\"pipeline-release-confirm\""
    }

    @Test
    fun `release - 876 - an unavailable datasource prerequisite is a text row that disables the submit`() {
        val html =
            renderRelease(
                plan =
                    plan(
                        ROOT,
                        released("template", "ops/q", 1),
                        prerequisites = listOf(ReleaseDialogModel.PrerequisiteRow("gone", available = false, readonly = null)),
                    ),
            )

        html shouldContain "data-release-prerequisite"
        html shouldContain "data-status=\"unavailable\""
        html shouldContain "Datasource gone is not available"
        // A prerequisite is never an input.
        html shouldNotContain "name=\"include_dependencies\""
        html shouldContain "data-release-submittable=\"false\""
        html shouldNotContain "data-verb=\"pipeline-release-confirm\""
    }

    @Test
    fun `release - no draft opens the dialog and says so, with no button`() {
        val html =
            render("partials/pipeline-lifecycle-release") {
                setVariable("dlg", releaseDialog(pins = emptyList()).copy(refusal = refusal("pipeline.version.not_draft")))
                setVariable("from", "editor")
            }

        html shouldContain "no draft"
        html shouldNotContain "<button type=\"submit\""
    }

    @Test
    fun `release - a draft WITHOUT checks keeps the pre-140 shape - no run, the submit enabled`() {
        val html = renderRelease(pins = emptyList())

        html shouldContain "No checks on this version."
        html shouldContain ">Release v3</button>"
        html shouldNotContain "checks/run"
        html shouldNotContain "hx-trigger=\"load\""
        // The enabled submit carries no disabled attribute (hx-disabled-elt is htmx's own).
        html shouldNotContain "type=\"submit\" disabled"
    }

    @Test
    fun `release - a draft WITH checks fires the run as the dialog opens and the submit starts disabled`() {
        val html =
            render("partials/pipeline-lifecycle-release") {
                setVariable("dlg", releaseDialog(pins = emptyList(), hasChecks = true))
                setVariable("rd", plan(ROOT))
                setVariable("from", "editor")
            }

        // The run rides the dialog's own checks POST, asking for the release footer OOB.
        html shouldContain "hx-post=\"/partials/pipelines/$LEAF_ID/versions/3/checks/run?footer=release\""
        html shouldContain "hx-trigger=\"load\""
        html shouldContain "id=\"plc-dialog-checks\""
        // The footer placeholder exists for the OOB swap, and the submit in it is withheld
        // until the run's own fragment answers (§4.3d: never clickable past a pending run).
        html shouldContain "id=\"plc-release-footer\""
        html shouldContain "disabled"
        html shouldNotContain "data-verb=\"pipeline-release-confirm\""
    }

    @Test
    fun `876 R2 - the pending-checks placeholder is outside the consent evaluator - no gate attribute, disabled, for a submittable plan`() {
        val html = renderRelease(plan = plan(ROOT), hasChecks = true)

        val footer = html.substringAfter("id=\"plc-release-footer\"").substringBefore("</div>")
        val buttons = Regex("<button[^>]*>").findAll(footer).map { it.value }.toList()
        // ONE button, the placeholder: lifecycle-dialog.js's evaluateReleaseGates acts on data-consent-submit and
        // data-min-chars-submit only, so a ticked plan checkbox cannot enable it before the checks footer replaces it.
        buttons.size shouldBe 1
        buttons.single() shouldContain "data-release-pending"
        buttons.single() shouldContain "disabled"
        buttons.single() shouldNotContain "data-consent-submit"
        buttons.single() shouldNotContain "data-min-chars-submit"
    }

    @Test
    fun `876 R3 - a DRAFT pipeline dependency row offers its own collapsed check override, paired node and reason`() {
        val child = draft("pipeline", "sales/daily", 5)
        val html = renderRelease(plan = plan(ROOT, child, draft("template", "sales/query", 2), released("pipeline", "sales/old", 1)))

        val overrides = Regex("<details[^>]*data-release-override[^>]*>").findAll(html).toList()
        overrides.size shouldBe 1
        overrides.single().value shouldContain "data-node-id=\"${child.nodeId}\""
        Regex("<input type=\"hidden\" name=\"check_override_node\" value=\"([^\"]+)\">")
            .findAll(html)
            .map { it.groupValues[1] }
            .toList() shouldBe listOf(child.nodeId)
        Regex("<textarea name=\"check_override_reason\"[^>]*minlength=\"10\"").findAll(html).count() shouldBe 1
        // The root's own override field is the checks footer's (overrideChecksReason), never a plan row's.
        html shouldNotContain "name=\"overrideChecksReason\""
    }

    @Test
    fun `876 R3 - the per-row override renders only for a role shown the root's override - a promoter sees none`() {
        val html =
            render("partials/pipeline-lifecycle-release") {
                withRoles(canRead = true, canExecute = false, canAuthor = false, canPromote = true, roleLabel = "promoter")
                setVariable("dlg", releaseDialog(pins = emptyList()))
                setVariable("rd", plan(ROOT, draft("pipeline", "sales/daily", 5)))
                setVariable("from", "editor")
            }

        html shouldNotContain "data-release-override"
        html shouldNotContain "check_override_node"
        html shouldNotContain "check_override_reason"
    }

    @Test
    fun `purge - the button names the version and its runs, and starts disabled behind the typed confirm`() {
        val html =
            render("partials/pipeline-lifecycle-purge") {
                setVariable("dlg", purgeDialog(runCount = 3))
                setVariable("from", "editor")
            }

        html shouldContain "Purge v4?"
        html shouldContain "Purge v4 and 3 runs"
        html shouldContain "cannot be undone"
        html shouldContain "data-confirm-input"
        html shouldContain "data-confirm-expect=\"v4\""
        html shouldContain "data-typed-confirm"
        html shouldContain "disabled"
    }

    @Test
    fun `462 purge lists escaped parent and dashboard names and withholds destructive form`() {
        val html =
            render("partials/pipeline-lifecycle-purge") {
                setVariable(
                    "dlg",
                    purgeDialog(runCount = 3).copy(
                        pinnerPipelines = listOf(PipelineLifecycleDialogModel.PinnerView("test/<parent>", 2, "<child>")),
                        pinnerDashboards =
                            listOf(
                                co.datapipelines.pipeline.DashboardPin(
                                    "test/<board>",
                                    3,
                                    co.datapipelines.pipeline.PipelineVersionStatus.DRAFT,
                                ),
                            ),
                    ),
                )
                setVariable("from", "editor")
            }
        html shouldContain "cannot be purged"
        html shouldContain "test/&lt;parent&gt;"
        html shouldContain "test/&lt;board&gt;"
        html shouldContain "v2 · node &lt;child&gt;"
        html shouldContain "v3 · dashboard · DRAFT"
        html shouldNotContain "<form"
        html shouldNotContain "data-typed-confirm"
    }

    @Test
    fun `purge - zero runs drops the plural, not the warning`() {
        val html =
            render("partials/pipeline-lifecycle-purge") {
                setVariable("dlg", purgeDialog(runCount = 0))
                setVariable("from", "editor")
            }

        html shouldContain "Purge v4</button>"
        html shouldContain "cannot be undone"
        html shouldNotContain "0 runs"
    }

    @Test
    fun `discard - the current version states the fallback, and the button is reversible prose`() {
        val html = renderDiscard(fallback = "v1 becomes current.")

        html shouldContain "Discard v2?"
        html shouldContain "is current"
        html shouldContain "v1 becomes current."
        html shouldContain "Restore brings it back"
        html shouldContain ">Discard v2</button>"
    }

    @Test
    fun `discard - the null fallback names the 503 the endpoints will answer`() {
        val html =
            renderDiscard(fallback = "nothing eligible remains — the pipeline will have no current version, and its endpoints answer 503.")

        html shouldContain "endpoints answer 503"
        html shouldContain ">Discard v2</button>"
    }

    @Test
    fun `discard - a pinned version lists the pinners and renders NO button`() {
        val html =
            render("partials/pipeline-lifecycle-discard") {
                setVariable(
                    "dlg",
                    discardDialog().copy(
                        pinnerPipelines =
                            listOf(
                                PipelineLifecycleDialogModel.PinnerView("nyc/rollup", 3, "extract"),
                            ),
                    ),
                )
                setVariable("from", "editor")
            }

        html shouldContain "nyc/rollup"
        html shouldContain "v3 · node extract"
        html shouldContain "cannot be discarded"
        html shouldNotContain "<button type=\"submit\""
    }

    /** #786 B.4 — a live API version or schedule that runs the version is a blocker: listed by name, and NO button. */
    @Test
    fun `discard - a pinning API version and schedule are listed as blockers and render NO button`() {
        val html =
            render("partials/pipeline-lifecycle-discard") {
                setVariable(
                    "dlg",
                    discardDialog().copy(
                        pinnerApiVersions =
                            listOf(
                                co.datapipelines.pipeline.EndpointVersionPin(
                                    "/nyc/v1/<rides>",
                                    3,
                                    co.datapipelines.pipeline.PipelineVersionStatus.DRAFT,
                                    2,
                                ),
                            ),
                        pinnerSchedules = listOf(co.datapipelines.pipeline.SchedulePin("reports/<nightly>", 2)),
                    ),
                )
                setVariable("from", "editor")
            }

        html shouldContain "cannot be discarded"
        html shouldContain "data-discard-pinner-api-version"
        html shouldContain "/nyc/v1/&lt;rides&gt;"
        html shouldContain "v3 · API version · DRAFT"
        html shouldContain "data-discard-pinner-schedule"
        html shouldContain "reports/&lt;nightly&gt;"
        html shouldNotContain "<rides>"
        html shouldNotContain "<button type=\"submit\""
    }

    /** #786 B.4 — the purge twin: a pinning API version or schedule leaves no destructive form. */
    @Test
    fun `purge - a pinning API version and schedule are listed as blockers and render NO form`() {
        val html =
            render("partials/pipeline-lifecycle-purge") {
                setVariable(
                    "dlg",
                    purgeDialog(runCount = 2).copy(
                        pinnerApiVersions =
                            listOf(
                                co.datapipelines.pipeline.EndpointVersionPin(
                                    "/nyc/v1/rides",
                                    1,
                                    co.datapipelines.pipeline.PipelineVersionStatus.RELEASED,
                                    4,
                                ),
                            ),
                        pinnerSchedules = listOf(co.datapipelines.pipeline.SchedulePin("reports/nightly", 4)),
                    ),
                )
                setVariable("from", "editor")
            }

        html shouldContain "cannot be purged"
        html shouldContain "data-purge-pinner-api-version"
        html shouldContain "v1 · API version · RELEASED"
        html shouldContain "data-purge-pinner-schedule"
        html shouldNotContain "<form"
    }

    @Test
    fun `discard - a non-current version says the pointer does not move`() {
        val html = renderDiscard(isCurrent = false, fallback = null)

        html shouldContain "not the current version"
        html shouldContain ">Discard v2</button>"
    }

    /**
     * #273 — the schedules that run the pipeline render as evidence above the confirm: one
     * row per schedule, the name through `th:text`, the Usage tab's condition badge and the
     * stored next occurrence. #786 B.4 changed the note: a schedule that runs THIS version is a blocker now, so the
     * evidence a confirmable dialog lists is the schedules following a current version the discard leaves in place —
     * the reachable shape is a NON-current target.
     */
    @Test
    fun `discard - the schedules that run the pipeline render above the confirm with name, state and next run`() {
        val html =
            render("partials/pipeline-lifecycle-discard") {
                setVariable(
                    "dlg",
                    discardDialog().copy(
                        isCurrent = false,
                        fallback = null,
                        schedules =
                            listOf(
                                PipelineLifecycleDialogModel.ScheduleEvidence(
                                    UUID.randomUUID(),
                                    "reports/nightly",
                                    "enabled",
                                    "2026-10-01 03:00 UTC",
                                ),
                                PipelineLifecycleDialogModel.ScheduleEvidence(
                                    UUID.randomUUID(),
                                    "reports/backfill",
                                    "paused",
                                    null,
                                ),
                            ),
                    ),
                )
                setVariable("from", "editor")
            }

        html shouldContain "data-discard-schedules"
        html shouldContain "Schedules that run this pipeline"
        html shouldContain "each runs another version of it"
        html shouldNotContain "blocks (the pointer is gone)"
        html shouldContain ">reports/nightly</span>"
        html shouldContain ">enabled</span>"
        html shouldContain ">2026-10-01 03:00 UTC</span>"
        html shouldContain ">reports/backfill</span>"
        html shouldContain ">paused</span>"
        // No next run, no label: the paused row carries no "next run" text at all — the badge
        // is the explanation, and a dangling label would read as a rendering bug. (The note's
        // prose also says "next run", so the count is of the label form specifically.)
        Regex("next run <span>").findAll(html).count() shouldBe 1
        html shouldContain ">Discard v2</button>"
    }

    @Test
    fun `discard - no schedules renders no schedules section`() {
        val html = renderDiscard()

        html shouldNotContain "data-discard-schedules"
        html shouldContain ">Discard v2</button>"
    }

    /**
     * #273's roles cell — the template contract for a PROMOTER's booleans (the render-level
     * half of the guard; the reachable browser walk is DiscardDialogSchedulesBrowserTest's).
     * The schedules evidence is a READ inside the dialog: it renders for whoever the dialog
     * renders for, the lens riding the read itself (the model test and the browser suite pin
     * that). What is pinned here: the evidence is present for a promoter's booleans, and the
     * one verb — the confirm — is not, because a promoter discards nothing. (This arm lives in
     * the dialog's render test rather than RoleVisibilityRenderTest because that class sits at
     * detekt's LargeClass ceiling; the role question it answers is the same one.)
     */
    @Test
    fun `discard - a promoter's booleans render the schedules evidence and no confirm`() {
        val html =
            render("partials/pipeline-lifecycle-discard") {
                setVariable(
                    "dlg",
                    discardDialog().copy(
                        schedules =
                            listOf(
                                PipelineLifecycleDialogModel.ScheduleEvidence(
                                    UUID.randomUUID(),
                                    "reports/nightly",
                                    "enabled",
                                    "2026-10-01 03:00 UTC",
                                ),
                            ),
                    ),
                )
                setVariable("from", "editor")
                withRoles(canRead = true, canExecute = false, canAuthor = false, canPromote = true, roleLabel = "promoter")
            }

        html shouldContain "data-discard-schedules"
        html shouldContain ">reports/nightly</span>"
        html shouldNotContain "data-verb=\"pipeline-discard-confirm\""
    }

    @Test
    fun `restore - states the pointer outcome both ways`() {
        val moves =
            render("partials/pipeline-lifecycle-restore") {
                setVariable("dlg", restoreDialog(movesPointer = true))
                setVariable("from", "editor")
            }
        moves shouldContain "v2 becomes current."

        val stays =
            render("partials/pipeline-lifecycle-restore") {
                setVariable("dlg", restoreDialog(movesPointer = false))
                setVariable("from", "editor")
            }
        stays shouldContain "The pointer stays at v3."
    }

    @Test
    fun `purge entity - the last_release branch opens with the shape's answer and NO button`() {
        val html =
            renderPurgeEntity(
                refusal =
                    PipelineLifecycleDialogModel.Refusal(
                        "pipeline.version.last_release",
                        "An entity purge requires the only version to be a DRAFT — this pipeline holds 2 version(s).",
                    ),
            )

        html shouldContain "only version to be a DRAFT"
        html shouldNotContain "<button type=\"submit\""
        html shouldNotContain "data-confirm-input"
    }

    @Test
    fun `purge entity - the checkbox lists the exclusive templates by name, and the typed confirm is the pipeline's name`() {
        val html = renderPurgeEntity(refusal = null, exclusive = listOf("test/only_here.sql", "test/also_mine.sql"))

        html shouldContain "template(s)"
        html shouldContain "pinned by nothing else"
        html shouldContain "test/only_here.sql"
        html shouldContain "test/also_mine.sql"
        html shouldContain "name=\"include_exclusive\""
        // The offer is a control of the purge FORM: an htmx hx-post submits the form's own
        // controls only, and a checkbox outside it never reaches the server (prod, 2026-09-18:
        // the owner ticked it, the pipeline was purged, the three drafts stayed).
        val form = html.substring(html.indexOf("<form"), html.indexOf("</form>"))
        form shouldContain "name=\"include_exclusive\""
        html shouldContain "data-confirm-expect=\"nyc/mobility/probe\""
        html shouldContain ">Purge probe</button>"
        html shouldContain "disabled"
    }

    @Test
    fun `purge entity - the kept templates are named beside the offer with the sets and visualizations that hold them (#335)`() {
        val html =
            renderPurgeEntity(
                refusal = null,
                exclusive = listOf("test/only_here.sql"),
                kept =
                    listOf(
                        PipelineLifecycleDialogModel.KeptTemplate(
                            "test/shared.sql",
                            listOf("acme/s/regions"),
                            listOf("acme/charts/by_region"),
                        ),
                        PipelineLifecycleDialogModel.KeptTemplate("test/set_only.sql", listOf("acme/s/a", "acme/s/b"), emptyList()),
                    ),
            )

        html shouldContain "data-kept-templates"
        html shouldContain "test/shared.sql"
        html shouldContain "acme/s/regions"
        html shouldContain "acme/charts/by_region"
        html shouldContain "test/set_only.sql"
        html shouldContain "acme/s/a, acme/s/b"
        // The offer stays exactly the unpinned template; the kept ones are not in the offer's list.
        val offerStart = html.indexOf("data-exclusive-templates")
        val offer = html.substring(offerStart, html.indexOf("</ul>", offerStart))
        offer shouldContain "test/only_here.sql"
        offer shouldNotContain "test/shared.sql"
    }

    @Test
    fun `purge entity - with nothing kept the dialog renders no kept list and no stray heading (#335)`() {
        val html = renderPurgeEntity(refusal = null, exclusive = listOf("test/only_here.sql"))

        html shouldNotContain "data-kept-templates"
        html shouldNotContain "stay"
    }

    @Test
    fun `purge entity - a kept template's names render as text, never markup (#335)`() {
        val html =
            renderPurgeEntity(
                refusal = null,
                kept = listOf(PipelineLifecycleDialogModel.KeptTemplate("test/<b>x</b>.sql", listOf("<i>set</i>"), emptyList())),
            )

        html shouldContain "test/&lt;b&gt;x&lt;/b&gt;.sql"
        html shouldContain "&lt;i&gt;set&lt;/i&gt;"
        html shouldNotContain "<b>x</b>"
    }

    /**
     * #471 — a pinned sole draft's dialog names the blockers and withholds the destructive
     * form: the pinned sentence names the PIPELINE, both pinner rows render the names,
     * versions, node and status as TEXT (a hostile name escapes), and nothing of the form —
     * no confirm input, no verb, no submit, no run-count sentence, no exclusive offer —
     * survives.
     */
    @Test
    fun `purge entity - a pinned dialog lists escaped parent and dashboard names and offers NO form (#471)`() {
        val html =
            renderPurgeEntity(
                refusal = null,
                exclusive = listOf("test/only_here.sql"),
                pinnerPipelines = listOf(PipelineLifecycleDialogModel.PinnerView("test/<parent>", 2, "<child>")),
                pinnerDashboards =
                    listOf(
                        co.datapipelines.pipeline.DashboardPin(
                            "test/<board>",
                            1,
                            co.datapipelines.pipeline.PipelineVersionStatus.DISCARDED,
                        ),
                    ),
            )

        html shouldContain "data-purge-pinned"
        html shouldContain "<strong>probe</strong> cannot be purged"
        html shouldContain "test/&lt;parent&gt;"
        html shouldContain "v2 · node &lt;child&gt;"
        html shouldContain "test/&lt;board&gt;"
        html shouldContain "v1 · dashboard · DISCARDED"
        html shouldNotContain "<form"
        html shouldNotContain "data-typed-confirm"
        html shouldNotContain "data-verb=\"pipeline-purge-entity-confirm\""
        html shouldNotContain "cannot be undone"
        html shouldNotContain "name=\"include_exclusive\""
        html shouldNotContain "<b>parent</b>"
    }

    /** #786 B.4 — the entity scope: a schedule that targets the pipeline blocks its purge even with no CURRENT to run. */
    @Test
    fun `purge entity - a schedule targeting the pipeline is a blocker and offers NO form`() {
        val html =
            renderPurgeEntity(refusal = null, pinnerSchedules = listOf(co.datapipelines.pipeline.SchedulePin("reports/waiting", null)))

        html shouldContain "cannot be purged"
        html shouldContain "data-purge-pinner-schedule"
        html shouldContain "reports/waiting"
        html shouldNotContain "<form"
    }

    /** #471 — the unpinned dialog is exactly today's: empty lists render the form, never the pinned block. */
    @Test
    fun `purge entity - an unpinned dialog renders the form and no pinned block (#471)`() {
        val html = renderPurgeEntity(refusal = null, exclusive = listOf("test/only_here.sql"))

        html shouldNotContain "data-purge-pinned"
        html shouldNotContain "data-purge-pinners"
        html shouldContain "cannot be undone"
        html shouldContain "data-typed-confirm"
        html shouldContain "data-verb=\"pipeline-purge-entity-confirm\""
    }

    @Test
    fun `switch - the rows carry the versions, the current mark, and restore-first on discarded`() {
        val html =
            render("partials/pipeline-lifecycle-switch") {
                setVariable(
                    "dlg",
                    PipelineLifecycleDialogModel.SwitchDialog(
                        id = LEAF_ID,
                        name = "nyc/mobility/probe",
                        currentVersion = 1,
                        options =
                            listOf(
                                PipelineLifecycleDialogModel.SwitchOption(3, PipelineVersionStatus.DRAFT, false, true),
                                PipelineLifecycleDialogModel.SwitchOption(2, PipelineVersionStatus.DISCARDED, false, false),
                                PipelineLifecycleDialogModel.SwitchOption(1, PipelineVersionStatus.RELEASED, true, true),
                            ),
                    ),
                )
                setVariable("preselect", null)
                setVariable("from", "editor")
            }

        html shouldContain "role=\"radiogroup\""
        html shouldContain "value=\"3\""
        html shouldContain "value=\"2\""
        html shouldContain "value=\"1\""
        html shouldContain "current</span>"
        html shouldContain "restore first"
        // The discarded row's radio is disabled — the §3.5 refusal, shown where the row is.
        html shouldContain "disabled"
        html shouldContain "endpoints published on this pipeline"
    }

    // ------------------------------------------------------------------ fixtures

    private fun refusal(code: String) = PipelineLifecycleDialogModel.Refusal(code, "This pipeline has no draft — nothing to release.")

    private fun pin(
        label: String,
        status: PipelineVersionStatus?,
        otherPinners: Int = 0,
        retiredFacts: List<co.datapipelines.pipeline.RetiredFactCitation> = emptyList(),
    ): PipelineLifecycleDialogModel.PinView =
        PipelineLifecycleDialogModel.PinView(
            id = label.substringBefore("@"),
            version = label.substringAfter("@").toInt(),
            status = status,
            otherPinners = otherPinners,
            retiredFacts = retiredFacts,
        )

    private fun releaseDialog(
        pins: List<PipelineLifecycleDialogModel.PinView>,
        hasChecks: Boolean = false,
    ) = PipelineLifecycleDialogModel.ReleaseDialog(
        id = LEAF_ID,
        name = "nyc/mobility/probe",
        version = 3,
        updatedBy = "Muhammad",
        updatedAgo = "2 hours ago",
        updatedAt = Instant.parse("2026-09-09T10:00:00Z"),
        pins = pins,
        hasChecks = hasChecks,
        refusal = null,
    )

    private fun renderRelease(
        pins: List<PipelineLifecycleDialogModel.PinView> = emptyList(),
        plan: ReleaseDialogModel = plan(ROOT),
        hasChecks: Boolean = false,
    ): String =
        render("partials/pipeline-lifecycle-release") {
            setVariable("dlg", releaseDialog(pins, hasChecks))
            setVariable("rd", plan)
            setVariable("from", "editor")
        }

    private fun purgeDialog(runCount: Int) =
        PipelineLifecycleDialogModel.PurgeDialog(
            id = LEAF_ID,
            name = "nyc/mobility/probe",
            version = 4,
            runCount = runCount,
            expected = "v4",
        )

    private fun discardDialog() =
        PipelineLifecycleDialogModel.DiscardDialog(
            id = LEAF_ID,
            name = "nyc/mobility/probe",
            version = 2,
            isCurrent = true,
            fallback = "v1 becomes current.",
            pinnerPipelines = emptyList(),
        )

    @Test
    fun `each removal form hides concealed pins and displays only visible private addresses`() {
        val ref = PageVersionPin(UUID.randomUUID(), 7)
        val visible = PageBlockers(listOf(ref))
        val concealed = PageBlockers(concealed = true)
        for (action in REMOVALS) {
            fun sheet(blockers: PageBlockers) = removal(action, blockers)
            val shown = sheet(visible)
            shown shouldContain ref.pageId.toString()
            shown shouldContain "v7"
            shown shouldNotContain "<form"
            val hidden = sheet(concealed)
            hidden shouldContain "A protected reference prevents this change."
            hidden shouldNotContain ref.pageId.toString()
            hidden shouldNotContain "data-page-reference"
            hidden shouldNotContain "<form"
        }
    }

    @Test
    fun `each removal form lists a visible site grant with its site and grant, even as the only blocker`() {
        val grants = List(2) { SiteGrantPin(UUID.randomUUID(), UUID.randomUUID()) }
        for (action in REMOVALS) {
            val alone = removal(action, PageBlockers(siteGrants = grants.take(1)))
            alone shouldContain grants[0].siteId.toString()
            alone shouldContain grants[0].grantId.toString()
            alone shouldNotContain PROTECTED
            alone shouldNotContain "data-page-reference"
            alone shouldNotContain "<form"
            val both = removal(action, PageBlockers(siteGrants = grants))
            Regex("data-site-grant-reference").findAll(both).count() shouldBe 2
            for (grant in grants) {
                both shouldContain grant.siteId.toString()
                both shouldContain grant.grantId.toString()
            }
        }
    }

    @Test
    fun `each removal form shows a concealed pin beside the visible ones as one sentence and keeps its form when nothing blocks`() {
        val page = PageVersionPin(UUID.randomUUID(), 7)
        val grant = SiteGrantPin(UUID.randomUUID(), UUID.randomUUID())
        for (action in REMOVALS) {
            val mixed = removal(action, PageBlockers(listOf(page), concealed = true, siteGrants = listOf(grant)))
            for (shown in listOf(page.pageId, grant.siteId, grant.grantId)) mixed shouldContain shown.toString()
            Regex(PROTECTED).findAll(mixed).count() shouldBe 1
            mixed shouldNotContain "<form"
            val open = removal(action, PageBlockers())
            open shouldContain "<form"
            open shouldNotContain "data-site-grant-reference"
            open shouldNotContain PROTECTED
        }
    }

    private fun removal(
        action: String,
        pins: PageBlockers,
    ): String {
        val dialog: Any =
            when (action) {
                "discard" -> {
                    discardDialog().copy(pageBlockers = pins)
                }

                "purge" -> {
                    purgeDialog(0).copy(pageBlockers = pins)
                }

                else -> {
                    PipelineLifecycleDialogModel.PurgeEntityDialog(
                        LEAF_ID,
                        "nyc/mobility/probe",
                        "probe",
                        1,
                        emptyList(),
                        "nyc/mobility/probe",
                        null,
                        pageBlockers = pins,
                    )
                }
            }
        return render("partials/pipeline-lifecycle-$action") {
            setVariable("dlg", dialog)
            setVariable("from", "editor")
        }
    }

    private fun renderDiscard(
        isCurrent: Boolean = true,
        fallback: String? = "v1 becomes current.",
    ): String =
        render("partials/pipeline-lifecycle-discard") {
            setVariable("dlg", discardDialog().copy(isCurrent = isCurrent, fallback = fallback))
            setVariable("from", "editor")
        }

    private fun restoreDialog(movesPointer: Boolean) =
        PipelineLifecycleDialogModel.RestoreDialog(
            id = LEAF_ID,
            name = "nyc/mobility/probe",
            version = 2,
            currentVersion = if (movesPointer) 1 else 3,
            movesPointer = movesPointer,
        )

    private fun renderPurgeEntity(
        refusal: PipelineLifecycleDialogModel.Refusal?,
        exclusive: List<String> = emptyList(),
        kept: List<PipelineLifecycleDialogModel.KeptTemplate> = emptyList(),
        pinnerPipelines: List<PipelineLifecycleDialogModel.PinnerView> = emptyList(),
        pinnerDashboards: List<co.datapipelines.pipeline.DashboardPin> = emptyList(),
        pinnerSchedules: List<co.datapipelines.pipeline.SchedulePin> = emptyList(),
    ): String =
        render("partials/pipeline-lifecycle-purge-entity") {
            setVariable(
                "dlg",
                PipelineLifecycleDialogModel.PurgeEntityDialog(
                    id = LEAF_ID,
                    name = "nyc/mobility/probe",
                    leafName = "probe",
                    runCount = 1,
                    exclusiveTemplates = exclusive,
                    keptTemplates = kept,
                    expected = "nyc/mobility/probe",
                    refusal = refusal,
                    pinnerPipelines = pinnerPipelines,
                    pinnerDashboards = pinnerDashboards,
                    pinnerSchedules = pinnerSchedules,
                ),
            )
            setVariable("from", "editor")
        }

    @Test
    fun `#395 - discard, restore and switch post WITHOUT a target from the workspace - the reload is the answer`() {
        val switchDialog =
            PipelineLifecycleDialogModel.SwitchDialog(
                id = LEAF_ID,
                name = "nyc/mobility/probe",
                currentVersion = 2,
                options = listOf(PipelineLifecycleDialogModel.SwitchOption(1, PipelineVersionStatus.RELEASED, false, true)),
            )
        val dialogs =
            mapOf<String, WebContext.() -> Unit>(
                "partials/pipeline-lifecycle-discard" to { setVariable("dlg", discardDialog()) },
                "partials/pipeline-lifecycle-restore" to { setVariable("dlg", restoreDialog(movesPointer = true)) },
                "partials/pipeline-lifecycle-switch" to {
                    setVariable("dlg", switchDialog)
                    setVariable("preselect", null)
                },
            )
        dialogs.forEach { (view, fill) ->
            val workspace =
                render(view) {
                    fill()
                    setVariable("from", "editor")
                }
            val form = Regex("""<form[^>]*hx-post[^>]*>""").find(workspace)?.value ?: error("$view: no form")
            // The workspace page has no #pipeline-detail: a target there is a request never sent (#395).
            // #401 removed the explorer arm that re-rendered it — the redirect is EVERY surface's answer.
            form shouldNotContain "#pipeline-detail"
            form shouldContain "hx-swap=\"none\""
            workspace shouldContain "<input type=\"hidden\" name=\"from\" value=\"editor\">"
        }
    }

    // ------------------------------------------------------------------ harness

    private fun render(
        view: String,
        fill: WebContext.() -> Unit,
    ): String = COMMENT.replace(engine().process(view, context().apply(fill)), "")

    private fun context(): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles()

    private fun engine(): SpringTemplateEngine =
        SpringTemplateEngine().apply {
            setTemplateResolver(
                ClassLoaderTemplateResolver().apply {
                    prefix = "templates/"
                    suffix = ".html"
                    characterEncoding = "UTF-8"
                },
            )
        }

    private companion object {
        val REMOVALS = listOf("discard", "purge", "purge-entity")
        const val PROTECTED = "A protected reference prevents this change."
        val LEAF_ID: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val ROOT = root("pipeline", "nyc/mobility/probe", 3)
        val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    }
}
