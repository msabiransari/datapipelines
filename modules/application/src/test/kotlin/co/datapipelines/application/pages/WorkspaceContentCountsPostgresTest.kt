package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.promotion.DesignWorkspaceContent
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.WorkspaceErrorCodes
import co.datapipelines.auth.WorkspaceInUseException
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * #1349 A3 (original line on 409 workspace.in_use): workspace deletion counts the retained Pages site content beside
 * P2's pages and shapes. A site and a content-store binding, retired or not, each count under `sites` and
 * `store_bindings`; zero counts are omitted; a refusal naming any Pages content tells the caller to deactivate, and one
 * naming only other content keeps the existing guidance.
 */
class WorkspaceContentCountsPostgresTest {
    private val jdbc = JdbcTemplate(SharedPostgres.dataSource())
    private val content = DesignWorkspaceContent(jdbc, PromotionStagedVersionRepository(NamedParameterJdbcTemplate(jdbc)))

    @Test
    fun `sites and store bindings count as retained content and zero counts are omitted`() {
        val empty = workspace()
        content.counts(empty) shouldBe emptyMap<String, Int>()

        val bound = workspace()
        val binding = store(bound, retired = false)
        site(bound, "bound", binding)
        site(bound, "unbound", null)
        content.counts(bound) shouldBe mapOf("sites" to 2, "store_bindings" to 1)

        val retired = workspace()
        store(retired, retired = true)
        content.counts(retired) shouldBe mapOf("store_bindings" to 1)
        content.counts(empty) shouldBe emptyMap<String, Int>()
    }

    @Test
    fun `retained Pages content asks for deactivation and other content keeps the existing guidance`() {
        for (key in listOf("pages", "shapes", "sites", "store_bindings")) {
            val refusal = WorkspaceInUseException("acme", mapOf(key to 1, "pipelines" to 2))
            refusal.code shouldBe WorkspaceErrorCodes.IN_USE
            refusal.userMessage shouldBe "Deactivate this workspace to preserve its content."
            refusal.details["counts"] shouldBe mapOf(key to 1, "pipelines" to 2)
        }
        WorkspaceInUseException("acme", mapOf("pipelines" to 2)).userMessage shouldBe
            "This workspace still has content in it. Delete its pipelines, templates and datasources first."
    }

    private fun workspace(): UUID =
        UUID.randomUUID().also {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Counted')", it, "wc-$it") shouldBe 1
        }

    private fun store(
        workspace: UUID,
        retired: Boolean,
    ): UUID =
        UUID.randomUUID().also { binding ->
            jdbc.update(
                "INSERT INTO site_content_stores(workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                    "reader_envelope, writer_envelope, credential_generation, epoch, retired_at) " +
                    "VALUES (?, ?, ?, ?, 1, ?, ?, 1, 0, " + (if (retired) "now()" else "NULL") + ")",
                workspace,
                binding,
                "db-$binding",
                "s_${binding.toString().take(8)}",
                byteArrayOf(1),
                byteArrayOf(2),
            ) shouldBe 1
        }

    private fun site(
        workspace: UUID,
        name: String,
        binding: UUID?,
    ) {
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json, binding_id) " +
                "VALUES (?, ?, ?, false, 1, '{}', '{}', ?)",
            UUID.randomUUID(),
            workspace,
            name,
            binding,
        ) shouldBe 1
    }
}
