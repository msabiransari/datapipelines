package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException

/** Only scoped inventory identities and their ordinary comparison version cross the peer boundary. */
object RetainedExposure {
    const val CAPABILITY = "retained_exposure_v1"
    val PAGE = FamilyKey("page")
    val SHAPE = FamilyKey("shape")

    data class Current(
        val version: Int,
        val hash: String,
    )

    data class Complete(
        val stamp: String,
        val members: Map<Pair<FamilyKey, LogicalObjectKey>, Current?>,
    )

    fun negotiatedStamp(
        target: TargetInventoryProjection,
        plan: PromotionPlan,
    ): String? {
        if (PAGE !in target.families || plan.steps.isEmpty()) return null
        val relevant = plan.steps.any { it.family in setOf(PAGE, SHAPE, FamilyKey.PIPELINE, FamilyKey.TEMPLATE) }
        if (!relevant) return null
        if (CAPABILITY !in target.families.getValue(PAGE).capabilities) {
            throw PromotionRefusals.familyUnsupported(PAGE.wire)
        }
        return target.exposure?.stamp ?: throw ApiException(
            PipelineErrorCodes.Page.RELEASE_METADATA_UNAVAILABLE,
            "The target could not classify retained page releases.",
            emptyMap(),
        )
    }

    fun project(families: Map<String, PromotionWire.FamilyInventory>): Complete? {
        val clock = PromotionPlanDeadline.UNBOUNDED
        val projected = families.mapKeys { FamilyKey(it.key) }
        return decode(projected.mapValues { (key, family) -> PromotionIdentities.familyInfoFromWire(key, family, clock) }, clock)
    }

    fun decode(
        families: Map<FamilyKey, TargetFamilyInfo>,
        clock: PromotionPlanDeadline,
    ): Complete? {
        val capabilities = families[PAGE]?.capabilities ?: return null
        if (CAPABILITY !in capabilities) return null
        val fact = capabilities[CAPABILITY] as? Map<*, *> ?: invalid()
        if (fact == mapOf("available" to false)) return null
        require(fact.keys == setOf("available", "members", "stamp") && fact["available"] == true)
        val stamp = fact["stamp"] as? String ?: invalid()
        require(PromotionWireParser.isSha256Hex(stamp))
        val rows = fact["members"] as? List<*> ?: invalid()
        val members = mutableMapOf<Pair<FamilyKey, LogicalObjectKey>, Current?>()
        val index =
            families.mapValues { (_, info) ->
                info.storedVersions.groupBy {
                    clock.tick(PromotionPlanDeadline.Phase.ROWS)
                    it.key
                }
            }
        for (row in rows) {
            clock.tick(PromotionPlanDeadline.Phase.ROWS)
            val fields = row as? Map<*, *> ?: invalid()
            require(fields.keys == setOf("family", "identity", "current"))
            val family = FamilyKey(fields["family"] as? String ?: invalid())
            val components = fields["identity"] as? List<*> ?: invalid()
            val key = LogicalObjectKey(components.map { it as? String ?: invalid() })
            require(family to key !in members)
            val versions = index[family]?.get(key) ?: invalid()
            members[family to key] = current(fields["current"], versions)
        }
        return Complete(stamp, members)
    }

    private fun current(
        raw: Any?,
        versions: List<TargetStoredVersion>,
    ): Current? {
        val pointers = versions.map { it.currentVersion }.distinct()
        require(pointers.size == 1)
        val selected =
            versions.singleOrNull {
                it.version == pointers.single() && it.visibility == ReleaseVisibility.ELIGIBLE
            }
        if (raw == null) {
            require(selected == null)
            return null
        }
        val current = raw as? Map<*, *> ?: invalid()
        require(current.keys == setOf("version", "body_hash"))
        require(selected != null && current["version"] == selected.version && current["body_hash"] == selected.bodyHash)
        return Current(selected.version, selected.bodyHash)
    }

    private fun invalid(): Nothing = throw IllegalArgumentException("Invalid retained exposure fact")
}
