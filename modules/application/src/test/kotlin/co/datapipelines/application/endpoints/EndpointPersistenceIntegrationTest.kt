package co.datapipelines.application.endpoints

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * The three JDBC classes this module owns, against a real Postgres (083 §D).
 *
 * ## Why they are tested HERE and not only through `web`
 *
 * [PublishedEndpointRepository], [EndpointKeyBindingRepository] and [EndpointServeAudit] live in
 * `:modules:application` and were exercised only by the *web* module's integration suite, so this
 * module earned no coverage for its own code and sat at 84.9 % against an 84 floor — thin enough
 * that the next class added here would have tripped someone else's gate. The 074 handback named
 * both the cause and the fix; this is the fix.
 *
 * ## Why a real database and not a mocked template
 *
 * Every property below is a statement *about Postgres*: a transaction-scoped advisory lock, an
 * `ON CONFLICT DO NOTHING`, a `UNIQUE` violation translated into a catalog code, an `IN (:list)`
 * expansion, and a JSONB `->>` comparison. A mocked `NamedParameterJdbcTemplate` would assert
 * that this module passes strings to Spring, which nobody doubts, and would keep passing if
 * every one of those statements were wrong.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EndpointPersistenceIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var transactions: TransactionTemplate
    private lateinit var endpoints: PublishedEndpointRepository
    private lateinit var versions: PublishedEndpointVersionRepository
    private lateinit var bindings: EndpointKeyBindingRepository
    private lateinit var serveAudit: EndpointServeAudit

    private lateinit var workspaceId: UUID
    private lateinit var userId: UUID
    private lateinit var pipelineId: UUID
    private lateinit var keyId: String

    @BeforeAll
    fun connect() {
        val dataSource = SharedPostgres.dataSource()
        jdbc = NamedParameterJdbcTemplate(dataSource)
        // `insert` takes a TRANSACTION-scoped advisory lock, so it must be called inside one —
        // without a transaction the lock is released the instant the SELECT returns, which is
        // exactly when it is needed. The service layer's @Transactional supplies it in
        // production; this template is that supply here.
        transactions = TransactionTemplate(DataSourceTransactionManager(dataSource))
        endpoints = PublishedEndpointRepository(jdbc)
        versions = PublishedEndpointVersionRepository(jdbc)
        bindings = EndpointKeyBindingRepository(jdbc)
        serveAudit = EndpointServeAudit(jdbc)
    }

    @BeforeEach
    fun seed() {
        // Clean what we touch (DEVELOPMENT.md §9.1). The CASCADE from `users` reaches
        // workspaces, pipelines, api_keys, published_endpoints, bindings and the audit rows.
        SharedPostgres.ownerJdbc.execute("TRUNCATE auth_identity_bindings, auth_identities, users CASCADE")
        SharedPostgres.ownerJdbc.execute("TRUNCATE audit_log CASCADE")

        userId = UUID.randomUUID()
        workspaceId = UUID.randomUUID()
        pipelineId = UUID.randomUUID()
        keyId = "dpk_${UUID.randomUUID().toString().replace("-", "").take(12)}"

        SharedPostgres.insertHumanUser(
            jdbc,
            id = userId,
            email = "u$userId@example.com",
            displayName = "T",
            provider = "google",
            providerSubject = "sub-$userId",
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, 'W', :owner)",
            mapOf("id" to workspaceId, "name" to "w_${workspaceId.toString().replace("-", "")}", "owner" to userId),
        )
        jdbc.update(
            """
            INSERT INTO pipelines (id, name, display_name, owner_id, current_version, workspace_id)
            VALUES (:id, :name, 'P', :owner, 1, :ws)
            """.trimIndent(),
            mapOf(
                "id" to pipelineId,
                "name" to "p_${pipelineId.toString().replace("-", "")}",
                "owner" to userId,
                "ws" to workspaceId,
            ),
        )
        jdbc.update(
            """
            INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)
            VALUES (:id, :owner, :owner, 'endpoint key', 'x', :ws, 'endpoint', 'api_caller')
            """.trimIndent(),
            mapOf("id" to keyId, "owner" to userId, "ws" to workspaceId),
        )
    }

    // ---------------------------------------------------------------- published_endpoints

    @Test
    fun `an endpoint round-trips through every read the registry and the screens use`() {
        publish("/lending/v1/{borough}/home")

        val byPath = endpoints.findByPath("/lending/v1/{borough}/home")
        byPath.shouldNotBeNull()
        // #786: the pin is the current VERSION's, by pipeline name and exact number — never the legacy column.
        byPath.pipelineName shouldBe pipelineName()
        byPath.current?.body shouldBe EndpointVersionBody(pipelineName(), 1, 60, "")
        byPath.current?.status shouldBe PipelineVersionStatus.RELEASED
        byPath.isEnabled shouldBe true
        // The parse travels with the row, so the matcher and the screens share ONE parse.
        byPath.pathVariables shouldContainExactly listOf("borough")

        endpoints.findAll().map { it.pathPattern } shouldContainExactly listOf("/lending/v1/{borough}/home")
        endpoints.findAllEnabled().map { it.pathPattern } shouldContainExactly listOf("/lending/v1/{borough}/home")
        endpoints.findByWorkspace(workspaceId).map { it.pathPattern } shouldContainExactly listOf("/lending/v1/{borough}/home")
        endpoints.findByPipeline(pipelineId).map { it.pathPattern } shouldContainExactly listOf("/lending/v1/{borough}/home")

        // The negative reads matter as much: a pipeline delete asks this question and must not
        // be blocked by an endpoint that does not exist.
        endpoints.findByPath("/lending/nothing").shouldBeNull()
        endpoints.findByPipeline(UUID.randomUUID()).shouldBeEmpty()
        endpoints.findByWorkspace(UUID.randomUUID()).shouldBeEmpty()
    }

    @Test
    fun `a disabled endpoint leaves findAllEnabled but stays in findAll`() {
        publish("/lending/v1/home")

        endpoints.setEnabled("/lending/v1/home", enabled = false) shouldBe true

        // §5.6: a disabled endpoint answers 404 exactly like an unknown path, so the registry
        // cache must not see it — while the tree screen still shows it, flagged.
        endpoints.findAllEnabled().shouldBeEmpty()
        endpoints.findAll().single().isEnabled shouldBe false
        // Updating a path nobody published changes nothing and says so.
        endpoints.setEnabled("/lending/absent", enabled = false) shouldBe false
    }

    @Test
    fun `deleteByPath reports whether a row actually went`() {
        publish("/lending/v1/home")

        endpoints.deleteByPath("/lending/v1/home") shouldBe true
        endpoints.deleteByPath("/lending/v1/home") shouldBe false
        endpoints.findAll().shouldBeEmpty()
    }

    @Test
    fun `an overlapping pattern is refused with endpoint path_conflict naming the other path`() {
        publish("/lending/v1/{borough}")

        // §4.1: "/lending/v1/home" and "/lending/v1/{borough}" could match the same URL. The database
        // cannot express that — UNIQUE(path_pattern) catches only exact duplicates — so the
        // refusal is a read-then-write under the advisory lock, which is why this assertion
        // needs a real transaction and a real Postgres.
        val refused = shouldThrow<DatapipelinesException> { publish("/lending/v1/home") }
        refused.code shouldBe PipelineErrorCodes.Endpoint.PATH_CONFLICT
        refused.details["conflicting_path"] shouldBe "/lending/v1/{borough}"
        refused.message.shouldNotBeNull() shouldContain "/lending/v1/home"

        endpoints.findAll().map { it.pathPattern } shouldContainExactly listOf("/lending/v1/{borough}")
    }

    @Test
    fun `an exact duplicate is refused with the same code, whichever line catches it`() {
        publish("/lending/v1/home")

        // Reached through the overlap check with the lock held, and through the UNIQUE
        // constraint without it. A client must not be able to tell the two paths apart, so the
        // code is the same either way — this asserts the pair, not the route.
        val refused = shouldThrow<DatapipelinesException> { publish("/lending/v1/home") }
        refused.code shouldBe PipelineErrorCodes.Endpoint.PATH_CONFLICT
    }

    // ---------------------------------------------------------------- legacy rows (#274)

    @Test
    fun `a stored row whose path predates R-EP5 is mapped legacy, never thrown away with the boot`() {
        // The owner's row, verbatim: two segments, enabled, written 2026-09-18 by the
        // then-legal grammar. Every read used to map through PublishedEndpoint.of and THROW on
        // this row inside the demo seeder's conflict check — the application refused to boot.
        insertRaw("/nyc/revenue-by-borough", enabled = true)

        // The valid-read family skips it silently: the registry cache, the listings, the
        // single-form read all answer as if the row did not exist.
        endpoints.findAll().map { it.pathPattern } shouldBe emptyList()
        endpoints.findAllEnabled().shouldBeEmpty()
        endpoints.findByWorkspace(workspaceId).shouldBeEmpty()
        endpoints.findByPath("/nyc/revenue-by-borough").shouldBeNull()

        // ...and the legacy read answers it WITH the grammar's own refusal as the reason.
        val legacy = endpoints.findLegacy(workspaceId).single()
        legacy.pathPattern shouldBe "/nyc/revenue-by-borough"
        legacy.enabled shouldBe true
        legacy.reason shouldContain "at least 3"
        legacy.workspaceId shouldBe workspaceId
    }

    @Test
    fun `a legacy reason never quotes stored-path text the echo cuts (#298)`() {
        // 203 stored characters whose normalised form (the one `/api` prefix stripped) is 199:
        // it passes the length rule and fails a later one whose sentence quotes the pattern —
        // measured before #298, the reason carried the last three characters the 200-character
        // echo cuts. The reason for a row whose echo is cut is the length sentence instead.
        val stored = "/api/nyc/v1/" + "a".repeat(188) + "xy/"
        stored.length shouldBe 203
        insertRaw(stored, enabled = true)

        val legacy = endpoints.findLegacy(workspaceId).single()
        EndpointPath.echoBounded(legacy.pathPattern).length shouldBe EndpointPath.MAX_LENGTH
        legacy.reason shouldNotContain "xy/"
        legacy.reason shouldContain "203 characters"
    }

    @Test
    fun `a legacy row is never a conflict partner and unpublishing removes it`() {
        insertRaw("/nyc/revenue-by-borough", enabled = false)
        transactions.execute {
            // The seeder's publish path: the conflict check reads the registry, in which the
            // legacy row no longer appears — publishing under it must succeed, not refuse.
            endpoints.insert(
                PublishedEndpoint.of(
                    id = UUID.randomUUID(),
                    workspaceId = workspaceId,
                    pathPattern = "/nyc/v1/{borough}/revenue",
                    isEnabled = true,
                    createdBy = userId,
                    createdAt = Instant.EPOCH,
                    updatedAt = Instant.EPOCH,
                ),
                LegacyEndpointColumns(pipelineId, 60, ""),
            )
        }!!

        // The whole registry read still answers the valid row.
        endpoints.findAll().map { it.pathPattern } shouldBe listOf("/nyc/v1/{borough}/revenue")

        // And the fix for a legacy row is an unpublish: the row-level read sees it, the delete removes it.
        endpoints.findRowByPath("/nyc/revenue-by-borough").shouldNotBeNull()
        endpoints.deleteByPath("/nyc/revenue-by-borough") shouldBe true
        endpoints.findRowByPath("/nyc/revenue-by-borough").shouldBeNull()
        endpoints.findLegacy(workspaceId).shouldBeEmpty()
    }

    // ------------------------------------------------------------- endpoint_key_bindings

    @Test
    fun `binding is idempotent and the whole ancestor chain comes back in one query`() {
        bindings.insert(binding("/lending")) shouldBe true
        // ON CONFLICT DO NOTHING: binding a key twice at one node is the same state, and a
        // promotion batch that re-pushes an unchanged binding must not fail on it.
        bindings.insert(binding("/lending")) shouldBe false
        bindings.insert(binding("/lending/home")) shouldBe true

        // §5.2's ancestor walk asks for the whole chain at once — one round trip, not one per
        // path segment, because "a query per level before the request is even authorised" is
        // the cheapest thing a hostile caller could ask the database to do.
        bindings.findByPrefixes(listOf("/lending/home", "/lending", "/"), workspaceId).map { it.pathPrefix } shouldContainExactlyInAnyOrder
            listOf("/lending", "/lending/home")
        bindings.findByPrefixes(emptyList(), workspaceId).shouldBeEmpty()
        bindings.findByPrefixes(listOf("/nothing"), workspaceId).shouldBeEmpty()

        bindings.findByKey(keyId).map { it.pathPrefix } shouldContainExactlyInAnyOrder listOf("/lending", "/lending/home")
        bindings.findByKey("dpk_absent").shouldBeEmpty()
        bindings.findByWorkspace(workspaceId) shouldHaveSize 2

        // The DELETE carries the workspace predicate (#199 review): a foreign workspace id
        // removes nothing, the owning one removes exactly the row, and a repeat is false.
        bindings.delete("/lending", keyId, UUID.randomUUID()) shouldBe false
        bindings.delete("/lending", keyId, workspaceId) shouldBe true
        bindings.delete("/lending", keyId, workspaceId) shouldBe false
        bindings.findByKey(keyId).map { it.pathPrefix } shouldContainExactly listOf("/lending/home")
    }

    @Test
    fun `findByPrefixes and findByWorkspace answer only the asked workspace's bindings (#191, #199)`() {
        bindings.insert(binding("/lending")) shouldBe true
        bindings.insert(binding("/lending/home")) shouldBe true

        // A foreign workspace's key is bound at a nearer node. The serve path asks with the
        // ENDPOINT's workspace id, so the foreign row must not come back at all — the D11 rule
        // (filter in the query) applied to bindings. The authorizer's in-memory filter is the
        // backstop; this is the query that keeps the rows out of the answer in the first place.
        val foreignWorkspace = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, 'Foreign', :owner)",
            mapOf("id" to foreignWorkspace, "name" to "w_${foreignWorkspace.toString().replace("-", "")}", "owner" to userId),
        )
        val foreignKey = "dpk_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        jdbc.update(
            """
            INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)
            VALUES (:id, :owner, :owner, 'foreign key', 'x', :ws, 'endpoint', 'api_caller')
            """.trimIndent(),
            // #1111: the foreign workspace's OWN key — a key of another workspace bound here is a mismatched row (below).
            mapOf("id" to foreignKey, "owner" to userId, "ws" to foreignWorkspace),
        )
        jdbc.update(
            "INSERT INTO endpoint_key_bindings (path_prefix, api_key_id, workspace_id, created_by)" +
                " VALUES ('/lending', :key, :ws, :owner)",
            mapOf("key" to foreignKey, "ws" to foreignWorkspace, "owner" to userId),
        )

        bindings.findByPrefixes(listOf("/lending", "/"), workspaceId).map { it.apiKeyId } shouldContainExactlyInAnyOrder
            listOf(keyId)
        bindings.findByPrefixes(listOf("/lending", "/"), foreignWorkspace).map { it.apiKeyId } shouldBe listOf(foreignKey)
        bindings.findByPrefixes(listOf("/lending", "/"), UUID.randomUUID()).shouldBeEmpty()

        // #199: the whole-workspace read — what a promotion batch is built from — keeps the
        // same predicate, so the foreign row bound at the equal node stays out of the answer.
        bindings.findByWorkspace(workspaceId).map { it.pathPrefix } shouldContainExactlyInAnyOrder listOf("/lending", "/lending/home")
        bindings.findByWorkspace(foreignWorkspace).map { it.apiKeyId } shouldBe listOf(foreignKey)
        bindings.findByWorkspace(UUID.randomUUID()).shouldBeEmpty()

        // #1111: a row whose key belongs to ANOTHER workspace than the row (no supported write makes one) is excluded in
        // SQL from every read the serve path and promotion make — it answers in neither workspace.
        jdbc.update(
            "INSERT INTO endpoint_key_bindings (path_prefix, api_key_id, workspace_id, created_by)" +
                " VALUES ('/lending/home', :key, :ws, :owner)",
            mapOf("key" to foreignKey, "ws" to workspaceId, "owner" to userId),
        )
        bindings.findByPrefixes(listOf("/lending/home", "/lending", "/"), workspaceId).map { it.apiKeyId } shouldContainExactlyInAnyOrder
            listOf(keyId, keyId)
        bindings.findByWorkspace(workspaceId).map { it.apiKeyId } shouldContainExactlyInAnyOrder listOf(keyId, keyId)
        bindings.findByPrefixes(listOf("/lending/home"), foreignWorkspace).shouldBeEmpty()
    }

    @Test
    fun `revoking the key takes its bindings with it`() {
        bindings.insert(binding("/lending")) shouldBe true

        // ON DELETE CASCADE (V11): a key that no longer exists cannot authorise anything, and
        // leaving its bindings behind would make the tree screen show a binding to nothing.
        jdbc.update("DELETE FROM api_keys WHERE id = :id", mapOf("id" to keyId))

        bindings.findByWorkspace(workspaceId).shouldBeEmpty()
    }

    // -------------------------------------------------------------------- serve audit

    @Test
    fun `servedByKey answers only for the key that actually served the execution`() {
        val executionId = UUID.randomUUID()
        val otherKeyId = "dpk_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        jdbc.update(
            """
            INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)
            VALUES (:id, :owner, :owner, 'other key', 'x', :ws, 'endpoint', 'api_caller')
            """.trimIndent(),
            mapOf("id" to otherKeyId, "owner" to userId, "ws" to workspaceId),
        )
        auditServe(keyId, executionId)

        serveAudit.servedByKey(executionId, keyId) shouldBe true

        // The whole reason this question is asked of the AUDIT row and not the execution row:
        // `pipeline_executions.triggered_by` is the key's OWNER, so two endpoint keys owned by
        // one person are indistinguishable through it — a key bound at /lending could read the
        // results of a key bound at /payroll. These two keys share an owner on purpose.
        serveAudit.servedByKey(executionId, otherKeyId) shouldBe false
        serveAudit.servedByKey(UUID.randomUUID(), keyId) shouldBe false
    }

    @Test
    fun `an audit row for a different event is not a serve`() {
        val executionId = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO audit_log (event, user_id, key_id, details_json)
            VALUES ('auth.login.success', :user, :key, CAST(:details AS jsonb))
            """.trimIndent(),
            mapOf("user" to userId, "key" to keyId, "details" to """{"execution_id":"$executionId"}"""),
        )

        // The event name is half the predicate. Without it any audited action mentioning an
        // execution id would authorise a cursor read.
        serveAudit.servedByKey(executionId, keyId) shouldBe false
    }

    // ------------------------------------------------------------------------- helpers

    /** The seeded pipeline's name — what an API version pins (#786). */
    private fun pipelineName() = "p_${pipelineId.toString().replace("-", "")}"

    /**
     * Publishes [path] inside a transaction, as the service layer does: the entity, then its version 1 RELEASED pinned to
     * the seeded pipeline at version 1, pointed at by `current_version` (#786: no creation path leaves an entity versionless).
     */
    private fun publish(path: String): PublishedEndpoint =
        transactions
            .execute {
                insertWithVersion(path)
            }!!
            .let { requireNotNull(endpoints.findById(it.id)) { "the endpoint just published is not readable" } }

    private fun insertWithVersion(path: String): PublishedEndpoint =
        endpoints
            .insert(
                PublishedEndpoint.of(
                    id = UUID.randomUUID(),
                    workspaceId = workspaceId,
                    pathPattern = path,
                    isEnabled = true,
                    createdBy = userId,
                    createdAt = Instant.EPOCH,
                    updatedAt = Instant.EPOCH,
                ),
                LegacyEndpointColumns(pipelineId, 60, ""),
            ).also {
                versions.insert(it.id, 1, PipelineVersionStatus.RELEASED, EndpointVersionBody(pipelineName(), 1, 60, ""), userId)
                versions.setCurrent(it.id, 1)
            }

    /**
     * A row exactly as a pre-R-EP5 boot left it — raw SQL, bypassing [PublishedEndpoint.of],
     * because that is how the row got into the owner's database: written by an OLDER grammar.
     */
    private fun insertRaw(
        path: String,
        enabled: Boolean,
    ) = jdbc.update(
        """
        INSERT INTO published_endpoints
            (id, workspace_id, path_pattern, pipeline_id, timeout_seconds, description, is_enabled, created_by, created_at, updated_at)
        VALUES (:id, :workspaceId, :path, :pipelineId, 30, '', :enabled, :createdBy, NOW(), NOW())
        """.trimIndent(),
        mapOf(
            "id" to UUID.nameUUIDFromBytes(path.toByteArray()),
            "workspaceId" to workspaceId,
            "path" to path,
            "pipelineId" to pipelineId,
            "enabled" to enabled,
            "createdBy" to userId,
        ),
    )

    private fun binding(prefix: String) =
        EndpointKeyBinding(
            pathPrefix = prefix,
            apiKeyId = keyId,
            workspaceId = workspaceId,
            createdBy = userId,
            createdAt = Instant.EPOCH,
        )

    private fun auditServe(
        key: String,
        executionId: UUID,
    ) = jdbc.update(
        """
        INSERT INTO audit_log (event, user_id, key_id, details_json)
        VALUES (:event, :user, :key, CAST(:details AS jsonb))
        """.trimIndent(),
        mapOf(
            "event" to EndpointServeAudit.SERVE_EVENT,
            "user" to userId,
            "key" to key,
            "details" to """{"execution_id":"$executionId"}""",
        ),
    )
}
