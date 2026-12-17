package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.FamilySaveHooks
import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.ScopedObjectKey
import java.util.UUID

/**
 * The write half of one built-in family's storage port (#1290 P01a A1), over that family's OWN receiver [port]: the same
 * import validation, name rule, customer-data checks, row and pointer writes a legacy step runs, reached from a
 * [FamilySaveHooks]. A definition is handed to the port as the document its codec writes, so the family's reader judges it
 * again and refuses a hash that is not its content's.
 *
 * [port] is resolved at the first use, never at construction: the services behind it depend on the dependency-graph
 * registry, which is a projection of the registry this family is assembled into.
 */
class StepPortSaveHooks<T : Any> private constructor(
    private val port: () -> PromotionStepPort,
) {
    private lateinit var family: PromotableFamily<T>

    /** What a release's checks prepared, so a save can prove they ran: the port's own value, null included. */
    private class Prechecked(
        val value: Any?,
    )

    private fun hooks(): FamilySaveHooks<T> =
        FamilySaveHooks(
            validate = { scope, definition ->
                val item = itemOf(scope, definition)
                port().checkNames(workspaceOf(scope), item.id, listOf(item))
            },
            precheckAbsent = { scope, absent, actor ->
                port().precheck(workspaceOf(scope), absent.map { itemOf(scope, it) }, actor).map { Prechecked(it.prepared) }
            },
            lockForSave = { scope, keys -> port().lockForSave(workspaceOf(scope), keys.map(::legacyIdOf)) },
            insertImmutable = ::insert,
            setPointerIfNone = ::setPointer,
        )

    /** The object's row when it has none (or one no pointer names yet), then the version row. True when the row was created. */
    private fun insert(
        context: SaveContext,
        definition: T,
        expectedHash: String,
    ): Boolean {
        val checked =
            checkNotNull(context.prepared as? Prechecked) {
                "a release of '${family.descriptor.key}' is saved only with what its precheck prepared"
            }
        val workspaceId = workspaceOf(context.scope)
        val item = itemOf(context.scope, definition).copy(prepared = checked.value)
        check(item.bodyHash == expectedHash) { "the saved hash of '${family.descriptor.key}' is not its definition's" }
        val stored = port().storedObject(workspaceId, item.id)
        val created = stored?.currentVersion == null && port().prepareRow(workspaceId, item, stored != null, context.actorId)
        port().land(workspaceId, item, context.actorId)
        return created
    }

    private fun setPointer(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): Boolean {
        val released = checkNotNull(family.storage).readReleased(scope, key, version) ?: return false
        return port().setPointer(workspaceOf(scope), itemOf(scope, released))
    }

    private fun itemOf(
        scope: OwnerScope,
        definition: T,
    ): StepItem {
        val format = checkNotNull(family.descriptor.highestFormatVersion())
        val body = PromotionPayloadJson.read(family.encode(definition, format))
        val scoped = family.identity(scope, definition)
        val id = legacyIdOf(scoped)
        val entry =
            PromotionStepShape.Entry(
                0,
                scoped.key,
                id,
                family.version(definition),
                family.digest(definition, format),
                emptyList(),
                body,
            )
        return port().read(workspaceOf(scope), entry)
    }

    private fun legacyIdOf(key: ScopedObjectKey): String = PromotionIdentities.legacyIdOf(family.descriptor.key, key.key)

    private fun workspaceOf(scope: OwnerScope): UUID =
        requireNotNull((scope as? OwnerScope.Workspace)?.workspaceId) { "a built-in family is owned by a workspace" }

    companion object {
        /** [build]s a family over hooks that save through [port], resolved lazily. */
        fun <T : Any> family(
            port: () -> PromotionStepPort,
            build: (FamilySaveHooks<T>) -> PromotableFamily<T>,
        ): PromotableFamily<T> {
            val hooks = StepPortSaveHooks<T>(port)
            return build(hooks.hooks()).also { hooks.family = it }
        }
    }
}
