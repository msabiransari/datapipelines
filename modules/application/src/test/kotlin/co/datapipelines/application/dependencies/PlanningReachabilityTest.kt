package co.datapipelines.application.dependencies

import co.datapipelines.application.dependencies.dashboard.DashboardReleaseProvider
import co.datapipelines.application.dependencies.datasource.DatasourceDependencyProvider
import co.datapipelines.application.dependencies.parameterset.ParameterSetReleaseProvider
import co.datapipelines.application.dependencies.template.TemplateReleaseProvider
import co.datapipelines.application.dependencies.visualization.VisualizationReleaseProvider
import co.datapipelines.dependencies.DependencyProvider
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.WorkMeter
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test

/**
 * #523 r12 §A.5 / r13 — which families the promotion planner's raw-tree walk can reach, read MECHANICALLY from the
 * closed §6 relationship table, and that every one of them counts its work on the walk's meter.
 *
 * Every reference a provider builds carries a [Relationship] and requests that relationship's `to` family, so the
 * families a walk from the six promotable roots can reach are the closure of those roots over [Relationship.entries].
 * Since level 2 an API is a promotion ROOT, so its provider ([ReleaseSourceProvider]) counts its work like the five's;
 * the schedule family is only ever a relationship's `from` and no root: it is unreachable, and so its provider needs no
 * meter. A new §6 row that made a family reachable turns this red until that family's provider is metered.
 */
class PlanningReachabilityTest {
    @Test
    fun `from the six promotable roots the walk reaches only those six and datasources - never schedules`() {
        val reachable = reachableFrom(ROOTS)

        reachable shouldContainExactlyInAnyOrder ROOTS + FamilyKey.DATASOURCE
        reachable shouldContain FamilyKey.API_ENDPOINT
        reachable shouldNotContain FamilyKey.SCHEDULE
    }

    @Test
    fun `every reachable family's provider overrides the metered read, and the metered extraction when it has edges`() {
        METERED.keys shouldContainExactlyInAnyOrder reachableFrom(ROOTS)
        METERED.forEach { (family, provider) ->
            withClue("$family: ${provider.simpleName}.resolveMany(requests, context, work)") {
                provider
                    .getMethod("resolveMany", List::class.java, ResolveContext::class.java, WorkMeter::class.java)
                    .shouldBeOwnOverride()
            }
            // A family that is no relationship's `from` (datasources) has no extraction: its outgoing is a constant leaf.
            if (Relationship.entries.any { it.from == family }) {
                withClue("$family: ${provider.simpleName}.outgoing(resolved, work)") {
                    provider
                        .getMethod("outgoing", Outcome.Resolved::class.java, WorkMeter::class.java)
                        .shouldBeOwnOverride()
                }
            }
        }
    }

    /**
     * The provider's OWN override: declared by a class, and not the bridge Kotlin compiles into a class that inherits an
     * interface default (that bridge is declared by the class too, so the declaring class alone cannot tell the two
     * apart; a real override has the interface's erased signature and needs no bridge).
     */
    private fun java.lang.reflect.Method.shouldBeOwnOverride() {
        declaringClass shouldNotBe DependencyProvider::class.java
        withClue("a compiled bridge to the interface default, not an override") { isBridge shouldBe false }
    }

    private fun reachableFrom(roots: Set<FamilyKey>): Set<FamilyKey> {
        val seen = roots.toMutableSet()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val from = queue.removeFirst()
            Relationship.entries.filter { it.from == from }.forEach { if (seen.add(it.to)) queue.addLast(it.to) }
        }
        return seen
    }

    private companion object {
        val ROOTS =
            setOf(
                FamilyKey.PIPELINE,
                FamilyKey.TEMPLATE,
                FamilyKey.PARAMETER_SET,
                FamilyKey.VISUALIZATION,
                FamilyKey.DASHBOARD,
                FamilyKey.API_ENDPOINT,
            )

        /** The provider class each reachable family is served by in release planning (`ReleaseConfiguration`). */
        val METERED: Map<FamilyKey, Class<*>> =
            mapOf(
                FamilyKey.PIPELINE to PipelineReleaseProvider::class.java,
                FamilyKey.TEMPLATE to TemplateReleaseProvider::class.java,
                FamilyKey.PARAMETER_SET to ParameterSetReleaseProvider::class.java,
                FamilyKey.VISUALIZATION to VisualizationReleaseProvider::class.java,
                FamilyKey.DASHBOARD to DashboardReleaseProvider::class.java,
                FamilyKey.DATASOURCE to DatasourceDependencyProvider::class.java,
                // Level 2: the API family's provider in release planning (`EndpointsConfiguration`).
                FamilyKey.API_ENDPOINT to ReleaseSourceProvider::class.java,
            )
    }
}
