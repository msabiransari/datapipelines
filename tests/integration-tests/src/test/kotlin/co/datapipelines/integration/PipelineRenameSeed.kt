package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.context.ApplicationContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.UUID

/**
 * REPOSITORY FIXTURE for a pipeline whose draft or release bears another name (#1158).
 *
 * No route makes such a state any more: a draft write whose body names another name is refused, and so is a release of
 * a draft that carries one (`pipeline.validation.name_invalid`, reason `immutable`). Histories renamed before #1158
 * exist all the same, and a release must refuse a draft written before it; the tests that need either state seed it
 * here, through the deployment's OWN `PipelineRepository` — `writeDraft` over the pipeline's draft with its canonical
 * body in which only the name changes, then, for a renamed release, `releaseDraft` under that name: the two calls a
 * draft write and a release made before #1158. Never a version row written by hand.
 *
 * This module compiles against `:modules:app` only, so it cannot name `PipelineRepository` or `WriteSurface`: the bean
 * is reached by its name, `pipelineRepository`, and called by reflection, as `PromotionTwoDeploymentE2eTest` reaches
 * the promotion service.
 */
internal object PipelineRenameSeed {
    private val mapper = ObjectMapper()

    /**
     * Writes the pipeline's existing DRAFT again with its body's `name` changed to [name] (and `display_name` to
     * [displayName] when given), every other byte of the canonical body kept; the new body hash.
     */
    fun renameDraft(
        context: ApplicationContext,
        workspaceId: UUID,
        pipelineId: UUID,
        name: String,
        actor: UUID,
        displayName: String? = null,
    ): String {
        val repository = context.getBean("pipelineRepository")
        val draft = draftSnapshot(repository, workspaceId, pipelineId)
        val body = mapper.readTree(draft.bodyJson) as ObjectNode
        body.put("name", name)
        if (displayName != null) body.put("display_name", displayName)
        val surface = enumConstant(repository, "co.datapipelines.pipeline.WriteSurface", "SESSION")
        val written =
            call(repository, "writeDraft", workspaceId, pipelineId, mapper.writeValueAsString(body), draft.bodyHash, actor, surface)
        return checkNotNull(written) { "the seed's writeDraft matched no draft of $pipelineId" }.read("getBodyHash") as String
    }

    /**
     * Releases the pipeline's DRAFT under the name, display name and description its body bears — `releaseDraft`, the
     * statement a release flipped through before #1158 — and nothing else a release does (no checks, no audit row).
     */
    fun releaseDraft(
        context: ApplicationContext,
        workspaceId: UUID,
        pipelineId: UUID,
        actor: UUID,
    ) {
        val repository = context.getBean("pipelineRepository")
        val draft = draftSnapshot(repository, workspaceId, pipelineId)
        val body = mapper.readTree(draft.bodyJson)
        val released =
            call(
                repository,
                "releaseDraft",
                workspaceId,
                pipelineId,
                body.path("name").asText(),
                body.path("display_name").asText(),
                body.path("description").asText(),
                draft.bodyHash,
                actor,
                draft.version,
            )
        checkNotNull(released) { "the seed's releaseDraft matched no draft of $pipelineId" }
    }

    /** [renameDraft], then [releaseDraft]: the release of a renamed history, as a release before #1158 made it. */
    fun renameAndRelease(
        context: ApplicationContext,
        workspaceId: UUID,
        pipelineId: UUID,
        name: String,
        actor: UUID,
        displayName: String? = null,
    ) {
        renameDraft(context, workspaceId, pipelineId, name, actor, displayName)
        releaseDraft(context, workspaceId, pipelineId, actor)
    }

    /** The pipeline's registry name — the name every route now requires a body to bear. */
    fun registryName(
        context: ApplicationContext,
        workspaceId: UUID,
        pipelineId: UUID,
    ): String {
        val record =
            checkNotNull(call(context.getBean("pipelineRepository"), "findById", workspaceId, pipelineId)) { "no pipeline $pipelineId" }
        return record.read("getName") as String
    }

    private class DraftSnapshot(
        val version: Int,
        val bodyJson: String,
        val bodyHash: String,
    )

    private fun draftSnapshot(
        repository: Any,
        workspaceId: UUID,
        pipelineId: UUID,
    ): DraftSnapshot {
        val detail = checkNotNull(call(repository, "findDraftDetail", workspaceId, pipelineId)) { "$pipelineId has no draft to seed" }
        val version = detail.read("getVersion") as Int
        val snapshot =
            checkNotNull(call(repository, "findDraftBodySnapshot", workspaceId, pipelineId, version)) {
                "$pipelineId's draft $version has no body"
            }
        return DraftSnapshot(version, snapshot.read("getBodyJson") as String, snapshot.read("getBodyHash") as String)
    }

    private fun call(
        target: Any,
        name: String,
        vararg arguments: Any?,
    ): Any? {
        val method: Method = target.javaClass.methods.single { it.name == name && it.parameterCount == arguments.size }
        return try {
            method.invoke(target, *arguments)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun Any.read(getter: String): Any? = javaClass.getMethod(getter).invoke(this)

    private fun enumConstant(
        near: Any,
        className: String,
        constant: String,
    ): Any = Class.forName(className, true, near.javaClass.classLoader).enumConstants.single { (it as Enum<*>).name == constant }
}
