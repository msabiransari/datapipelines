package co.datapipelines.web.datasources

import co.datapipelines.application.datasources.DatasourceCreateService
import co.datapipelines.application.datasources.DatasourceUpdateService
import co.datapipelines.application.semantics.FactEnrichment
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.ColumnInfo
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceProperties
import co.datapipelines.datasources.DatasourceReference
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DeleteResult
import co.datapipelines.datasources.MetadataTargetForbiddenException
import co.datapipelines.datasources.MetadataTargetReason
import co.datapipelines.datasources.ParameterSetDatasourceReference
import co.datapipelines.datasources.TableInfo
import co.datapipelines.datasources.TestResult
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant
import java.util.UUID

/**
 * §9 over a mocked registry — including the redaction guard (gate C falsification target): no
 * response body may ever contain the password, which this test asserts against the **serialized**
 * JSON, not the Kotlin map.
 */
class DatasourcesControllerTest {
    /** D-R7: registration grants the datasource to its own workspace in the same breath. */
    private val grants = mockk<co.datapipelines.datasources.DatasourceGrantRepository>(relaxed = true)

    private val registry = mockk<DatasourceRegistry>()
    private val workspaceService = mockk<co.datapipelines.auth.WorkspaceService>(relaxed = true)
    private val rules =
        co.datapipelines.web.datasources
            .DatasourceWorkspaceRules(workspaceService, co.datapipelines.auth.WorkspacesProperties())

    // 068: create is DatasourceCreateService's, and the controller calls it. The service is built
    // over the SAME registry and the SAME rules instance the assembled application wires — a
    // mocked service here would test that the controller delegates and nothing about what
    // `POST /api/v1/datasources` actually does.
    private val registrations = DatasourceCreateService(registry, rules::resolveCreateBinding, grants)
    private val controller =
        DatasourcesController(
            registry,
            rules,
            registrations,
            DatasourceUpdateService(registry, rules),
            co.datapipelines.web.EVERYTHING_LENS,
        )
    private val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()

    private fun datasource() =
        Datasource(
            name = "pg-prod",
            displayName = "Production Postgres",
            dialect = Dialect.POSTGRES,
            jdbcUrl = "jdbc:postgresql://db:5432/app",
            username = "readonly",
            secret = null,
            properties = DatasourceProperties(hikari = mapOf("maximumPoolSize" to 10), jdbc = mapOf("sslmode" to "verify-full")),
        )

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    private fun authenticate(superAdmin: Boolean = true) {
        val principal =
            AuthenticatedPrincipal(
                userId,
                "a@b.c",
                "A",
                AuthMethod.OIDC,
                workspace = WorkspaceContext(workspaceId, "acme", WorkspaceRole.WORKSPACE_ADMIN),
                superAdmin = superAdmin,
            )
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private val createBody =
        mapper.readTree(
            """{"name":"pg-prod","display_name":"Production Postgres","dialect":"POSTGRES",
               "jdbc_url":"jdbc:postgresql://db:5432/app","username":"readonly","password":"s3cret",
               "properties":{"hikari":{"maximumPoolSize":10},"jdbc":{"sslmode":"verify-full"}}}""",
        )

    @Test
    fun `create takes the credential block, and the response carries the kind but never the secret`() {
        // §3.4 over REST — the twin of the MCP case in DatasourcesCreateToolTest. Both entry
        // points go through the same binder and the same service (049's rule), so what is asserted
        // here is the REST projection: `credential.kind` out, no secret at any depth,
        // `password_set` derived from the kind rather than hard-coded true.
        authenticate()
        every { registry.exists("wh") } returns false
        val stored = slot<co.datapipelines.datasources.Datasource>()
        every { registry.save(capture(stored), userId) } answers { stored.captured.copy(secret = null) }

        val body =
            mapper.readTree(
                """{"name":"wh","dialect":"POSTGRES","jdbc_url":"jdbc:postgresql://wh:5432/app",
                   "credential":{"kind":"token","secret":"pat-do-not-echo"}}""",
            )
        val json = mapper.writeValueAsString(controller.create(body))

        assertAll(
            { stored.captured.credentialKind shouldBe co.datapipelines.datasources.CredentialKind.TOKEN },
            { stored.captured.secret shouldBe "pat-do-not-echo" },
            { json shouldNotContain "pat-do-not-echo" },
            { json shouldNotContain "\"secret\":" },
            { json shouldContain "\"kind\":\"token\"" },
        )
    }

    @Test
    fun `create persists through the registry and never echoes the password`() {
        authenticate()
        every { registry.exists("pg-prod") } returns false
        every { registry.save(any(), userId) } returns datasource()

        val json = mapper.writeValueAsString(controller.create(createBody))

        json shouldNotContain "s3cret"
        // The FIELD, not the word: `"credential":{"kind":"password"}` legitimately names the kind
        // (§3.4), and asserting on the bare quoted word made the kind's own value look like a
        // leak (087). What must never appear is a KEY carrying a secret value.
        json shouldNotContain "\"password\":"
        json shouldNotContain "\"secret\":"
        mapper
            .readTree(json)
            .get("data")
            .get("password_set")
            .asBoolean() shouldBe true
    }

    @Test
    fun `a duplicate name on create is 409 duplicate_name`() {
        authenticate()
        every { registry.exists("pg-prod") } returns true
        // DatapipelinesException, not ApiException: the refusal is DatasourceCreateService's
        // now, and `application` sits below `web` (module-structure §5.10). The CODE is what the
        // surface maps, and `ApiExceptionHandler` handles the base type — so the HTTP response
        // is byte-identical to what the inlined controller check produced.
        shouldThrow<DatapipelinesException> { controller.create(createBody) }
            .code shouldBe PipelineErrorCodes.Datasource.DUPLICATE_NAME
    }

    @Test
    fun `create binds the include-schemas allowlist lowercase-normalized and projects it`() {
        // §3.3/§7A: the allowlist is optional, exact-name, stored lowercase — the bind
        // normalizes `Apex_Reporting` to `apex_reporting` so the case-insensitive exemption
        // and the stored row agree. The response carries the field when non-empty.
        authenticate()
        every { registry.exists("pg-prod") } returns false
        every {
            registry.save(match { it.introspectionIncludeSchemas == listOf("apex_reporting") }, userId)
        } returns datasource().copy(introspectionIncludeSchemas = listOf("apex_reporting"))
        val body =
            mapper.readTree(
                """{"name":"pg-prod","display_name":"Production Postgres","dialect":"POSTGRES",
                   "jdbc_url":"jdbc:postgresql://db:5432/app","username":"readonly","password":"s3cret",
                   "introspection_include_schemas":["Apex_Reporting"]}""",
            )

        val data = controller.create(body).data

        data["introspection_include_schemas"] shouldBe listOf("apex_reporting")
    }

    @Test
    fun `the bind normalizes through the ONE shared rule - blanks and duplicates never reach the registry`() {
        // R5 F6: the bind must call Datasource.normalizeIncludeSchemas, not re-inline a
        // trim+lowercase of its own — the entity handed to the registry is already the
        // clean, deduplicated list, so every writer crosses the same ONE rule.
        authenticate()
        every { registry.exists("pg-prod") } returns false
        every { registry.save(match { it.introspectionIncludeSchemas == listOf("apex") }, userId) } returns
            datasource().copy(introspectionIncludeSchemas = listOf("apex"))
        val body =
            mapper.readTree(
                """{"name":"pg-prod","display_name":"Production Postgres","dialect":"POSTGRES",
                   "jdbc_url":"jdbc:postgresql://db:5432/app","username":"readonly","password":"s3cret",
                   "introspection_include_schemas":[" ", "APEX", "apex"]}""",
            )

        val data = controller.create(body).data

        data["introspection_include_schemas"] shouldBe listOf("apex")
    }

    @Test
    fun `a non-string include-schemas entry is properties_invalid`() {
        authenticate()
        every { registry.exists("pg-prod") } returns false
        val body =
            mapper.readTree(
                """{"name":"pg-prod","dialect":"POSTGRES","jdbc_url":"jdbc:postgresql://db:5432/app",
                   "username":"readonly","password":"s3cret","introspection_include_schemas":[42]}""",
            )

        shouldThrow<DatapipelinesException> { controller.create(body) }
            .code shouldBe PipelineErrorCodes.Datasource.PROPERTIES_INVALID
    }

    @Test
    fun `list paginates with an exact total and projects the two property namespaces`() {
        authenticate()
        every { registry.listVisible(null, workspaceId) } returns (1..3).map { datasource().copy(name = "ds-$it") }

        val firstPage = controller.list(dialect = null, offset = 0, limit = 2).data
        firstPage.items.size shouldBe 2
        firstPage.pagination.total shouldBe 3L
        firstPage.pagination.hasMore shouldBe true

        val json = mapper.writeValueAsString(firstPage.items[0])
        val node = mapper.readTree(json)
        node
            .get("properties")
            .get("hikari")
            .get("maximumPoolSize")
            .asInt() shouldBe 10
        node
            .get("properties")
            .get("jdbc")
            .get("sslmode")
            .asText() shouldBe "verify-full"
        json shouldNotContain "\"password\":"
    }

    /**
     * 138 §B (T293) — the MCP listing has carried `definitions` beside `facts` since 136; the
     * REST twin appended `facts` to the detail only. Both REST reads now carry both blocks from
     * the same [FactEnrichment.forListing] read: a WORKSPACE `definition` recorded on a datasource
     * is in the listing's item AND the detail, and a datasource with nothing recorded carries the
     * two EMPTY arrays, never absent keys. The enrichment is a real in-memory implementation, not
     * a strict mock: a missing call must be VISIBLE as a missing key, not as an unstubbed throw.
     */
    @Test
    fun `list and get carry the workspace's definitions beside the facts, from the one enrichment read`() {
        authenticate()
        val recorded = listOf(mapOf("kind" to "window", "fact" to "data covers 2024 only", "trust" to "observed"))
        val definitions = listOf(mapOf("kind" to "definition", "fact" to "rainy = precipitation_mm >= 2.5", "trust" to "asserted"))
        val enriched =
            DatasourcesController(
                registry,
                rules,
                registrations,
                DatasourceUpdateService(registry, rules),
                co.datapipelines.web.EVERYTHING_LENS,
                enrichmentReturning(recorded, definitions),
            )
        every { registry.listVisible(null, workspaceId) } returns listOf(datasource(), datasource().copy(name = "lake-one"))
        every { registry.getVisible("pg-prod", workspaceId) } returns datasource()

        val items = enriched.list(dialect = null, offset = 0, limit = 10).data.items
        val one = enriched.get("pg-prod").data
        val json = mapper.readTree(mapper.writeValueAsString(items[0]))

        assertAll(
            { items[0]["facts"] shouldBe recorded },
            { items[0]["definitions"] shouldBe definitions },
            { items[1]["facts"] shouldBe emptyList<Map<String, Any?>>() },
            { items[1]["definitions"] shouldBe emptyList<Map<String, Any?>>() },
            { one["facts"] shouldBe recorded },
            { one["definitions"] shouldBe definitions },
            // …and on the wire, not only in the Kotlin map.
            {
                json
                    .get("definitions")
                    .get(0)
                    .get("fact")
                    .asText() shouldBe "rainy = precipitation_mm >= 2.5"
            },
        )
    }

    /** A recording-shaped enrichment: `pg-prod` has both blocks, anything else has neither. */
    private fun enrichmentReturning(
        recorded: List<Map<String, Any?>>,
        definitions: List<Map<String, Any?>>,
    ): FactEnrichment =
        object : FactEnrichment {
            override fun forListing(
                readerWorkspaceId: UUID,
                datasource: Datasource,
                templateLens: co.datapipelines.pipeline.ReadLens,
            ): FactEnrichment.DatasourceBlocks =
                if (datasource.name == "pg-prod") {
                    FactEnrichment.DatasourceBlocks(recorded, definitions)
                } else {
                    FactEnrichment.DatasourceBlocks.EMPTY
                }

            override fun forTables(
                readerWorkspaceId: UUID,
                datasource: Datasource,
                tables: List<TableInfo>,
                complete: Boolean,
            ): Map<String, List<Map<String, Any?>>> = emptyMap()

            override fun forColumns(
                readerWorkspaceId: UUID,
                datasource: Datasource,
                table: String,
                namespace: List<String>?,
                columns: List<ColumnInfo>,
            ): Map<String, List<Map<String, Any?>>> = emptyMap()
        }

    @Test
    fun `get returns the redacted entity, and an unknown name is datasource-not_found`() {
        authenticate()
        every { registry.getVisible("pg-prod", workspaceId) } returns datasource()
        val data = controller.get("pg-prod").data
        data["jdbc_url"] shouldBe "jdbc:postgresql://db:5432/app"
        data.containsKey("password") shouldBe false

        every { registry.getVisible("nope", workspaceId) } returns null
        shouldThrow<ApiException> { controller.get("nope") }.code shouldBe "datasource.not_found"
    }

    @Test
    fun `get returns the non-secret dialect properties - a secret-suffixed key never reaches the wire`() {
        // 109 §B — `properties.dialect` joins the §3.2 shape, filtered through the §5.6
        // classification: an operator sees region/unsigned, and a secret-VALUED key — even one
        // validation would refuse anyway — is dropped before the wire, never echoed. The value
        // absence is the assertion that matters: a leaked key's VALUE is the incident.
        authenticate()
        every { registry.getVisible("sample-lake", workspaceId) } returns
            datasource()
                .copy(
                    name = "sample-lake",
                    dialect = Dialect.LAKE,
                    jdbcUrl = "jdbc:duckdb:",
                    properties =
                        DatasourceProperties(
                            dialect =
                                mapOf(
                                    "region" to "us-east-1",
                                    "unsigned" to "true",
                                    "auth_clientKey" to "must-not-appear-on-the-wire",
                                ),
                        ),
                )

        val json = mapper.writeValueAsString(controller.get("sample-lake").data)
        val dialect = mapper.readTree(json).get("properties").get("dialect")
        dialect.get("region").asText() shouldBe "us-east-1"
        dialect.get("unsigned").asText() shouldBe "true"
        dialect.has("auth_clientKey") shouldBe false
        json shouldNotContain "must-not-appear-on-the-wire"
    }

    @Test
    fun `update without a password keeps the stored credential, and an unknown name 404s`() {
        authenticate()
        val bound = datasource().copy(ownerWorkspaceId = workspaceId, workspaceName = "acme")
        every { registry.getVisible("pg-prod", workspaceId) } returns bound
        val updateBody = mapper.readTree("""{"dialect":"POSTGRES","jdbc_url":"jdbc:postgresql://db2:5432/app","username":"ro"}""")
        every { registry.save(match { it.secret == null && it.jdbcUrl == "jdbc:postgresql://db2:5432/app" }, userId) } returns
            bound.copy(jdbcUrl = "jdbc:postgresql://db2:5432/app")

        controller.update("pg-prod", updateBody).data["jdbc_url"] shouldBe "jdbc:postgresql://db2:5432/app"

        every { registry.getVisible("nope", workspaceId) } returns null
        shouldThrow<ApiException> { controller.update("nope", updateBody) }.code shouldBe "datasource.not_found"
    }

    @Test
    fun `delete is 204, in_use is 409 with the referencing pipelines and their versions, unknown is 404`() {
        authenticate()
        every { registry.getVisible(any(), workspaceId) } answers
            { datasource().takeIf { firstArg<String>() == "pg-prod" || firstArg<String>() == "busy" } }
        every { registry.delete("pg-prod") } returns DeleteResult(deleted = true, name = "pg-prod")
        controller.delete("pg-prod")

        // 061/T79: two nodes of ONE pipeline, one of them in a HISTORICAL version — the
        // shape the old current_version-only guard could not see. `referencing_pipelines`
        // distinct-ifies; `references` carries the versions the operator has to go and edit.
        every { registry.delete("busy") } returns
            DeleteResult(
                deleted = false,
                name = "busy",
                errorCode = PipelineErrorCodes.Datasource.IN_USE,
                references =
                    listOf(
                        DatasourceReference("monthly_revenue", 1, "RELEASED", "extract", workspaceId),
                        DatasourceReference("monthly_revenue", 2, "RELEASED", "load", workspaceId),
                    ),
            )
        val inUse = shouldThrow<ApiException> { controller.delete("busy") }
        inUse.code shouldBe "datasource.in_use"
        inUse.details["referencing_pipelines"] shouldBe listOf("monthly_revenue")
        inUse.details["referencing_parameter_sets"] shouldBe emptyList<String>()
        inUse.details["references"] shouldBe
            listOf(
                pipelineEntry("extract", 1),
                pipelineEntry("load", 2),
            )

        every { registry.delete("nope") } returns DeleteResult(deleted = false, name = "nope")
        shouldThrow<ApiException> { controller.delete("nope") }.code shouldBe "datasource.not_found"
    }

    /**
     * #873 §F.3 e: a parameter-set selector locks the name too — a set-only reference refuses, a DISCARDED-only one
     * included — and every `references` entry names its `kind`; pipeline entries first, then set entries, in scan order.
     */
    @Test
    fun `in_use names both families - set entries carry their version, status and selector path`() {
        authenticate()
        every { registry.getVisible("busy", workspaceId) } returns datasource()
        every { registry.delete("busy") } returns
            DeleteResult(
                deleted = false,
                name = "busy",
                errorCode = PipelineErrorCodes.Datasource.IN_USE,
                references = listOf(DatasourceReference("monthly_revenue", 1, "RELEASED", "extract", workspaceId)),
                parameterSetReferences =
                    listOf(
                        ParameterSetDatasourceReference("acme/filters", 3, "DISCARDED", "parameters[0].source.datasource", workspaceId),
                        ParameterSetDatasourceReference("acme/filters", 2, "RELEASED", "parameters[1].source.datasource", workspaceId),
                    ),
            )

        val inUse = shouldThrow<ApiException> { controller.delete("busy") }

        inUse.code shouldBe "datasource.in_use"
        inUse.message shouldBe
            "Datasource 'busy' is referenced by 1 pipeline(s) across 1 node(s) and 1 parameter set(s) across 2 selector(s)," +
            " including historical versions. Remove or repoint the referencing nodes and selectors before deleting it."
        inUse.details["referencing_pipelines"] shouldBe listOf("monthly_revenue")
        inUse.details["referencing_parameter_sets"] shouldBe listOf("acme/filters")
        inUse.details["references"] shouldBe
            listOf(
                pipelineEntry("extract", 1),
                setEntry(3, "DISCARDED", "parameters[0].source.datasource"),
                setEntry(2, "RELEASED", "parameters[1].source.datasource"),
            )
    }

    private fun pipelineEntry(
        node: String,
        version: Int,
    ) = mapOf(
        "kind" to "pipeline",
        "pipeline" to "monthly_revenue",
        "node_id" to node,
        "pipeline_version" to version,
        "version_status" to "RELEASED",
    )

    private fun setEntry(
        version: Int,
        status: String,
        path: String,
    ) = mapOf(
        "kind" to "parameter_set",
        "parameter_set" to "acme/filters",
        "parameter_set_version" to version,
        "version_status" to status,
        "path" to path,
    )

    @Test
    fun `test-connection failure is 200 with connected false, never an HTTP error`() {
        authenticate()
        every { registry.getVisible("pg-prod", workspaceId) } returns datasource()
        every { registry.testConnection("pg-prod") } returns
            TestResult(connected = false, testedAt = Instant.EPOCH, error = "Connection refused")
        val data = controller.test("pg-prod").data
        data["connected"] shouldBe false
        data["error"] shouldBe "Connection refused"

        every { registry.testConnection("pg-prod") } returns
            TestResult(connected = true, testedAt = Instant.EPOCH, serverVersion = "PostgreSQL 16.3")
        controller.test("pg-prod").data["server_version"] shouldBe "PostgreSQL 16.3"

        every { registry.getVisible("nope", workspaceId) } returns null
        shouldThrow<ApiException> { controller.test("nope") }.code shouldBe "datasource.not_found"
    }

    @Test
    fun `a datasource the metadata rule refuses is an error and a 400, not a failed connection`() {
        authenticate()
        every { registry.getVisible("pg-prod", workspaceId) } returns datasource()
        every { registry.testConnection("pg-prod") } throws MetadataTargetForbiddenException("pg-prod", MetadataTargetReason.LOGIN)

        val refused = shouldThrow<MetadataTargetForbiddenException> { controller.test("pg-prod") }

        ApiErrorCatalog.statusesFor(refused.code) shouldBe setOf(HttpStatus.BAD_REQUEST)
        refused.details shouldBe mapOf("datasource" to "pg-prod", "reason" to "login")
    }
}
