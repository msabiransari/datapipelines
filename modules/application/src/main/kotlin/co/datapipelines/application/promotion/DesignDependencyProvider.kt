package co.datapipelines.application.promotion

import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.dependencies.DependencyProvider
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.NodeFacts
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.Reference
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.ResolvedIdentity
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.VersionInfo
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransferIndex
import co.datapipelines.pages.DesignVersion
import org.springframework.jdbc.core.ConnectionCallback

/** Select by scoped permanent name. The addressed immutable row supplies all references for this graph snapshot. */
abstract class DesignDependencyProvider(
    private val family: PromotableFamilyDescriptor,
    private val ceiling: PostgresStatementCeiling,
) : DependencyProvider<DesignVersion> {
    private val kind = DesignKind.valueOf(family.key.wire.uppercase())

    override fun resolveMany(
        requests: List<ObjectRequest>,
        context: ResolveContext,
    ) = resolveMany(requests, context, WorkMeter.NONE)

    override fun resolveMany(
        requests: List<ObjectRequest>,
        context: ResolveContext,
        work: WorkMeter,
    ): Map<ObjectRequest, Outcome<DesignVersion>> {
        val scope = OwnerScope.Workspace(context.workspaceId)
        val versions = linkedSetOf<Pair<String, Int>>()
        requests.forEach { request ->
            work.unit()
            if (request.family == family.key && request.address.lookupScope.workspaceId == context.workspaceId) {
                val selector = request.selector as? Selector.ExactVersion
                if (selector != null) versions += request.address.lookupKey to selector.number
            }
        }
        val batch =
            ceiling.within(context::statementBound) {
                ceiling.jdbc.jdbcOperations.execute(
                    ConnectionCallback { db -> DesignTransferIndex(db, context.workspaceId, kind).exact(versions, work) },
                )
            }
        work.check()
        return requests.associateWith { request ->
            work.unit()
            when {
                request.family != family.key || request.selector !is Selector.ExactVersion -> Outcome.Unsupported
                request.address.lookupScope.workspaceId != context.workspaceId -> Outcome.Missing
                else -> batch[request.address.lookupKey to request.selector.number]?.let { resolved(scope, it) } ?: Outcome.Missing
            }
        }
    }

    private fun resolved(
        scope: OwnerScope,
        row: DesignVersion,
    ): Outcome.Resolved<DesignVersion> {
        val identity = ResolvedIdentity(family.key, scope, row.head.name, row.version)
        val facts = NodeFacts(row.head.name, VersionInfo.Artifact(row.version), Lifecycle.RELEASED, bodyHash = row.digest)
        return Outcome.Resolved(identity, facts, row)
    }

    override fun outgoing(resolved: Outcome.Resolved<DesignVersion>): List<Reference> = outgoing(resolved, WorkMeter.NONE)

    override fun outgoing(
        resolved: Outcome.Resolved<DesignVersion>,
        work: WorkMeter,
    ): List<Reference> {
        val scope = LookupScope(resolved.body.head.address.workspaceId)
        return resolved.body.pins.mapIndexed { index, pin ->
            work.unit()
            val target = family.supportedPinTargets.single { it.wire == pin.family }
            val request = ObjectRequest(ObjectAddress(target, scope, pin.name), Selector.ExactVersion(pin.version))
            Reference(request, Relationship.PIPELINE_PIN, "/pins/$index", spelledName = pin.name)
        }
    }
}

class ShapeDependencyProvider(
    ceiling: PostgresStatementCeiling,
) : DesignDependencyProvider(BuiltInPromotableFamilies.SHAPE, ceiling)

class PageDependencyProvider(
    ceiling: PostgresStatementCeiling,
) : DesignDependencyProvider(BuiltInPromotableFamilies.PAGE, ceiling)
