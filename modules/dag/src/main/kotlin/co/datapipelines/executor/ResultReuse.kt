package co.datapipelines.executor

import co.datapipelines.pipeline.CallerNodeResolver
import co.datapipelines.pipeline.ContextKeys
import java.util.UUID

/** One run's admitted reuse decision: the grant, the resolved graph's digest and what the result is made from and for. */
data class ReusePlan(
    val grant: ResultSharingGrant,
    val digest: ResultDigest,
    val retention: ResolvedResultRetention,
    /** The epoch the digest was made under; null when the two stores could not be confirmed and nothing may be shared. */
    val restore: ResultRestoreState?,
    val targets: Set<TrustedHash>,
) {
    /** The scope this result is invalidated with. */
    val scope: ResultCacheScope get() = ResultCacheScope(grant.pins.workspaceId, grant.pins.scope)

    fun hasSameAuthorityAs(admitted: ReusePlan): Boolean =
        grant.pins == admitted.grant.pins &&
            grant.identity.filterKeys { it != "eviction_generation" } == admitted.grant.identity.filterKeys { it != "eviction_generation" }
}

/**
 * Decides whether one run may look for, or produce, a shared result (#1288 A.3).
 *
 * The request's own shape is checked here and the graph by the [ResultDependencyResolver]; the server's policy has to
 * grant the run on top. Anything unknown, unresolved or without an unambiguous encoding is a run that computes its own
 * result, which is what every run does where no policy is wired.
 */
internal class ResultReusePlanner(
    private val sharing: ResultSharing,
) {
    @Suppress("ReturnCount") // each early return is one named reason a run stays isolated
    fun plan(
        request: ExecuteRequest,
        context: RunContext,
        retention: ResolvedResultRetention?,
        restore: ResultRestoreState?,
    ): ReusePlan? {
        if (retention?.profile == null || !retention.cacheDeclared || !hasShareableShape(request)) return null
        val values = context.inputSnapshot()
        val grant = sharing.provider.grant(request, values) ?: return null
        if (!grant.identity.keys.containsAll(ResultIdentityFields.REQUIRED_CONTEXT)) return null
        val dependencies = sharing.dependencies.resolve(request) ?: return null
        return try {
            val granted = grant.copy(pins = grant.pins.copy(policyGranted = true), identity = grant.identity + restoreFields(restore))
            val fields = ResultIdentityFields.assemble(request, values, context.callerSupplied, granted, dependencies)
            ReusePlan(granted, ResultIdentityEncoder.digest(fields), retention, restore, targetsOf(granted.pins, dependencies))
        } catch (_: UnsupportedIdentityValueException) {
            null
        }
    }

    /**
     * The installation and the restore epoch are the metadata primary's to state (#1289), whatever a policy says of
     * them. Same field names, same text encoding: the version 1 bytes of equal values are unchanged.
     */
    private fun restoreFields(restore: ResultRestoreState?): Map<String, IdentityValue> =
        restore
            ?.let {
                mapOf(
                    "installation_id" to IdentityValue.of(it.installationId),
                    "restore_epoch" to IdentityValue.of(it.epoch.toString()),
                )
            }.orEmpty()

    /** Everything a removal may name this content by. The set is fixed before anything is computed. */
    private fun targetsOf(
        pins: ResultAccessPins,
        dependencies: ResultDependencies,
    ): Set<TrustedHash> =
        buildSet {
            add(ResultTarget.Workspace(pins.workspaceId).hash())
            add(ResultTarget.Subject(pins.callerId).hash())
            add(ResultTarget.Subject(pins.actorId).hash())
            add(ResultTarget.Scope(pins.scope).hash())
            dependencies.pipelines.forEach { add(ResultTarget.Pipeline(it.id).hash()) }
            dependencies.datasources.forEach { add(ResultTarget.Datasource(it.name).hash()) }
        }

    /**
     * A bounded, read-only root run of a released pipeline whose result goes to the store. Everything else keeps its own
     * content: a child or dashboard source (`directSink`), a write, a body, a capture, an authoring test, a relayed user.
     */
    @Suppress("CyclomaticComplexMethod") // one flat list of the run shapes that own their result
    private fun hasShareableShape(request: ExecuteRequest): Boolean =
        request.readOnly &&
            request.rootExecutionId == null &&
            request.directSink == null &&
            request.lakeAppendGrant == null &&
            request.localWriteTransaction == null &&
            request.reference == null &&
            request.valueCapture == null &&
            request.endUserIdentity == null &&
            request.physicalWorker == null &&
            !request.privateNodeValues &&
            !request.boundedDiagnostics &&
            CallerNodeResolver.hasCallerNode(request.pipeline)
}

/** The version 1 field names and their order-independent assembly. Pinned by `ResultIdentityFieldsTest`. */
internal object ResultIdentityFields {
    /** What a grant must state; a grant that leaves one out is not a decision, so the run is not shared. */
    val REQUIRED_CONTEXT: Set<String> =
        setOf(
            "installation_id",
            "restore_epoch",
            "operation_id",
            "operation_version",
            "policy_id",
            "policy_version",
            "principal",
            "actual_actor",
            "scope",
            "active_role",
            "context_revision",
            "client",
            "channel",
            "audience",
            "visibility_revisions",
            "filters",
            "ordering",
            "after_id",
            "business_cursor",
            "eviction_generation",
        )

    fun assemble(
        request: ExecuteRequest,
        values: Map<String, Any?>,
        /** Keys a node writes that the caller supplied instead: inputs, whatever they are called. */
        suppliedKeys: Set<String>,
        grant: ResultSharingGrant,
        dependencies: ResultDependencies,
    ): Map<String, IdentityValue> =
        mapOf(
            "representation_version" to IdentityValue.of(RedisResultStore.FILL_FORMAT_VERSION.toLong()),
            "workspace_id" to IdentityValue.of(request.workspaceId),
            "pipelines" to artifacts(dependencies.pipelines.take(1) + sorted(dependencies.pipelines.drop(1))),
            "templates" to artifacts(sorted(dependencies.templates)),
            "datasources" to datasources(dependencies.datasources),
            "parameters" to parameters(request, values),
            "environment" to environment(request, values, suppliedKeys),
            "context" to IdentityValue.Entries(grant.identity),
            "generations" to IdentityValue.Entries(grant.generations.mapValues { (_, value) -> IdentityValue.of(value) }),
        )

    private fun sorted(artifacts: List<ResolvedArtifact>) = artifacts.distinct().sortedWith(compareBy({ it.id }, { it.version }))

    private fun artifacts(artifacts: List<ResolvedArtifact>): IdentityValue =
        IdentityValue.Sequence(
            artifacts.map {
                IdentityValue.Entries(
                    mapOf(
                        "id" to IdentityValue.of(it.id),
                        "version" to IdentityValue.of(it.version.toLong()),
                        "body_hash" to IdentityValue.of(it.bodyHash),
                    ),
                )
            },
        )

    private fun datasources(datasources: List<ResolvedDatasource>): IdentityValue =
        IdentityValue.Sequence(
            datasources.distinct().sortedBy { it.name }.map {
                IdentityValue.Entries(
                    mapOf(
                        "name" to IdentityValue.of(it.name),
                        "incarnation_id" to IdentityValue.of(it.incarnationId),
                        "generation" to IdentityValue.of(it.generation),
                    ),
                )
            },
        )

    /** Every declared parameter with its validated value; one that was not sent and has no default is absent, not null. */
    private fun parameters(
        request: ExecuteRequest,
        values: Map<String, Any?>,
    ): IdentityValue =
        IdentityValue.Entries(
            request.pipeline.parameters.mapValues { (name, parameter) ->
                if (name in values) {
                    IdentityValue.ofRuntime(values[name], parameter.identityType())
                } else {
                    IdentityValue.Absent
                }
            },
        )

    /**
     * The organisation's context values and the node-written keys the caller supplied. The platform keys are left out
     * because an eligible graph cannot read them, unless the caller supplied a value under that very name.
     */
    private fun environment(
        request: ExecuteRequest,
        values: Map<String, Any?>,
        suppliedKeys: Set<String>,
    ): IdentityValue =
        IdentityValue.Entries(
            values
                .filterKeys { it !in request.pipeline.parameters && (it !in ContextKeys.PLATFORM_TYPES || it in suppliedKeys) }
                .mapValues { (_, value) -> IdentityValue.ofRuntime(value) },
        )

    private fun co.datapipelines.pipeline.Parameter.identityType(): String =
        listOfNotNull(type.name.lowercase(), precision?.toString(), scale?.toString()).joinToString(":")
}
