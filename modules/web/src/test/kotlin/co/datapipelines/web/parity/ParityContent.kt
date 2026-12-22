package co.datapipelines.web.parity

import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetJson
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineSerializer
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.ScriptContract
import co.datapipelines.templates.ScriptTestCase
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.Dialect
import co.datapipelines.visualization.ArtifactJson
import co.datapipelines.visualization.BodyCodec
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import java.sql.DriverManager
import java.util.UUID

/**
 * Writes authored releases of the six families straight into one [ParityDeployment]'s tables: fixed ids, fixed release
 * times, and each hash from the family's own repository. It goes around every promotion path, so the content the two sides
 * of the comparison start from is the same rows.
 */
internal class ParityContent(
    private val parityServer: ParityDeployment,
) {
    private val jdbc = parityServer.jdbc

    fun people() {
        SharedPostgres.insertHumanUser(
            jdbc,
            id = ACTOR,
            email = "u${UUID.randomUUID()}@example.com",
            displayName = "T",
            provider = "google",
            providerSubject = "u${UUID.randomUUID()}@example.com",
        )
    }

    fun workspace(
        id: UUID,
        name: String,
    ) {
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, :name, :actor)",
            mapOf("id" to id, "name" to name, "actor" to ACTOR),
        )
    }

    /** An H2 datasource with the two small tables the selector and the lookup read, visible to [workspace]. */
    fun datasource(workspace: UUID) {
        val url = "jdbc:h2:mem:parity_${System.identityHashCode(parityServer)};DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
        DriverManager.getConnection(url, "sa", "sa").use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE regions (v VARCHAR(10), d VARCHAR(40))")
                it.execute("INSERT INTO regions VALUES ('EMEA', 'Europe'), ('APAC', 'Asia')")
            }
        }
        parityServer.bean<DatasourceRegistry>().save(
            Datasource(name = DATASOURCE, displayName = "Parity", dialect = Dialect.H2, jdbcUrl = url, username = "sa", secret = "sa"),
            ACTOR,
        )
        grant(workspace)
    }

    fun grant(workspace: UUID) {
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (:name, :ws, :actor)" +
                " ON CONFLICT DO NOTHING",
            mapOf("name" to DATASOURCE, "ws" to workspace, "actor" to ACTOR),
        )
    }

    @Suppress("LongParameterList") // a template version's own columns
    fun template(
        workspace: UUID,
        name: String,
        version: Int,
        body: String,
        library: Boolean = false,
        imports: List<Pair<String, Int>> = emptyList(),
        script: ScriptColumns? = null,
    ) {
        val importsJson =
            imports.joinToString(",", "[", "]") { (id, v) -> """{"id":"$id","version":$v,"alias":"lib","key":"$id@$v"}""" }
        val engine = if (script == null) "freemarker" else "none"
        val dialect = if (script == null) "H2" else null
        val hash =
            parityServer.bean<TemplateRepository>().computeBodyHash(
                engine,
                dialect,
                library,
                importsJson,
                body,
                script?.contract,
                script?.invariants,
                script?.tests,
            )
        jdbc.update(
            "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by)" +
                " VALUES (:id, :name, :name, 'parity', NULL, :ws, :actor) ON CONFLICT (workspace_id, name) DO NOTHING",
            mapOf("id" to idOf(workspace, name), "name" to name, "ws" to workspace, "actor" to ACTOR),
        )
        jdbc.update(
            "INSERT INTO template_versions (template_id, version, engine, type, dialect, is_library, imports_json, body, contract_json," +
                " invariants_json, tests_json, status, body_hash, created_by, released_by, released_at)" +
                " VALUES (:id, :version, :engine, :type, :dialect, :library, CAST(:imports AS jsonb), :body, CAST(:contract AS jsonb)," +
                " CAST(:invariants AS jsonb), CAST(:tests AS jsonb), 'RELEASED', :hash, :actor, :actor, CAST(:at AS timestamptz))",
            mapOf(
                "id" to idOf(workspace, name),
                "version" to version,
                "engine" to engine,
                "type" to if (script == null) "sql" else "jsonata",
                "dialect" to dialect,
                "library" to library,
                "imports" to importsJson,
                "body" to body,
                "contract" to script?.contract,
                "invariants" to script?.invariants,
                "tests" to script?.tests,
                "hash" to hash,
                "actor" to ACTOR,
                "at" to RELEASED_AT,
            ),
        )
        serve("templates", idOf(workspace, name), version)
    }

    /** A script template's blocks, held in the form a save stores them in. */
    class ScriptColumns(
        contract: String,
        val invariants: String,
        tests: String,
    ) {
        private val parsed = ScriptBlocks.mapper.readValue(contract, ScriptContract::class.java)
        val contract: String = checkNotNull(ScriptBlocks.writeContract(parsed))
        val tests: String =
            checkNotNull(ScriptBlocks.writeTests(ScriptBlocks.mapper.readValue(tests, Array<ScriptTestCase>::class.java).toList(), parsed))
    }

    /** A learned fact, and [template]'s release [version] citing it (`implements`, outside the hash). */
    fun implementedFact(
        workspace: UUID,
        template: String,
        version: Int,
    ) {
        jdbc.update(
            "INSERT INTO learned_facts (id, scope, workspace_id, datasource_name, kind, fact, refs_json, trust, schema_fingerprint," +
                " recorded_by, recorded_via, recorded_in) VALUES (:id, 'WORKSPACE', :ws, :ds, 'definition'," +
                " 'A day is rainy at 2.5 mm', CAST('[{\"table\":\"regions\"}]' AS jsonb), 'asserted', 'f', :actor, 'session', :ws)",
            mapOf("id" to FACT, "ws" to workspace, "ds" to DATASOURCE, "actor" to ACTOR),
        )
        jdbc.update(
            "INSERT INTO template_implements (template_id, version, fact_id) VALUES (:id, :version, :fact)",
            mapOf("id" to idOf(workspace, template), "version" to version, "fact" to FACT),
        )
    }

    /** One release of a pipeline; [bodyName] is the name the release bears when the object was named otherwise since. */
    fun pipeline(
        workspace: UUID,
        name: String,
        version: Int,
        nodes: String,
        callerOutput: String? = null,
        bodyName: String = name,
        parameters: String = "{}",
    ) {
        val body =
            PipelineSerializer().write(
                PipelineDeserializer().readOrThrow(
                    """{"schema_version":1,"name":"$bodyName","display_name":"$name","description":"v$version",""" +
                        """"parameters":$parameters,"settings":{"tempdb":{"engine":"H2","config":{}}},"nodes":$nodes}""",
                ),
            )
        jdbc.update(
            "INSERT INTO pipelines (id, name, display_name, description, owner_id, current_version, workspace_id)" +
                " VALUES (:id, :name, :name, 'parity', :actor, NULL, :ws) ON CONFLICT (workspace_id, name) DO NOTHING",
            mapOf("id" to idOf(workspace, name), "name" to name, "actor" to ACTOR, "ws" to workspace),
        )
        jdbc.update(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at," +
                " caller_output_json) VALUES (:id, :version, CAST(:body AS jsonb), :hash, 'RELEASED', :actor, :actor," +
                " CAST(:at AS timestamptz), CAST(:output AS jsonb))",
            mapOf(
                "id" to idOf(workspace, name),
                "version" to version,
                "body" to body,
                "hash" to parityServer.bean<PipelineRepository>().computeBodyHash(body),
                "actor" to ACTOR,
                "at" to RELEASED_AT,
                "output" to callerOutput,
            ),
        )
        serve("pipelines", idOf(workspace, name), version)
    }

    fun parameterSet(
        workspace: UUID,
        name: String,
        version: Int,
        json: String,
    ) {
        val body = ParameterSetJson.mapper.readValue(json, ParameterSetBody::class.java)
        artifact(
            "parameter_set",
            workspace,
            name to body.displayName,
            version,
            ParameterSetJson.writeBody(body),
            parityServer.bean<ParameterSetRepository>().computeBodyHash(body),
        )
    }

    fun visualization(
        workspace: UUID,
        name: String,
        version: Int,
        json: String,
    ) {
        val body = ArtifactJson.mapper.readValue(json, VisualizationBody::class.java)
        val hash = parityServer.bean<VisualizationRepository>().computeBodyHash(body)
        artifact("visualization", workspace, name to body.displayName, version, BodyCodec.Visualization.write(body), hash)
    }

    fun dashboard(
        workspace: UUID,
        name: String,
        version: Int,
        json: String,
    ) {
        val body = ArtifactJson.mapper.readValue(json, DashboardBody::class.java)
        val hash = parityServer.bean<DashboardRepository>().computeBodyHash(body)
        artifact("dashboard", workspace, name to body.displayName, version, BodyCodec.Dashboard.write(body), hash)
    }

    @Suppress("LongParameterList") // one family table's columns
    private fun artifact(
        family: String,
        workspace: UUID,
        names: Pair<String, String>,
        version: Int,
        body: String,
        hash: String,
    ) {
        val (name, displayName) = names
        jdbc.update(
            "INSERT INTO ${family}s (id, workspace_id, name, display_name, current_version, created_by)" +
                " VALUES (:id, :ws, :name, :display, NULL, :actor) ON CONFLICT (workspace_id, name) DO NOTHING",
            mapOf("id" to idOf(workspace, name), "ws" to workspace, "name" to name, "display" to displayName, "actor" to ACTOR),
        )
        jdbc.update(
            "INSERT INTO ${family}_versions (${family}_id, version, body_json, status, body_hash, created_by, released_by, released_at)" +
                " VALUES (:id, :version, CAST(:body AS jsonb), 'RELEASED', :hash, :actor, :actor, CAST(:at AS timestamptz))",
            mapOf(
                "id" to idOf(workspace, name),
                "version" to version,
                "body" to body,
                "hash" to hash,
                "actor" to ACTOR,
                "at" to RELEASED_AT,
            ),
        )
        serve("${family}s", idOf(workspace, name), version)
    }

    /** One route with one release of it pinning [pipeline] at [pipelineVersion]. */
    fun endpoint(
        workspace: UUID,
        route: Pair<String, String>,
        pipeline: String,
        pipelineVersion: Int = 1,
    ) {
        val (method, path) = route
        val id = idOf(workspace, "$method $path")
        jdbc.update(
            "INSERT INTO published_endpoints (id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, description," +
                " is_enabled, created_by) VALUES (:id, :ws, :path, :method, :pipeline, 30, 'parity', TRUE, :actor)",
            mapOf(
                "id" to id,
                "ws" to workspace,
                "path" to path,
                "method" to method,
                "pipeline" to idOf(workspace, pipeline),
                "actor" to ACTOR,
            ),
        )
        val body = EndpointVersionBody(pipeline, pipelineVersion, timeoutSeconds = 30, description = "parity")
        jdbc.update(
            "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version, timeout_seconds," +
                " description, body_hash, released_at, released_by, created_by) VALUES (:id, 1, 'RELEASED', :pipeline," +
                " :pipelineVersion, 30, 'parity', :hash, CAST(:at AS timestamptz), :actor, :actor)",
            mapOf(
                "id" to id,
                "pipeline" to pipeline,
                "pipelineVersion" to pipelineVersion,
                "hash" to parityServer.bean<PublishedEndpointVersionRepository>().hashOf(body),
                "at" to RELEASED_AT,
                "actor" to ACTOR,
            ),
        )
        serve("published_endpoints", id, 1)
    }

    /** The scan row and one resolved lake position of a release, as the release's own scan writes them. */
    fun lakeReference(
        workspace: UUID,
        pipeline: String,
        template: String,
    ) {
        val identity = mapOf("ws" to workspace, "id" to idOf(workspace, pipeline), "name" to pipeline, "template" to template)
        jdbc.update(
            "INSERT INTO lake_reference_scans (workspace_id, family, entity_id, version, name, status, scanner_version)" +
                " VALUES (:ws, 'pipeline', :id, 1, :name, 'exact', 1)",
            identity,
        )
        jdbc.update(
            "INSERT INTO lake_table_references (workspace_id, family, entity_id, version, ordinal, node_id, template_id," +
                " template_version, datasource_name, written_schema, written_table, resolved, namespace, table_name, statement_index)" +
                " VALUES (:ws, 'pipeline', :id, 1, 0, 'read', :template, 1, '$DATASOURCE', 'raw', 'trips', TRUE, ARRAY['raw'], 'trips', 0)",
            identity,
        )
    }

    private fun serve(
        table: String,
        id: UUID,
        version: Int,
    ) {
        jdbc.update("UPDATE $table SET current_version = :version WHERE id = :id", mapOf("version" to version, "id" to id))
    }

    companion object {
        const val DATASOURCE = "parity_ds"
        const val RELEASED_AT = "2026-12-01T00:00:00Z"
        val ACTOR: UUID = UUID.fromString("00000000-0000-4000-8000-000000001290")
        val FACT: UUID = UUID.fromString("00000000-0000-4000-8000-00000000fac7")

        /** The same id for the same object on both sides of the comparison. */
        fun idOf(
            workspace: UUID,
            name: String,
        ): UUID = UUID.nameUUIDFromBytes("$workspace/$name".toByteArray())
    }
}
