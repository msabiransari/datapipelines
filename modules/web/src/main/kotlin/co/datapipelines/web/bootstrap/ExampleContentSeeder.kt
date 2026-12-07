package co.datapipelines.web.bootstrap

import co.datapipelines.auth.WorkspaceContentSeeder
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.persistence.FailureShape
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.config.RequestLimitsProperties
import co.datapipelines.web.parameters.ParameterSetTransferService
import co.datapipelines.web.pipelines.PipelineImportService
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** A malformed or unreadable examples file — a refused startup, same shape as `ConfigValidator`'s. */
class ExampleContentFileException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The D9 seeder (sample-data design §6.1): imports the configured example templates, parameter
 * sets and pipelines into the `demo` workspace when startup CREATES it ([co.datapipelines.auth.DemoWorkspaceSeeder],
 * configuration.md §3.18 `examples-file`), as the system actor; an existing workspace is not
 * reseeded. It imports **through the same import services the REST endpoints use** — so §12
 * validation, id handling and error codes are identical on both paths.
 *
 * ## File shape (`datapipelines.bootstrap.examples-file`)
 * ```json
 * { "templates": [ <template draft>, ... ], "parameter_sets": [ <set document>, ... ],
 *   "pipelines": [ <pipeline json>, ... ] }
 * ```
 * `templates` entries are exactly the `POST /api/v1/templates/import` array elements and
 * `pipelines` entries exactly a `POST /api/v1/pipelines/import` body; the three arrays are
 * optional. A `parameter_sets` entry is the authored set document (`name` + body, #374); the
 * seeder wraps it into the `POST /api/v1/parameter-sets/import` body per workspace
 * ([ParameterSetFixture] — the id, version and hash are the seeder's, never the file's).
 *
 * The configured value is a comma-separated LIST of files (one per sample-data family — see
 * [BootstrapProperties]). Every file is read and structurally checked at construction; seeding
 * then runs ALL templates (file by file, in declared order), then ALL parameter sets, then ANY
 * pipeline: a set's selector pins and a pipeline's node resolve their templates at save time, and
 * the families' templates are disjoint by contract.
 *
 * ## Two different failure moments, both loud
 * The files are read and structurally checked **in the constructor**, i.e. while the context is
 * building — a typo in a mounted file fails startup before anything is seeded. Content
 * validation is the import services' job and therefore happens at seeding time, when startup
 * creates `demo`; a fixture that references a datasource this deployment lacks fails that
 * seeding, and the startup with it. That is deliberate (the
 * [co.datapipelines.auth.WorkspaceContentSeeder] contract): a `demo` workspace silently missing
 * its examples is indistinguishable from a seeded one.
 *
 * ## The `requires_datasources` gate (089 §E)
 * A file may declare top-level `"requires_datasources": ["sample-lake", …]`: the seeder then
 * seeds that file's content for a workspace ONLY when every named datasource is registered and
 * visible to it (a global datasource is visible to every workspace). An absent key is no gate —
 * the pre-089 behaviour, which the two original families keep. The gate exists because the fail
 * above is REAL: 088 found that a lake pipeline in a file the deployment mounts without the
 * lake family would fail the seeding, so the file travels with the demo profile that
 * registers its datasource and the gate makes a partial family selection (`--demo nyc` alone)
 * skip the file instead of breaking on it. A skipped file is logged, never silent — and a file
 * whose gate PASSES still fails loudly on any genuinely broken reference, exactly as before.
 *
 * ## Each entry is held to the request cap (#523 D54)
 * The REST import refuses a body over `datapipelines.web.max-request-bytes` before any parser
 * reads it, so an entry this seeder hands to the same import service is held to the same cap:
 * the UTF-8 bytes of ONE entry as the seeder serializes it for import — one pipeline's import
 * body, one parameter set's import envelope, one template's element of the templates envelope.
 * Exactly the cap passes, as on REST. An entry over it is refused at construction, with the
 * file's other structural refusals, so no over-cap entry reaches an import service. The file's
 * total size and the one templates envelope (this seeder's own batching) are not capped. The
 * cap is the [RequestLimitsProperties] bean the request filter reads, never a second read of
 * the key. The refusal names the file, the kind, the entry, its size and the limit — never any
 * of the entry's content.
 */
class ExampleContentSeeder(
    properties: BootstrapProperties,
    private val pipelineImportService: PipelineImportService,
    private val templateImportService: TemplateImportService,
    private val parameterSetImportService: ParameterSetTransferService,
    private val datasources: DatasourceRegistry,
    private val requestLimits: RequestLimitsProperties,
) : WorkspaceContentSeeder {
    private val log = LoggerFactory.getLogger(ExampleContentSeeder::class.java)

    // NOT a constructor parameter: Spring injects the app's servlet ObjectMapper into an
    // ObjectMapper-typed parameter even when it has a default (guarded by
    // ObjectMapperDefaultParameterKonsistTest). Declared before `content`, which uses it.
    private val mapper: ObjectMapper = ObjectMapper()

    /** Empty when no examples file is configured — the seeder is then a deliberate no-op. */
    private val contents: List<Content> = properties.examplesPaths().map(::load)

    /**
     * The pipelines THIS deployment's examples files would seed into [workspaceId] — the same
     * files, the same §089 gate, evaluated exactly as [seed] evaluates it — as names plus
     * whether the file's gate names a visible LAKE-dialect datasource (#224: the lake family's
     * endpoints pay S3 egress per run, so the demo endpoint seeder publishes them only when
     * the per-key request budget stands behind them).
     *
     * The demo endpoint seeder consumes this so its wanted-path set is derived from the ONE
     * loader, never from a second parsing of the files that could drift from what [seed]
     * actually seeded.
     */
    fun seedablePipelines(workspaceId: UUID): List<SeedablePipeline> {
        val eligible = eligibleContents(workspaceId)
        return eligible.flatMap { examples ->
            val lakeBacked =
                examples.requiresDatasources.any { name ->
                    datasources.getVisible(name, workspaceId)?.dialect == Dialect.LAKE
                }
            examples.pipelines.map { SeedablePipeline(name = it.name, lakeBacked = lakeBacked) }
        }
    }

    /** The files whose gate passes for [workspaceId] — the exact filter [seed] acts on, logged the same way. */
    private fun eligibleContents(workspaceId: UUID): List<Content> =
        contents.filter { examples ->
            val missing = examples.requiresDatasources.filter { datasources.getVisible(it, workspaceId) == null }
            if (missing.isNotEmpty()) {
                log.info(
                    "event=workspace.examples_gate_skipped workspace_id={} file={} missing_datasources={} " +
                        "message=\"the file declares requires_datasources and not every named datasource is " +
                        "registered and visible; its content is not seeded\"",
                    workspaceId,
                    examples.source,
                    missing.joinToString(","),
                )
            }
            missing.isEmpty()
        }

    override fun seed(
        workspaceId: UUID,
        userId: UUID,
    ) {
        if (contents.isEmpty()) return
        // The requires_datasources gate (089 §E), evaluated per workspace at SEED time — a
        // datasource registered after boot still counts for the next workspace provisioned.
        val eligible = eligibleContents(workspaceId)
        // All templates across all files first, then all pipelines: a pipeline in the second
        // family may reference a template seeded from the first, and §12 resolves templates at
        // save time. File order is the configured order (BootstrapProperties).
        eligible.forEach { examples ->
            examples.templatesBody?.let { body ->
                reporting(workspaceId, userId, kind = "templates", fixture = examples.templateIds.joinToString(",")) {
                    templateImportService.import(body, workspaceId, userId)
                }
            }
        }
        eligible.forEach { examples ->
            examples.parameterSets.forEach { fixture ->
                reporting(workspaceId, userId, kind = "parameter_set", fixture = fixture.name) {
                    parameterSetImportService.import(fixture.envelope(workspaceId, mapper), workspaceId, userId)
                }
            }
        }
        eligible.forEach { examples ->
            examples.pipelines.forEach { fixture ->
                reporting(workspaceId, userId, kind = "pipeline", fixture = fixture.name) {
                    pipelineImportService.import(fixture.body, workspaceId, userId)
                }
            }
        }
        log.info(
            "event=workspace.examples_seeded workspace_id={} files={} templates={} parameter_sets={} pipelines={}",
            workspaceId,
            eligible.size,
            eligible.sumOf { it.templateIds.size },
            eligible.sumOf { it.parameterSets.size },
            eligible.sumOf { it.pipelines.size },
        )
    }

    /**
     * Makes the refusal legible without softening it (021/F1 residual, reported by 042 as T63).
     *
     * A fixture the deployment cannot import fails the seeding of `demo`, and the startup with it —
     * deliberately (the [co.datapipelines.auth.WorkspaceContentSeeder] contract). When this seeder
     * still ran at a personal workspace's first login, what the operator saw was a bare 500 with
     * nothing to grep: the support report "I can't log in" had no event behind it. So every
     * import this seeder performs is bracketed with the structured counterpart of the success
     * line, carrying the workspace, the user, the fixture and the catalogued code, and then
     * **rethrows unchanged** — this adds a log line, not a recovery.
     *
     * [fixture] is one pipeline's name, or — because templates travel as the single §8.8
     * `{"templates":[...]}` body a REST caller would send, and that call is atomic from here —
     * the ids of the envelope the failure came from.
     *
     * `TooGenericExceptionCaught` is suppressed deliberately: the point is that EVERY way an
     * import can fail becomes greppable. Narrowing the catch would silently return the
     * unlogged 500 for whichever failure the list forgot, which is the defect being fixed.
     */
    @Suppress("TooGenericExceptionCaught") // the log line must not narrow what the refusal reports — see KDoc
    private fun <T> reporting(
        workspaceId: UUID,
        userId: UUID,
        kind: String,
        fixture: String,
        importing: () -> T,
    ): T =
        try {
            importing()
        } catch (e: Exception) {
            log.error(
                "event=workspace.examples_seed_failed workspace_id={} user_id={} fixture_kind={} fixture={} " +
                    "error_code={} error={} sql_state={}",
                workspaceId,
                userId,
                kind,
                fixture,
                errorCode(e),
                FailureShape.cause(e),
                FailureShape.sqlState(e),
            )
            throw e
        }

    /** The §13 code when the failure carries one, else the type — never "unknown". */
    private fun errorCode(e: Exception): String = (e as? DatapipelinesException)?.code ?: e.javaClass.simpleName

    /**
     * Reads and structurally checks the file. `ThrowsCount` is suppressed for the reason the
     * bootstrap datasources reader gives: each throw is a different refusal with a different
     * remedy (unreadable / bad JSON / not an object / wrong field type / nothing to seed), and
     * this message is all the operator gets to work from.
     */
    @Suppress("ThrowsCount")
    private fun load(path: Path): Content {
        val text =
            try {
                Files.readString(path)
            } catch (e: java.io.IOException) {
                throw ExampleContentFileException("Bootstrap examples file '$path' could not be read: ${e.message}", e)
            }
        val tree =
            try {
                mapper.readTree(text)
            } catch (e: com.fasterxml.jackson.core.JacksonException) {
                throw ExampleContentFileException("Bootstrap examples file '$path' is not valid JSON: ${e.originalMessage}", e)
            }
        if (tree !is ObjectNode) {
            throw ExampleContentFileException("Bootstrap examples file '$path' must be a JSON object.")
        }
        val templates = arrayAt(tree, "templates", path)
        val pipelines = arrayAt(tree, "pipelines", path)
        val parameterSets = arrayAt(tree, "parameter_sets", path)
        if (templates == null && pipelines == null && parameterSets == null) {
            throw ExampleContentFileException(
                "Bootstrap examples file '$path' declares none of 'templates', 'parameter_sets' or 'pipelines' — unset " +
                    "datapipelines.bootstrap.examples-file to turn example seeding off instead.",
            )
        }
        val content =
            Content(
                source = path.toString(),
                requiresDatasources = requiresDatasourcesAt(tree, path),
                // PRESENT-but-empty is a deployment saying "seed no templates", and is why the
                // refusal above tests presence, not size (021/F7: an explicitly empty array was
                // normalized to absent and then reported as a file declaring neither array — a
                // factually wrong diagnosis of valid input). Empty means no import call, not a
                // call with an empty body: the import services own their own emptiness rules.
                templatesBody =
                    templates
                        ?.takeIf { !it.isEmpty }
                        ?.let { mapper.writeValueAsString(mapper.createObjectNode().set<ObjectNode>("templates", it)) },
                templateIds = templates?.map { it.get("id")?.asText() ?: UNNAMED }.orEmpty(),
                parameterSets = parameterSets?.mapIndexed { index, node -> ParameterSetFixture.parse(node, index, path) }.orEmpty(),
                pipelines =
                    pipelines?.mapIndexed { index, node ->
                        Fixture(name = node.get("name")?.asText() ?: "pipelines[$index]", body = mapper.writeValueAsString(node))
                    } ?: emptyList(),
            )
        requireEntriesWithinCap(path, templates, content)
        return content
    }

    /**
     * D54: each entry's import bytes against the request cap, before any import can run. A
     * parameter set's envelope is measured for a fixed workspace: its length is the same for
     * every workspace, because the id it carries is a UUID of fixed length.
     */
    private fun requireEntriesWithinCap(
        path: Path,
        templates: JsonNode?,
        content: Content,
    ) {
        templates?.forEachIndexed { index, element ->
            val name = element.get("id")?.takeIf { it.isTextual }?.asText() ?: "templates[$index]"
            requireWithinCap(path, kind = "template", name = name, body = mapper.writeValueAsString(element))
        }
        content.parameterSets.forEach { fixture ->
            requireWithinCap(path, kind = "parameter_set", name = fixture.name, body = fixture.envelope(MEASURING_WORKSPACE, mapper))
        }
        content.pipelines.forEach { fixture -> requireWithinCap(path, kind = "pipeline", name = fixture.name, body = fixture.body) }
    }

    private fun requireWithinCap(
        path: Path,
        kind: String,
        name: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8).size.toLong()
        val cap = requestLimits.maxRequestBytes
        if (bytes > cap) {
            throw ExampleContentFileException(
                "Bootstrap examples file '$path' $kind '$name' is $bytes bytes as an import body, over the limit of $cap bytes " +
                    "set by $MAX_REQUEST_BYTES_KEY: the REST import refuses a body over that limit, so the file is " +
                    "refused at startup. Shrink the entry or raise $MAX_REQUEST_BYTES_KEY.",
            )
        }
    }

    /** The field as an array node when it is DECLARED (empty or not), null when absent. */
    private fun arrayAt(
        tree: ObjectNode,
        field: String,
        path: Path,
    ): JsonNode? {
        val node = tree.get(field) ?: return null
        if (!node.isArray) throw ExampleContentFileException("Bootstrap examples file '$path' field '$field' must be an array.")
        return node
    }

    /**
     * The 089 §E gate's datasource names, or an empty list when the file declares none (absent
     * key = no gate — the pre-089 behaviour). A declared-but-empty array is a gate nothing can
     * fail, which is what the file literally says, so it is kept rather than refused. A
     * non-array, or an entry that is not a string, is a malformed file — refused at startup.
     */
    private fun requiresDatasourcesAt(
        tree: ObjectNode,
        path: Path,
    ): List<String> {
        val node = arrayAt(tree, "requires_datasources", path) ?: return emptyList()
        return node.map { element ->
            if (!element.isTextual) {
                throw ExampleContentFileException(
                    "Bootstrap examples file '$path' field 'requires_datasources' entries must be strings.",
                )
            }
            element.asText()
        }
    }

    /** One pipeline fixture: the body handed to the import service, and the name a failure names. */
    private class Fixture(
        val name: String,
        val body: String,
    )

    /**
     * One seeded pipeline as the demo endpoint seeder sees it: its name (the portable identity)
     * and whether the file it ships in names a visible LAKE-dialect datasource in its gate.
     */
    data class SeedablePipeline(
        val name: String,
        val lakeBacked: Boolean,
    )

    /** The import request bodies, derived once at startup so seeding is pure string handoff. */
    private class Content(
        /** The file this content came from — the gate's skip line names it. */
        val source: String,
        /** The 089 §E gate: datasource names that must all be registered and visible to seed. */
        val requiresDatasources: List<String>,
        val templatesBody: String?,
        val templateIds: List<String>,
        val parameterSets: List<ParameterSetFixture>,
        val pipelines: List<Fixture>,
    )

    private companion object {
        /** A fixture that names itself nothing still has to be nameable in a failure line. */
        const val UNNAMED = "<unnamed>"

        /** The key whose bean value bounds each entry (D54) — named in the refusal, read only through the bean. */
        const val MAX_REQUEST_BYTES_KEY = "datapipelines.web.max-request-bytes"

        /** Any fixed workspace: a parameter set envelope's length does not depend on which. */
        val MEASURING_WORKSPACE: UUID = UUID(0L, 0L)
    }
}
