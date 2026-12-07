package co.datapipelines.web.dependencies

import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.Operational
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.ScheduleCondition
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.dependencies.wire.TargetState
import co.datapipelines.web.dependencies.TargetMarks.FamilyFacts
import co.datapipelines.web.dependencies.TargetMarks.Release
import co.datapipelines.web.dependencies.TargetMarks.TargetKey
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * #888 §B (layer U) — the comparison and the eligibility rule alone, on a [TargetMarks] value the test builds directly
 * (identity through the production path is `PromotionTargetMarksTest`'s). Every case names its node and asserts the WHOLE
 * mark. v is the node's own release number ([OWN], 2); T is the row's number.
 */
class TargetMarkTest {
    @Test
    fun `case 1 - the 39 cells, six words for each promoted family and three for a datasource`() {
        var cells = 0
        TargetMarks.PROMOTED.forEach { family ->
            val node = released(family)
            val key = requireNotNull(TargetMarks.keyOf(node)) { "a released ${family.wire} node has a key" }
            val expected =
                mapOf(
                    rows(family, key, Release(OWN, HASH)) to TargetMark(TargetState.SAME, OWN),
                    rows(family, key, Release(OWN, "other")) to TargetMark(TargetState.DIFFERS, OWN),
                    rows(family, key, Release(OWN - 1, HASH)) to TargetMark(TargetState.BEHIND, OWN - 1),
                    rows(family, key, Release(OWN + 1, HASH)) to TargetMark(TargetState.AHEAD, OWN + 1),
                    TargetMarks.of(mapOf(family to FamilyFacts.Rows(emptyMap()))) to TargetMark(TargetState.ABSENT, null),
                    TargetMarks.of(mapOf(family to FamilyFacts.Unknown)) to TargetMark(TargetState.UNKNOWN, null),
                )
            expected.forEach { (marks, mark) ->
                withClue("${family.wire} -> ${mark.state.wire}") { marks.markOf(node) shouldBe mark }
                cells++
            }
        }
        val datasource = datasource("warehouse")
        listOf(
            names("warehouse", "other") to TargetMark(TargetState.PRESENT, null),
            names("other") to TargetMark(TargetState.ABSENT, null),
            TargetMarks.of(mapOf(FamilyKey.DATASOURCE to FamilyFacts.Unknown)) to TargetMark(TargetState.UNKNOWN, null),
        ).forEach { (marks, mark) ->
            withClue("datasource -> ${mark.state.wire}") { marks.markOf(datasource) shouldBe mark }
            cells++
        }
        cells shouldBe CELLS
    }

    @Test
    fun `case 2a - T equal to v with the same hash is same, carrying T`() {
        val node = released(FamilyKey.PIPELINE)
        rows(FamilyKey.PIPELINE, keyOf(node), Release(OWN, HASH)).markOf(node) shouldBe TargetMark(TargetState.SAME, OWN)
    }

    @Test
    fun `case 2b - T equal to v with a hash that differs in one character is differs, carrying T`() {
        val node = released(FamilyKey.PIPELINE)
        val oneOff = HASH.dropLast(1) + "f"
        rows(FamilyKey.PIPELINE, keyOf(node), Release(OWN, oneOff)).markOf(node) shouldBe TargetMark(TargetState.DIFFERS, OWN)
    }

    @Test
    fun `case 2c - T below v is behind whatever the hash, carrying T`() {
        val node = released(FamilyKey.PIPELINE)
        listOf(HASH, "other").forEach { hash ->
            withClue(hash) {
                rows(FamilyKey.PIPELINE, keyOf(node), Release(OWN - 1, hash)).markOf(node) shouldBe
                    TargetMark(TargetState.BEHIND, OWN - 1)
            }
        }
    }

    @Test
    fun `case 2d - T above v is ahead whatever the hash, carrying T`() {
        val node = released(FamilyKey.PIPELINE)
        listOf(HASH, "other").forEach { hash ->
            withClue(hash) {
                rows(FamilyKey.PIPELINE, keyOf(node), Release(OWN + 1, hash)).markOf(node) shouldBe
                    TargetMark(TargetState.AHEAD, OWN + 1)
            }
        }
    }

    @Test
    fun `case 3 - a node that cannot carry a mark gets null under every answer, nothing can be said included`() {
        val pipeline = released(FamilyKey.PIPELINE)
        val template = released(FamilyKey.TEMPLATE)
        val ineligible =
            mapOf(
                "DRAFT pipeline" to released(FamilyKey.PIPELINE).copy(lifecycle = Lifecycle.DRAFT),
                "DISCARDED template" to released(FamilyKey.TEMPLATE).copy(lifecycle = Lifecycle.DISCARDED),
                "RESOLVED pipeline with a null lifecycle" to released(FamilyKey.PIPELINE).copy(lifecycle = null),
                "missing pipeline" to unresolved(FamilyKey.PIPELINE, Resolution.MISSING),
                "unsupported template" to unresolved(FamilyKey.TEMPLATE, Resolution.UNSUPPORTED),
                "schedule" to schedule(),
            )
        val answers =
            mapOf(
                "NONE" to TargetMarks.NONE,
                "nothing can be said" to TargetMarks.of(FamilyKey.PRODUCTION.keys.associateWith { FamilyFacts.Unknown }),
                "an empty list for every family" to
                    TargetMarks.of(
                        TargetMarks.PROMOTED.associateWith<FamilyKey, FamilyFacts> { FamilyFacts.Rows(emptyMap()) } +
                            (FamilyKey.DATASOURCE to FamilyFacts.Names(emptySet())),
                    ),
                "a row for the node's own key" to
                    TargetMarks.of(
                        mapOf(
                            FamilyKey.PIPELINE to FamilyFacts.Rows(mapOf(keyOf(pipeline) to Release(OWN, HASH))),
                            FamilyKey.TEMPLATE to FamilyFacts.Rows(mapOf(keyOf(template) to Release(OWN, HASH))),
                        ),
                    ),
            )
        ineligible.forEach { (case, node) ->
            answers.forEach { (answer, marks) -> withClue("$case under $answer") { marks.markOf(node) shouldBe null } }
        }
    }

    @Test
    fun `case 4 - NONE marks no node of case 1`() {
        (TargetMarks.PROMOTED.map(::released) + datasource("warehouse")).forEach { node ->
            withClue(node.family.wire) { TargetMarks.NONE.markOf(node) shouldBe null }
        }
    }

    private fun keyOf(node: Node): TargetKey = requireNotNull(TargetMarks.keyOf(node))

    private fun rows(
        family: FamilyKey,
        key: TargetKey,
        release: Release,
    ) = TargetMarks.of(mapOf(family to FamilyFacts.Rows(mapOf(key to release))))

    private fun names(vararg listed: String) = TargetMarks.of(mapOf(FamilyKey.DATASOURCE to FamilyFacts.Names(listed.toSet())))

    companion object {
        const val OWN = 2
        const val HASH = "0000000000000000000000000000000000000000000000000000000000000abc"
        const val CELLS = 39

        /** A RESOLVED, RELEASED node of [family] at [OWN] with [HASH]; an API's name is a route key. */
        fun released(family: FamilyKey): Node {
            val name = if (family == FamilyKey.API_ENDPOINT) "/acme/orders/{region}" else "acme/${family.wire}"
            return node(family, name, Resolution.RESOLVED, Lifecycle.RELEASED, VersionInfo.Artifact(OWN), HASH)
        }

        fun datasource(name: String): Node =
            node(FamilyKey.DATASOURCE, name, Resolution.RESOLVED, null, VersionInfo.Unversioned, null, Operational.Datasource(false))

        fun unresolved(
            family: FamilyKey,
            resolution: Resolution,
        ): Node = node(family, "acme/${family.wire}", resolution, null, null, null)

        fun schedule(): Node =
            node(
                FamilyKey.SCHEDULE,
                "00000000-0000-4000-8000-000000000888",
                Resolution.RESOLVED,
                null,
                VersionInfo.Revision(1),
                null,
                Operational.Schedule(ScheduleCondition.ENABLED),
            )

        @Suppress("LongParameterList") // every fact a mark reads
        fun node(
            family: FamilyKey,
            name: String,
            resolution: Resolution,
            lifecycle: Lifecycle?,
            versionInfo: VersionInfo?,
            bodyHash: String?,
            operational: Operational? = null,
        ): Node {
            val resolved = resolution == Resolution.RESOLVED
            return Node(
                nodeId = "n0",
                identity =
                    if (resolved) {
                        ResolvedIdentity(family, OwnerScope.Workspace(TREE_WS), entityIdOf("$family:$name"), versionInfo?.number)
                    } else {
                        null
                    },
                requestedAddress = ObjectAddress(family, LookupScope(TREE_WS), name),
                requestedSelector = versionInfo?.number?.let { Selector.ExactVersion(it) } ?: Selector.Entity,
                name = name,
                displayName = null,
                subtype = null,
                versionInfo = versionInfo,
                resolution = resolution,
                lifecycle = lifecycle,
                operational = operational,
                capabilities = FamilyKey.PRODUCTION[family] ?: Capabilities.NONE,
                currentVersion = null,
                bodyHash = bodyHash,
                generation = null,
                observations = emptyList(),
            )
        }
    }
}
