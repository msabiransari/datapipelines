package co.datapipelines.browser

import com.microsoft.playwright.Locator.LocatorOptions
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import com.microsoft.playwright.options.SelectOption
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Execution history's first paint, visibility, filtering and pagination in a real browser.
 */
class ExecutionHistoryBrowserTest : BrowserSuite() {
    @Test
    fun `the history screen renders its filter bar and the empty state`() {
        startTrace()
        val user =
            seedLocalUser(
                uniqueEmail("hist-" + generatedPassword("u").take(8)),
                generatedPassword("pw"),
                mustChange = false,
            )
        login(user.email, user.oneTimePassword)
        page.waitForURL("**/dashboard")
        createWorkspace("histws-" + generatedPassword("w").take(8).lowercase())

        page.navigate("$baseUrl/executions")
        page.waitForURL("**/executions")
        page.locator("select").first().isVisible() shouldBe true
        page.waitForSelector("text=No executions found")
    }

    /**
     * #250 (R3 on every surface): a VIEWER's history screen lists the run a schedule fired
     * — nobody's own, the system identity ran it — and still does NOT list another member's
     * own interactive run. The rows are seeded straight into the shared Postgres with the
     * same attribution the scheduler writes (`triggered_via = 'SCHEDULE'`, a member as the
     * interactive run's actor), so the page is read exactly as a deployment's would be.
     */
    @Test
    fun `a viewer's history lists the scheduled run and not another member's own run`() {
        startTrace()
        val suffix = generatedPassword("s").take(8).lowercase()
        val viewer = seedActor("histv-$suffix", role = "viewer")
        val author = seedActor("hista-$suffix", role = "author")

        val scheduledPipeline = seedPipelineAndRuns("test/execvis-sched-$suffix", author.userId, scheduledRun = true)
        val ownPipeline = seedPipelineAndRuns("test/execvis-own-$suffix", author.userId, scheduledRun = false)

        login(viewer.email, viewer.oneTimePassword)
        page.waitForURL("**/dashboard")
        page.navigate("$baseUrl/executions")
        page.waitForURL("**/executions")
        // Scoped to #execution-table: the filter bar's <select> options carry the same names.
        page
            .locator("#execution-table")
            .locator("text=$scheduledPipeline")
            .first()
            .waitFor()
        val table = page.locator("#execution-table").innerText()
        table.shouldContain("SCHEDULE")
        table.shouldContain("System")
        table.shouldContain(scheduledPipeline)
        // The absence is the assertion that can fail: R3 widens SCHEDULED rows only.
        table.shouldNotContain(ownPipeline)
    }

    @Test
    fun `date and status changes refresh history and the pager keeps those filters`() {
        startTrace()
        val viewer = seedActor("history-date-filter", role = "viewer")
        val today = LocalDate.now(ZoneOffset.UTC)
        val midnight = today.atStartOfDay(ZoneOffset.UTC).toInstant()
        val previousRuns = (1L..21L).map { midnight.minus(it, ChronoUnit.MICROS) }
        val pipeline =
            seedPipelineAndRuns(
                "test/execdates-${viewer.userId}",
                viewer.userId,
                scheduledRun = false,
                starts = listOf(midnight) + previousRuns,
            )
        login(viewer.email, viewer.oneTimePassword)
        page.waitForURL("**/dashboard")

        val table = page.locator("#execution-table")
        page.navigate("$baseUrl/executions?started_before=$today")
        assertThat(table).containsText("Browser User")
        assertThat(table).not().containsText("$today 00:00")

        page.locator("#pipeline_id").selectOption(SelectOption().setLabel(pipeline))
        page.locator("#started_after").fill(today.minusDays(1).toString())
        page.locator("#started_before").fill("")
        assertThat(table).containsText("$today 00:00")

        page.locator("#started_before").fill(today.toString())
        assertThat(table).not().containsText("$today 00:00")
        assertThat(table.locator("tbody tr.app-row-clickable")).hasCount(20)
        table.locator("button", LocatorOptions().setHasText("Next")).click()
        assertThat(table.locator("tbody tr.app-row-clickable")).hasCount(1)
        assertThat(table).containsText("Browser User")

        page.locator("#status").selectOption("FAILED")
        assertThat(table).containsText("No executions found")
        page.locator("#status").selectOption("SUCCESS")
        assertThat(table.locator("tbody tr.app-row-clickable")).hasCount(20)
        assertThat(table).not().containsText("$today 00:00")
    }

    /**
     * #1288 (implementation spec §9.3 R8, "refresh an eligible view"): the third page of a view whose result expired is
     * reached by asking the original question ONCE more, following its 202, and opening the same page of the new run.
     */
    @Test
    fun `a view whose result expired refreshes itself once, and never after a denial or a changed context`() {
        val views = openResultViews("refresh")
        val first = views.open("orders")
        views.show(0, 50)["shown"] shouldBe (1..50).toList()
        views.show(50, 50)["pages"] shouldBe mapOf("0" to 50, "50" to 50)

        views.expire(first["execution"] as String)
        views.delaySeconds(2)
        val refreshed = views.show(100, 50)
        withClue(refreshed) {
            refreshed["status"] shouldBe 200
            refreshed["shown"] shouldBe (101..150).toList()
            refreshed["followed"] shouldBe true
            refreshed["execution"] shouldNotBe first["execution"]
            // The pages of the expired run are gone from the view; only the one just opened is in it.
            refreshed["pages"] shouldBe mapOf("100" to 50)
            refreshed["notice"] shouldBe "Refreshed"
            originalReads(refreshed) shouldBe 1
        }
        assertThat(page.locator("#result-view-state")).hasText("Refreshed")

        // Another context than the one the view was opened in: the expiry is reported, nothing is asked again.
        views.delaySeconds(0)
        views.expire(refreshed["execution"] as String)
        views.changeContext()
        notRetried(views.show(100, 50), 410)

        // A withdrawn grant: the denial is the answer, even for a result that has expired as well.
        val last = views.open("orders")
        views.expire(last["execution"] as String)
        views.withdrawGrant()
        notRetried(views.show(100, 50), 403)
    }

    /**
     * #1288 (R8, "continue a business query"): a business cursor is an input of a NEW authorized query, whatever the
     * transport says about more rows; and one business page split over transport pages shows each row exactly once.
     */
    @Test
    fun `a business cursor starts a new query, and both kinds of continuation end with the grant`() {
        val views = openResultViews("cursor")
        val people = views.open("people")
        val row = (people["rows"] as List<*>).single() as List<*>
        row[0] shouldBe (1..50).joinToString(",")
        row[1] shouldBe 50
        people["hasMore"] shouldBe false
        val next = views.open("people", mapOf("after_id" to 50), continuation = true)
        ((next["rows"] as List<*>).single() as List<*>)[0] shouldBe (51..100).joinToString(",")
        next["execution"] shouldNotBe people["execution"]

        // An expired business continuation is the user's to restart: the client does not ask again by itself.
        views.expire(next["execution"] as String)
        notRetried(views.show(0, 1), 410)

        // One business page of 120 rows over transport pages of 50.
        val split = views.open("orders", mapOf("after_id" to 50, "n" to 120), continuation = true)
        val rows = listOf(0, 50, 100).flatMap { offset -> views.show(offset, 50)["shown"] as List<*> }
        rows shouldBe (51..170).toList()

        views.withdrawGrant()
        split["status"] shouldBe 200
        notRetried(views.show(50, 50), 403)
        views.open("orders", mapOf("after_id" to 170, "n" to 120), continuation = true)["status"] shouldBe 403
    }

    private fun openResultViews(slug: String): ResultViewFixtures {
        startTrace()
        val suffix = slug + generatedPassword("s").take(8).lowercase().filter { it.isLetterOrDigit() }
        val user = seedLocalUser(uniqueEmail("view1288-$suffix"), generatedPassword("pw"), mustChange = false)
        login(user.email, user.oneTimePassword)
        page.waitForURL("**/dashboard")
        createWorkspace("view1288-$suffix")
        return ResultViewFixtures(page, suffix).also {
            it.seed()
            it.openClient()
        }
    }

    /** How often the client asked the view's original question: every request that is not under an execution. */
    private fun originalReads(view: Map<String, Any?>): Int =
        (view["requests"] as List<*>).count { !it.toString().contains("/executions/") }

    private fun notRetried(
        view: Map<String, Any?>,
        status: Int,
    ) = withClue(view) {
        view["status"] shouldBe status
        originalReads(view) shouldBe 0
        (view["requests"] as List<*>).size shouldBe 1
    }

    /**
     * One pipeline in the default workspace, with executions at [starts] attributed to
     * the System actor for schedules or [actorId] for interactive runs.
     */
    private fun seedPipelineAndRuns(
        name: String,
        actorId: UUID,
        scheduledRun: Boolean,
        starts: List<Instant> = listOf(Instant.now().minus(1, ChronoUnit.HOURS)),
    ): String {
        val actor = if (scheduledRun) "(SELECT id FROM users WHERE kind = 'system')" else "'$actorId'"
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        """
                        INSERT INTO pipelines (id, workspace_id, name, display_name, owner_id, current_version)
                        VALUES ('${UUID.randomUUID()}', 'defa0000-0000-0000-0000-000000000001', '$name', '$name', '$actorId', 1)
                        """.trimIndent(),
                    )
                    statement.execute(
                        """
                        INSERT INTO pipeline_versions (pipeline_id, version, body_json, created_by, body_hash)
                        SELECT id, 1, '{}'::jsonb, '$actorId', 'seeded-fixture-hash'
                          FROM pipelines WHERE name = '$name'
                        """.trimIndent(),
                    )
                    starts.forEach { started ->
                        val executionId = UUID.randomUUID()
                        statement.execute(
                            """
                            INSERT INTO pipeline_executions (execution_id, pipeline_id, pipeline_version, status,
                                                             executed_by, triggered_via, started_at, completed_at,
                                                             duration_ms, root_execution_id)
                            SELECT '$executionId', id, 1, 'SUCCESS', $actor, '${if (scheduledRun) "SCHEDULE" else "UI"}',
                                   '$started', '${started.plusSeconds(60)}', 60000, '$executionId'
                              FROM pipelines WHERE name = '$name'
                            """.trimIndent(),
                        )
                    }
                }
            }
        return name
    }

    private fun seedActor(
        slug: String,
        role: String,
    ): SeededActor {
        val email = uniqueEmail(slug)
        val password = generatedPassword("pw")
        super.seedLocalUser(email, password, mustChange = false, isAdmin = false, role = role, seedAuthenticator = true)
        val id =
            DriverManager
                .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
                .use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT id FROM users WHERE email = '$email'").use { rows ->
                            rows.next()
                            UUID.fromString(rows.getString("id"))
                        }
                    }
                }
        return SeededActor(email, password, id)
    }

    /** The seeded user plus the id the executions rows need for their `executed_by` FK. */
    private data class SeededActor(
        val email: String,
        val oneTimePassword: String,
        val userId: UUID,
    )
}
