package co.datapipelines.web.parity

import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.parity.ParityScene.Companion.ROOT
import co.datapipelines.web.parity.ParityScene.Companion.SOURCE
import co.datapipelines.web.parity.ParityScene.Companion.WORKSPACE
import co.datapipelines.web.pipelines.PromotionTargetClient

/**
 * The declared planning workload (#1290 P01a, approval B3): [ParityScene] plus [BULK] templates and pipelines of three
 * releases each, the listing and the press over them. The target refuses every push, so no sample changes the next one.
 *
 * - cold: the remembered inventory is dropped before each sample; warm: it is kept;
 * - denied: a lensed press, a press of a name not offered and a press that cannot be ordered, in turn;
 * - impaired: the target answers `503` and nothing is remembered.
 *
 * Statements are counted at both servers' JDBC boundary; the elapsed time is the caller's.
 */
internal class ParityWorkload(
    private val scene: ParityScene,
) {
    private val scenario = ParityScenario(scene)
    private val client = scene.source.bean<PromotionTargetClient>()

    fun run(): Map<String, Map<String, Any>> {
        bulk()
        scene.target.refusePushes = true
        val everything = ParityScenario.EVERYTHING.copy(pipelines = ParityScenario.EVERYTHING.pipelines + bulkNames("pipeline"))
        val planned = {
            scene.service.plan(SOURCE, WORKSPACE)
            scenario.press(everything)
        }
        repeat(WARM_UP) { planned() }
        val denied =
            listOf(
                { scenario.press(Ticked(dashboards = listOf("$ROOT/board")), lensed = true) },
                { scenario.press(Ticked(templates = listOf("$ROOT/nowhere.sql"))) },
                { scenario.press(Ticked(templates = listOf("$ROOT/loop_a.ftl"))) },
            )
        val answer =
            linkedMapOf(
                "cold" to samples(COLD, { client.invalidate(WORKSPACE) }) { planned() },
                "warm" to samples(OTHER, {}) { planned() },
                "denied" to samples(OTHER * denied.size, {}) { denied[it % denied.size]() },
            )
        scene.target.unavailable = true
        answer["impaired"] =
            samples(OTHER, { client.invalidate(WORKSPACE) }) {
                listing()
                scenario.press(everything)
            }
        scene.target.unavailable = false
        return answer
    }

    private fun listing() {
        try {
            scene.service.plan(SOURCE, WORKSPACE)
        } catch (e: DatapipelinesException) {
            check(e.code.startsWith("pipeline.promotion")) { e.code }
        }
    }

    private fun bulk() {
        val content = ParityContent(scene.source)
        bulkNames("template").forEachIndexed { index, template ->
            for (version in 1..RELEASES) {
                content.template(SOURCE, template, version, "SELECT $index + $version AS n")
                content.pipeline(SOURCE, bulkNames("pipeline")[index], version, ParityScene.read(template, version))
            }
        }
    }

    private fun bulkNames(kind: String) = (1..BULK).map { "$ROOT/bulk/${kind}_$it" + if (kind == "template") ".sql" else "" }

    private fun samples(
        count: Int,
        before: () -> Unit,
        call: (Int) -> Unit,
    ): Map<String, Any> {
        val servers = listOf(scene.source.dataSource, scene.destination.dataSource)
        val taken =
            (0 until count).map { index ->
                before()
                servers.forEach { it.statements.set(0) }
                val started = System.nanoTime()
                call(index)
                (System.nanoTime() - started) to servers.map { it.statements.get() }
            }
        val elapsed = taken.map { it.first }.sorted()
        return linkedMapOf(
            "samples" to count,
            "source_statements" to taken.map { it.second[0] }.distinct().sorted(),
            "target_statements" to taken.map { it.second[1] }.distinct().sorted(),
            "median_ms" to percentile(elapsed, MEDIAN),
            "p95_ms" to percentile(elapsed, P95),
        )
    }

    private fun percentile(
        sorted: List<Long>,
        rank: Int,
    ): Double = sorted[(sorted.size * rank + PERCENT - 1) / PERCENT - 1] / NANOS_PER_MS

    companion object {
        const val BULK = 40
        private const val RELEASES = 3
        private const val WARM_UP = 10
        private const val COLD = 25
        private const val OTHER = 40
        private const val MEDIAN = 50
        private const val P95 = 95
        private const val PERCENT = 100
        private const val NANOS_PER_MS = 1_000_000.0
    }
}
