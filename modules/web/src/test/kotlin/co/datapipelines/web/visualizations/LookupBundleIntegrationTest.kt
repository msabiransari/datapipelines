package co.datapipelines.web.visualizations

import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.scripting.JsonataEngine
import co.datapipelines.scripting.ScriptLanguage
import co.datapipelines.templates.CitableFacts
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.RepositoryTemplateRegistry
import co.datapipelines.templates.TemplateDraft
import co.datapipelines.templates.TemplateImplementsRepository
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidationException
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardTemplates
import co.datapipelines.visualization.EndUserLookup
import co.datapipelines.visualization.IncomingTemplates
import co.datapipelines.visualization.LookupPreparation
import co.datapipelines.visualization.TemplatePin
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * #1234 — the templates of a lookup-bearing dashboard, exported and resolved over the real registry: the released closure
 * an export carries, and on import what the closure needs, what no document reaches, every refusal before a write, and the
 * order the payloads land in. Two workspaces of one database are the source and the target.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LookupBundleIntegrationTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val actor = UUID.randomUUID()
    private lateinit var templates: TemplateRepository
    private lateinit var imports: TemplateImportService
    private lateinit var bundle: TemplateBundleAdapter

    /** What the last trial was given. */
    private var tried: Trial? = null

    private class Trial(
        val lookup: EndUserLookup,
        val registry: TemplateRegistry,
        val arriving: Set<TemplateRef>,
    )

    @BeforeEach
    fun setUp() {
        tried = null
        SharedPostgres.ownerJdbc.execute("TRUNCATE templates, auth_identity_bindings, auth_identities, users CASCADE")
        listOf(SOURCE to "default", TARGET to "other").forEach { (id, name) ->
            jdbc.jdbcTemplate.execute(
                "INSERT INTO workspaces (id, name, display_name) VALUES ('$id', '$name', '$name') ON CONFLICT DO NOTHING",
            )
        }
        SharedPostgres.insertHumanUser(
            jdbc,
            id = actor,
            email = "u$actor@example.com",
            displayName = "T",
            provider = "google",
            providerSubject = "sub-$actor",
        )
        templates = TemplateRepository(jdbc)
        imports = TemplateImportService(templates, validator(), CitableFacts.NONE, TemplateImplementsRepository(jdbc))
        bundle =
            TemplateBundleAdapter(templates, imports) { _, lookup, registry, arriving ->
                tried = Trial(lookup, registry, arriving)
                LookupPreparation.Ready { null }
            }
    }

    // ---- export -------------------------------------------------------------------------------------------------

    @Test
    fun `an export carries each release of a diamond once, the root first`() {
        diamond()

        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))

        exported.map { it["id"].asText() to it["version"].asInt() } shouldBe
            listOf(ROOT, LEFT, RIGHT, LEAF).map { it.id to it.version }
    }

    @Test
    fun `an export of a closure with an absent or an unreleased version is nothing`() {
        bundle.exportReleased(SOURCE, ROOT) shouldBe null
        create(SOURCE, library(LEAF.id), CreateLifecycle.DRAFT)
        create(SOURCE, sql(ROOT.id, LEAF))
        bundle.exportReleased(SOURCE, ROOT) shouldBe null
    }

    // ---- what the lookup needs --------------------------------------------------------------------------------

    @Test
    fun `a complete bundle is missing nothing and a removed library is named`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))

        open(exported).missing shouldBe null
        val missing = checkNotNull(open(exported.filterNot { it["id"].asText() == LEAF.id }).missing)
        missing.code shouldBe DashboardErrorCodes.DEPENDENCY_NOT_FOUND
        missing.path shouldBe "end_user_lookup.template"
        missing.details shouldBe mapOf("kind" to "template", "name" to LEAF.id, "version" to 1, "status" to "MISSING")
        withClue("a library in either list, and a release stored here, are the same to the closure") {
            open(exported.take(1), exported.drop(1)).missing shouldBe null
            create(TARGET, library(LEAF.id))
            open(exported.filterNot { it["id"].asText() == LEAF.id }).missing shouldBe null
        }
    }

    @Test
    fun `a supplied release does not disguise the target's own draft or discarded version`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        create(TARGET, library(LEAF.id), CreateLifecycle.DRAFT)

        val missing = checkNotNull(open(exported).missing)

        missing.code shouldBe DashboardErrorCodes.RELEASE_DEPENDENCY_NOT_RELEASED
        missing.details["status"] shouldBe "DRAFT"
    }

    @Test
    fun `every copy of a needed release must be that release`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        val leaf = exported.single { it["id"].asText() == LEAF.id }

        withClue("an equal copy is idempotent") { open(exported, listOf(leaf.deepCopy())).missing shouldBe null }
        withClue("a damaged copy is refused wherever it is") {
            conflict { open(exported, listOf(damaged(leaf))) }.details["reason"] shouldBe "hash_mismatch"
        }
        withClue("a different release at the same version") {
            val other = otherRelease(LEAF.id)
            conflict { open(exported, listOf(other)) }.details["target_body_hash"] shouldBe leaf["body_hash"].asText()
        }
        withClue("a stored release with other content") {
            create(TARGET, library(LEAF.id, "<#macro m>other</#macro>"))
            conflict { open(exported) }.details["target_status"] shouldBe "RELEASED"
        }
    }

    // ---- what no document reaches -----------------------------------------------------------------------------

    @Test
    fun `the first unrelated top-level template is named, stored here or damaged alike`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        create(SOURCE, sql("acme/other/extra.sql"))
        val extra = checkNotNull(bundle.exportReleased(SOURCE, TemplateRef("acme/other/extra.sql", 1))).single()

        open(exported).firstUnrelated shouldBe null
        open(exported + listOf(extra, extra.deepCopy())).firstUnrelated shouldBe exported.size
        open(listOf<JsonNode>(damaged(extra)) + exported).firstUnrelated shouldBe 0
        create(TARGET, sql("acme/other/extra.sql"))
        open(exported + listOf(extra)).firstUnrelated shouldBe exported.size
        withClue("an extra in a nested list stays legal") { open(exported, listOf(extra)).firstUnrelated shouldBe null }
        withClue("a bundled visualization's own script is related") {
            open(exported + listOf(extra), transforms = listOf(TemplateRef("acme/other/extra.sql", 1))).firstUnrelated shouldBe null
        }
    }

    // ---- the payloads' own content ------------------------------------------------------------------------------

    @Test
    fun `payload content is judged in the order supplied, over libraries the same bundle brings`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        open(exported).validate()

        val badBody = versionless(sql("acme/other/bad.sql")).put("body", "SELECT \${")
        val damaged = damaged(release(sql("acme/other/extra.sql")))
        withClue("the first in the list wins") {
            shouldThrow<TemplateValidationException> { open(exported, listOf(badBody, damaged)).validate() }
                .code shouldBe PipelineErrorCodes.Template.SYNTAX_ERROR
            conflict { open(exported, listOf(damaged, badBody)).validate() }.details["reason"] shouldBe "hash_mismatch"
        }
        withClue("a malformed version is an error, never an omission") {
            listOf(0, "1", null).forEach { version ->
                val entry = versionless(sql("acme/other/extra.sql")).also { it.replace("version", MAPPER.valueToTree(version)) }
                shouldThrow<DatapipelinesException> { open(exported, listOf(entry)).validate() }
                    .code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
            }
        }
        withClue("two copies of an independent release may not differ either") {
            val one = release(sql("acme/other/twice.sql"))
            val two = release(sql("acme/other/twice.sql", body = "SELECT 2 AS other"), workspace = TARGET, keep = false)
            conflict { open(exported, listOf(one, two)).validate() }
        }
        withClue("nothing was written") { count(TARGET) shouldBe 0 }
    }

    @Test
    fun `an independent payload the target holds differently is refused before a write`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        val extra = release(sql("acme/other/extra.sql"))
        create(TARGET, sql("acme/other/extra.sql"), CreateLifecycle.DRAFT)

        conflict { open(exported, listOf(extra)).validate() }.details["target_status"] shouldBe "DRAFT"
    }

    @Test
    fun `a type the template does not have is refused, its hash equal or its version new`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        val extra = release(sql("acme/other/extra.sql"))
        create(TARGET, sql("acme/other/extra.sql"))
        val html = release(html("acme/other/second.html"))
        val sqlNamesake = versionless(sql("acme/other/second.html"))

        withClue("the stored equal release is fine as it is") { open(exported, listOf(extra)).validate() }
        jdbc.update(
            "UPDATE template_versions v SET type = 'html', dialect = NULL FROM templates t WHERE t.id = v.template_id" +
                " AND t.name = 'acme/other/extra.sql' AND t.workspace_id = :ws",
            mapOf("ws" to TARGET),
        )
        listOf(listOf(extra), listOf(html, sqlNamesake)).forEach { nested ->
            shouldThrow<DatapipelinesException> { open(exported, nested).validate() }
                .code shouldBe PipelineErrorCodes.Template.TYPE_IMMUTABLE
        }
    }

    @Test
    fun `a versionless library may still cure an importer, and answers no exact pin`() {
        create(SOURCE, sql(ROOT.id))
        val root = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        val importer = versionless(sql("acme/other/uses.sql", LEAF))
        val library = versionless(library(LEAF.id))

        val incoming = open(root, listOf(importer, library))
        incoming.validate()
        incoming.mayBring(LEAF) shouldBe true
        incoming.pinOf(LEAF) shouldBe null
        shouldThrow<TemplateValidationException> { open(root, listOf(importer)).validate() }
            .code shouldBe PipelineErrorCodes.Template.IMPORT_NOT_FOUND
        withClue("a lookup's own library must be exact") {
            create(SOURCE, library(LEAF.id))
            create(SOURCE, sql("acme/lookup/second.sql", LEAF))
            val second = TemplateRef("acme/lookup/second.sql", 1)
            val alone = checkNotNull(bundle.exportReleased(SOURCE, second)).take(1)
            checkNotNull(open(alone, listOf(library), lookup = second).missing).details["name"] shouldBe LEAF.id
        }
        withClue("the importer waits for the versionless library") {
            open(root, listOf(importer, library)).land(actor)
            landingOrder(TARGET) shouldBe listOf(ROOT.id to 1, LEAF.id to 1, "acme/other/uses.sql" to 1)
        }
    }

    // ---- the landing ------------------------------------------------------------------------------------------

    @Test
    fun `among ready payloads the earliest supplied lands first, top-level before nested, and an importer waits`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        val extra = release(sql("acme/other/extra.sql"))

        open(exported, listOf(extra)).land(actor)

        withClue("root, left and right wait for the leaf; each lands as soon as it is ready, before the later nested extra") {
            landingOrder(TARGET) shouldBe
                listOf(LEAF.id to 1, LEFT.id to 1, RIGHT.id to 1, ROOT.id to 1, "acme/other/extra.sql" to 1)
        }
    }

    @Test
    fun `two independent versions of one template - the earlier supplied serves, an existing pointer stays`() {
        create(SOURCE, sql(ROOT.id))
        val first = checkNotNull(bundle.exportReleased(SOURCE, ROOT)).single()
        templates.appendReleasedVersion(SOURCE, ROOT.id, sql(ROOT.id, body = "SELECT 2 AS other"), actor)
        val second = checkNotNull(bundle.exportReleased(SOURCE, ROOT.copy(version = 2))).single()

        open(listOf(first), listOf(second)).land(actor)
        templates.findLatest(TARGET, ROOT.id)?.version shouldBe 1
        templates.appendReleasedVersion(SOURCE, ROOT.id, sql(ROOT.id, body = "SELECT 3 AS other"), actor)
        val third = checkNotNull(bundle.exportReleased(SOURCE, ROOT.copy(version = 3))).single()
        open(listOf(third), listOf(second), lookup = ROOT.copy(version = 3)).land(actor)
        templates.findLatest(TARGET, ROOT.id)?.version shouldBe 1
        withClue("reversed, on a target without the template") {
            jdbc.update("DELETE FROM templates WHERE workspace_id = :ws", mapOf("ws" to TARGET))
            open(listOf(second), listOf(first), lookup = ROOT.copy(version = 2)).land(actor)
            templates.findLatest(TARGET, ROOT.id)?.version shouldBe 2
        }
    }

    @Test
    fun `an unresolvable importer gets the import's own refusal`() {
        create(SOURCE, sql(ROOT.id))
        val root = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        val importer = versionless(sql("acme/other/uses.sql", TemplateRef(LEAF.id, 2)))
        val library = versionless(library(LEAF.id))

        val refusal = shouldThrow<TemplateValidationException> { open(root, listOf(importer, library)).land(actor) }

        refusal.code shouldBe PipelineErrorCodes.Template.IMPORT_NOT_FOUND
    }

    // ---- the trial and the scripts ------------------------------------------------------------------------------

    @Test
    fun `the trial reads the bundle, the stored release first, and knows what is still to land`() {
        diamond()
        val exported = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        create(TARGET, library(LEAF.id))
        val incoming = open(exported)

        incoming.prepare(LOOKUP).shouldBeInstanceOf<LookupPreparation.Ready>()

        val trial = checkNotNull(tried)
        trial.lookup shouldBe LOOKUP
        trial.arriving shouldBe setOf(ROOT, LEFT, RIGHT)
        val root = checkNotNull(trial.registry.lookup(ROOT.id, ROOT.version))
        root.bodyHash shouldBe exported.first()["body_hash"].asText()
        root.dialect shouldBe Dialect.POSTGRES
        trial.registry.lookup(LEAF.id, 1)?.createdBy shouldBe actor
        trial.registry.lookup(LEAF.id, 2) shouldBe null
        trial.registry.existsId(LEFT.id) shouldBe true
        trial.registry.existsId("acme/other/none.sql") shouldBe false
    }

    @Test
    fun `a script the bundle brings answers its contract, one stored here answers nothing`() {
        create(SOURCE, sql(ROOT.id))
        val root = checkNotNull(bundle.exportReleased(SOURCE, ROOT))
        val script = script("acme/scripts/shape.jsonata")
        val pin = TemplateRef("acme/scripts/shape.jsonata", 1)
        val incoming = open(root, listOf(script, release(sql("acme/other/extra.sql"))), transforms = listOf(pin))

        incoming.pinOf(pin).shouldBeInstanceOf<TemplatePin.Transform>()
        incoming.mayBring(pin) shouldBe false
        incoming.pinOf(TemplateRef("acme/other/extra.sql", 1)) shouldBe TemplatePin.NotScript(TemplateType.SQL)
        incoming.pinOf(TemplateRef("acme/other/none.sql", 1)) shouldBe null
        incoming.land(actor)
        open(root, listOf(script), transforms = listOf(pin)).pinOf(pin) shouldBe null
    }

    private fun validator() =
        TemplateValidator(
            LibraryResolver { RepositoryTemplateRegistry(templates, CACHE, it) },
            scriptEngines = mapOf(ScriptLanguage.JSONATA to JsonataEngine()),
        )

    // ---- fixtures -----------------------------------------------------------------------------------------------

    private fun open(
        topLevel: List<JsonNode>,
        nested: List<JsonNode> = emptyList(),
        transforms: List<TemplateRef> = emptyList(),
        lookup: TemplateRef = ROOT,
    ): IncomingTemplates = bundle.open(TARGET, DashboardTemplates(lookup, transforms, topLevel, nested))

    private fun conflict(act: () -> Unit): DatapipelinesException =
        shouldThrow<DatapipelinesException>(act).also { it.code shouldBe PipelineErrorCodes.Template.VERSION_CONFLICT }

    /** The leaf, two libraries importing it, and the lookup importing both. */
    private fun diamond() {
        create(SOURCE, library(LEAF.id))
        create(SOURCE, library(LEFT.id, imports = listOf(LEAF)))
        create(SOURCE, library(RIGHT.id, imports = listOf(LEAF)))
        create(SOURCE, sql(ROOT.id, LEFT, RIGHT))
    }

    private fun create(
        workspace: UUID,
        draft: TemplateDraft,
        lifecycle: CreateLifecycle = CreateLifecycle.RELEASED,
    ) = templates.create(workspace, draft, actor, lifecycle, WriteSurface.SESSION)

    /** [draft] released in [workspace] and exported from it; removed again unless [keep]. */
    private fun release(
        draft: TemplateDraft,
        workspace: UUID = SOURCE,
        keep: Boolean = true,
    ): ObjectNode {
        create(workspace, draft)
        val payload = checkNotNull(bundle.exportReleased(workspace, TemplateRef(checkNotNull(draft.id), 1))).first()
        if (!keep) jdbc.update("DELETE FROM templates WHERE workspace_id = :ws", mapOf("ws" to workspace))
        return payload as ObjectNode
    }

    /** Another release numbered like the source's [id], built in the target and removed there. */
    private fun otherRelease(id: String): ObjectNode = release(library(id, "<#macro m>different</#macro>"), TARGET, keep = false)

    private fun versionless(draft: TemplateDraft): ObjectNode =
        MAPPER.createObjectNode().apply {
            put("id", draft.id)
            put("engine", draft.engine)
            put("type", draft.type?.wire)
            draft.dialect?.let { put("dialect", it.wire) }
            put("display_name", draft.displayName)
            put("description", draft.description)
            put("body", draft.body)
            put("is_library", draft.isLibrary)
            val imports = putArray("imports")
            draft.imports.forEach {
                imports
                    .addObject()
                    .put("id", it.id)
                    .put("version", it.version)
                    .put("alias", it.alias)
            }
        }

    private fun damaged(payload: JsonNode): ObjectNode =
        (payload.deepCopy<JsonNode>() as ObjectNode).put("body_hash", "0".repeat(HASH_CHARS))

    private fun script(id: String): ObjectNode {
        val entry =
            """{"templates":[{"id":"$id","type":"jsonata","engine":"none","display_name":"S","description":"S","body":"rows",
            "contract":{"mode":"table","inputs":{"rows":{"kind":"table","columns":[{"name":"a","type":"STRING","nullable":true}]}},
            "output":{"kind":"table","columns":[{"name":"a","type":"STRING","nullable":true}]}},
            "invariants":[],"tests":[{"name":"one","input":{"inputs":{"rows":[]}},"expect":{"output":[]}}]}]}"""
        imports.import(entry, SOURCE, actor)
        return checkNotNull(bundle.exportReleased(SOURCE, TemplateRef(id, 1))).single() as ObjectNode
    }

    private fun landingOrder(workspace: UUID): List<Pair<String, Int>> =
        jdbc.query(
            "SELECT t.name, v.version FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                " WHERE t.workspace_id = :ws ORDER BY v.created_at",
            mapOf("ws" to workspace),
        ) { rs, _ -> rs.getString(1) to rs.getInt(2) }

    private fun count(workspace: UUID): Int =
        jdbc.queryForObject("SELECT count(*) FROM templates WHERE workspace_id = :ws", mapOf("ws" to workspace), Int::class.java) ?: 0

    private fun sql(
        id: String,
        vararg imports: TemplateRef,
        body: String = "SELECT id AS value, name AS display_value FROM people ORDER BY name",
    ) = TemplateDraft(
        id = id,
        type = TemplateType.SQL,
        dialect = Dialect.POSTGRES,
        displayName = id,
        description = "fixture",
        body = body,
        imports = aliased(imports.toList()),
    )

    private fun library(
        id: String,
        body: String = "<#macro m>1 = 1</#macro>",
        imports: List<TemplateRef> = emptyList(),
    ) = sql(id, body = body).copy(isLibrary = true, imports = aliased(imports))

    private fun html(id: String) = sql(id, body = "<p>x</p>").copy(type = TemplateType.HTML, dialect = null)

    private fun aliased(imports: List<TemplateRef>) = imports.mapIndexed { index, ref -> TemplateImport(ref.id, ref.version, "lib$index") }

    private companion object {
        val SOURCE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val TARGET: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000002")
        const val CACHE = 16
        const val HASH_CHARS = 64
        val MAPPER = co.datapipelines.visualization.ArtifactJson.mapper
        val ROOT = TemplateRef("acme/lookup/search.sql", 1)
        val LEFT = TemplateRef("acme/lookup/left.sql", 1)
        val RIGHT = TemplateRef("acme/lookup/right.sql", 1)
        val LEAF = TemplateRef("acme/lookup/leaf.sql", 1)
        val LOOKUP = EndUserLookup(ROOT, "people")
    }
}
