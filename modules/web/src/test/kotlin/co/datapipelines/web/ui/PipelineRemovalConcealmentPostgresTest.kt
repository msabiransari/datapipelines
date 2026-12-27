package co.datapipelines.web.ui

import co.datapipelines.application.pages.DesignPinLookup
import co.datapipelines.pipeline.PageBlockers
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.web.SharedPostgres
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication
import java.util.UUID

/**
 * #1349 C4b: what a person can learn from a blocked removal, from the stored pins to the page. With the visible page pin held
 * fixed, one concealed reference and several of both kinds give the same bytes in all three dialogs, so neither a count nor an
 * identifier of what is hidden can be read from them. A caller who may see the grants gets each one with its two ids.
 */
class PipelineRemovalConcealmentPostgresTest {
    private val jdbc = JdbcTemplate(SharedPostgres.dataSource())
    private val workspace = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val dialogId = UUID.randomUUID()
    private val hidden = mutableListOf<UUID>()

    @BeforeEach
    fun seed() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Pins')", workspace, "rc-$workspace") shouldBe 1
    }

    @Test
    fun `one concealed reference and several give the same dialog, and a caller who may see the grants gets their ids`() {
        val open = page(OPEN)
        val alone = dialogs(pins(grantsVisible = false))
        alone.forEach { it shouldNotContain PROTECTED }
        hidden += page("reports/secret-1")
        val one = dialogs(pins(grantsVisible = false))
        hidden += page("reports/secret-2")
        val shape = shape()
        hidden += shape
        val sites = List(2) { site(it) }
        val grants = sites.map { grant(it, shape) }
        hidden += sites + grants
        val several = dialogs(pins(grantsVisible = false))
        several shouldBe one
        for (html in several) {
            html shouldContain open.toString()
            html shouldContain PROTECTED
            html shouldNotContain "<form"
            for (id in hidden) withClue("a concealed identifier") { html shouldNotContain id.toString() }
        }
        val permitted = pins(grantsVisible = true)
        permitted.concealed shouldBe true
        for (html in dialogs(permitted)) for (id in sites + grants) html shouldContain id.toString()
    }

    private fun pins(grantsVisible: Boolean): PageBlockers =
        DesignPinLookup(jdbc, true, { grantsVisible }) { ReadLens.Only(setOf(OPEN)) }.pins(workspace, PIPELINE, VERSION)

    private fun dialogs(pins: PageBlockers): List<String> =
        listOf(
            "discard" to
                PipelineLifecycleDialogModel.DiscardDialog(dialogId, PIPELINE, VERSION, true, null, emptyList(), pageBlockers = pins),
            "purge" to
                PipelineLifecycleDialogModel.PurgeDialog(dialogId, PIPELINE, VERSION, 0, "v$VERSION", pageBlockers = pins),
            "purge-entity" to
                PipelineLifecycleDialogModel.PurgeEntityDialog(
                    dialogId,
                    PIPELINE,
                    "daily",
                    0,
                    emptyList(),
                    PIPELINE,
                    null,
                    pageBlockers = pins,
                ),
        ).map { (action, dialog) ->
            val exchange =
                JakartaServletWebApplication
                    .buildApplication(MockServletContext())
                    .buildExchange(MockHttpServletRequest(), MockHttpServletResponse())
            val context = WebContext(exchange).withRoles()
            context.setVariable("dlg", dialog)
            context.setVariable("from", "editor")
            engine.process("partials/pipeline-lifecycle-$action", context)
        }

    private fun page(name: String): UUID {
        val id = UUID.randomUUID()
        jdbc.update("INSERT INTO pages(id, workspace_id, name, next_version) VALUES (?, ?, ?, 2)", id, workspace, name) shouldBe 1
        version("page_versions", id, """[{"family":"pipeline","name":"$PIPELINE","version":$VERSION}]""")
        return id
    }

    private fun shape(): UUID {
        val id = UUID.randomUUID()
        jdbc.update("INSERT INTO shapes(id, workspace_id, name, next_version) VALUES (?, ?, 'Granted', 2)", id, workspace) shouldBe 1
        version("shape_versions", id, "[]")
        return id
    }

    private fun version(
        table: String,
        id: UUID,
        pins: String,
    ) {
        jdbc.update(
            "INSERT INTO $table(workspace_id, object_id, version, status, schema_format, body_json, body_hash, pins_json, " +
                "requirements_json, created_by, released_at, released_by) VALUES (?, ?, 1, 'RELEASED', 1, '{}'::jsonb, ?, ?::jsonb, " +
                "'[]'::jsonb, ?, now(), ?)",
            workspace,
            id,
            "b".repeat(64),
            pins,
            actor,
            actor,
        ) shouldBe 1
    }

    private fun site(index: Int): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, ?, false, 1, '{}'::jsonb, '{}'::jsonb)",
            id,
            workspace,
            "rc-$index-${workspace.toString().take(8)}",
        ) shouldBe 1
        return id
    }

    private fun grant(
        site: UUID,
        shape: UUID,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO site_exposure_grants VALUES (?, ?, ?, '[]', NULL, ?, 1, '[]', ?::jsonb, '{}', 'anonymous', false, 1)",
            workspace,
            site,
            id,
            shape,
            """{"family":"pipeline","name":"$PIPELINE","version":$VERSION}""",
        ) shouldBe 1
        return id
    }

    private companion object {
        const val PIPELINE = "reports/daily"
        const val VERSION = 3
        const val OPEN = "reports/open"
        const val PROTECTED = "A protected reference prevents this change."
        val engine =
            SpringTemplateEngine().apply {
                setTemplateResolver(
                    ClassLoaderTemplateResolver().apply {
                        prefix = "templates/"
                        suffix = ".html"
                        characterEncoding = "UTF-8"
                    },
                )
            }
    }
}
