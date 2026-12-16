package co.datapipelines.web.ui

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutionStatus
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.web.executions.ResultReaders
import org.springframework.ui.Model
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The execution-history screen's model, in one place for the page controller and the partial
 * controller (097 §B; ui-screens.md §5's BrowseModel rule).
 *
 * The screen used to be the tree's third first-paint idiom: the page rendered a spinner and
 * `hx-trigger="load"` fetched the rows in a second round trip, so `/executions` was an empty
 * frame until a request the browser had not yet made came back. It now renders the shell AND
 * the initial fragment like every other list screen — through this model, which is also what
 * lets the page honour the filters in a shared `/executions?status=FAILED` link instead of
 * silently listing everything.
 *
 * Declared as an explicit `@Bean` in [UiConfig], not by a stereotype (015 / module-structure
 * §8.4; `ArchitectureGuardTest` enforces it).
 */
class ExecutionHistoryBrowseModel(
    private val executions: ExecutionRepository,
    private val pipelineNames: PipelineNames,
    /**
     * Only for §8's draft-run markers, read in ONE batched query for the page — the same
     * dependency and the same derivation `ExecutionsController` uses for the REST `draft_run`
     * field. Since D55 a v1 run is routinely a draft run, so the column has to say which.
     */
    private val pipelines: PipelineRepository,
    private val actorNames: ActorNames,
    private val results: ExecutionResults? = null,
) {
    /**
     * Fills [model] with one page of the history [principal] may see, and returns the fragment
     * view — the page renders it inline, the partial returns it whole.
     *
     * One row MORE than the page is fetched so `hasMore` is a fact about the data rather than
     * an estimate. A filter value that cannot be parsed — a status the enum dropped, a date the
     * browser never produced — degrades to NO filter rather than a 500: this is a listing, and
     * showing everything is a recoverable surprise where an error page is not.
     */
    @Suppress("LongParameterList") // the filter bar's fields, one parameter each (the §5 idiom)
    fun fillList(
        model: Model,
        principal: AuthenticatedPrincipal,
        pipelineId: UUID?,
        status: String?,
        startedAfter: String?,
        startedBefore: String?,
        offset: Int,
    ): String {
        val workspaceId = principal.requireWorkspace().id
        val isAdmin = principal.holds(Permission.EXECUTION_READ_ALL)
        val wanted = status?.let { runCatching { ExecutionStatus.valueOf(it.trim().uppercase()) }.getOrNull() }
        val page = maxOf(0, offset)
        val after = instantOf(startedAfter, before = false)
        val before = instantOf(startedBefore, before = true)
        val fetch: (Int, Int) -> List<ExecutionRecord> = { lim, off ->
            if (isAdmin) {
                executions.findAll(workspaceId, pipelineId, wanted, after, before, limit = lim, offset = off)
            } else {
                // #9 R3 / #250: own runs PLUS every scheduled run of the workspace — the same
                // `findVisible` predicate the REST listing reads, so the screen and the API
                // cannot disagree about what a schedule did. Visibility is decided in SQL and
                // the page is cut after it.
                executions.findVisible(workspaceId, principal.userId, pipelineId, wanted, after, before, limit = lim, offset = off)
            }
        }
        val raw = results?.authorizedPage(ResultReaders.screen(principal), page, PAGE_SIZE + 1, fetch) ?: fetch(PAGE_SIZE + 1, page)

        val items = raw.take(PAGE_SIZE)
        val hasMore = raw.size > PAGE_SIZE
        val releasedAt = pipelines.releasedAtFor(workspaceId, items.map { it.pipelineId to it.pipelineVersion })
        model.addAttribute("executions", items)
        model.addAttribute(
            "draftRuns",
            items.associate { row ->
                val at = releasedAt[row.pipelineId to row.pipelineVersion]
                row.executionId to (at == null || row.startedAt.isBefore(at))
            },
        )
        model.addAttribute("pipelineNames", pipelineNames.lookup(workspaceId, items.map { it.pipelineId }))
        val actorIds = items.map { it.executedBy }.toSet()
        val names = actorNames.lookup(actorIds)
        model.addAttribute("callers", actorIds.associateWith { names[it] ?: ActorNames.fallback(it) })
        model.addAttribute("offset", page)
        model.addAttribute("pageSize", PAGE_SIZE)
        model.addAttribute("hasMore", hasMore)
        model.addAttribute("nextOffset", if (hasMore) page + PAGE_SIZE else null)
        return LIST_VIEW
    }

    /**
     * The date inputs use UTC, like the Started column. A Before date excludes that whole day.
     * The repository uses an inclusive upper bound and PostgreSQL stores timestamps at
     * microsecond precision, so use the last representable instant before the date starts.
     * Full ISO instants keep their inclusive behavior.
     */
    private fun instantOf(
        raw: String?,
        before: Boolean,
    ): Instant? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Instant.parse(value) }.getOrNull()
            ?: runCatching {
                val midnight = LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant()
                if (before) midnight.minus(1, ChronoUnit.MICROS) else midnight
            }.getOrElse { if (it is DateTimeParseException) null else throw it }
    }

    companion object {
        /** The history screen's page size — the value the partial has always used. */
        const val PAGE_SIZE = 20

        /** The fragment both the page's first paint and every later refresh render. */
        const val LIST_VIEW = "partials/executions"
    }
}
