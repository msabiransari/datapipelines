package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.util.unit.DataSize
import software.amazon.awssdk.core.sync.RequestBody
import java.lang.reflect.InvocationTargetException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.BitSet
import java.util.UUID
import java.util.function.Function

/**
 * #1306 end to end: 4,096 rows of 100,000 bytes, delivered in reverse key order, publish through the PRODUCTION managed
 * delivery at the SHIPPED admission settings (staging memory limit 1 GiB). Only infrastructure properties are registered
 * here; the four admission defaults are read back from the running application.
 *
 * Two engines take part: the author's staging database runs the ordered scan that used to run out of memory, at
 * `DuckDbStagingProperties.boundedThreads()`; the append writer's own database has one thread and 512 MiB.
 *
 * The verdict is read from the committed Parquet files in their physical record order, never from an `ORDER BY`
 * readback: every file is in the table's sort order and stamped with it, the files' key ranges do not overlap, every key
 * occurs exactly once, and every value's SHA-256 is the generated one's.
 */
@SpringBootTest(classes = [DatapipelinesApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ManagedLakeWideTextOrderedAppendE2eTest {
    @LocalServerPort private var port = 0

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var context: ApplicationContext
    private val json = ObjectMapper()

    @BeforeAll
    fun seed() {
        E2eClean.beforeSeeding()
        ManagedLakeRuntimeAccess(context).restoreStartupSeeds()
        jdbc.update("INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'Lane 1306')", WORKSPACE, WORKSPACE_NAME)
        listOf(ADMIN to "super_admin", AUTHOR to "author").forEach { (id, role) ->
            jdbc.update(
                SharedE2e.withHumanDirectory(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES (?, ?, ?, 'test', ?, TRUE, ?)",
                ),
                id,
                "$role@lane1306.test",
                role,
                id.toString(),
                id == ADMIN,
            )
            if (id != ADMIN) {
                jdbc.update("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, ?)", WORKSPACE, id, role)
            }
        }
        val dialect =
            mapOf("catalog.kind" to "s3", "region" to "us-east-1", "endpoint" to SharedE2e.minioEndpoint, "url_style" to "path")
        post(
            "/api/v1/datasources",
            mapOf(
                "name" to LAKE,
                "display_name" to "Lane 1306",
                "dialect" to "LAKE",
                "jdbc_url" to "jdbc:duckdb::memory:",
                "readonly" to true,
                "credential" to mapOf("kind" to "password", "username" to SharedE2e.MINIO_USER, "secret" to SharedE2e.MINIO_PASSWORD),
                "properties" to mapOf("dialect" to dialect),
            ),
        )
    }

    @AfterAll
    fun closeDiscovery() {
        oidc.close()
    }

    @Test
    fun `4,096 rows of 100,000 bytes publish in the table's order at the shipped staging memory limit`() {
        admissionBytes("StagingMemoryLimit") shouldBe GIB
        admissionBytes("MaxDeliveryBytes") shouldBe GIB
        admissionBytes("ScratchBytes") shouldBe 20 * GIB
        admission("StagingExpansionFactor") shouldBe 10
        publishes(TABLE_NAME, rows = 4_096)
    }

    private fun publishes(
        table: String,
        rows: Int,
    ) {
        createTable(table)
        val pipeline = createPipeline(table)
        val batch = deliver(rows)
        val started = System.nanoTime()
        val events = E2eSse.parseEvents(execute(pipeline, batch), json)
        val seconds = (System.nanoTime() - started) / 1_000_000_000
        val ledger = ledger(batch)
        println("case=$table rows=$rows author_threads=${boundedThreads()} execute_seconds=$seconds ledger=$ledger")
        withClue("ledger=$ledger failed=${events.filter { it.first == "node_failed" }}") {
            ledger shouldBe Triple("PUBLISHED", null, null)
            events.any { it.first == "pipeline_completed" } shouldBe true
        }
        val files = CommittedParquet(metadataLocation(table), table).use { it.read(rows) }
        println("case=$table files=${files.map { "[${it.minKey}..${it.maxKey}]x${it.rows}" }}")
        files.size shouldBeGreaterThan 0
        files.sumOf { it.rows } shouldBe rows
        files.forEach { withClue("${it.location}: rows out of the table's sort order") { it.inversions shouldBe 0 } }
        files.sortedBy { it.minKey }.zipWithNext().forEach { (previous, next) ->
            withClue("${previous.location} and ${next.location} overlap") { (previous.maxKey < next.minKey) shouldBe true }
        }
    }

    // ------------------------------------------------------------ the delivery

    private fun createTable(table: String) {
        val definitions = context.getBean(Class.forName("co.datapipelines.lake.definitions.LakeDefinitionService"))
        val surface = Class.forName("co.datapipelines.pipeline.WriteSurface").enumConstants.single { (it as Enum<*>).name == "SESSION" }
        val draft = call(definitions, "createDraft", NAMESPACE, table, FIELDS, ADMIN, surface)
        call(definitions, "release", call(draft, "getTableId"), call(draft, "getVersion"), ADMIN, surface, null)
    }

    private fun createPipeline(table: String): String {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        listOf("land" to "SELECT * FROM delivery", "append" to "SELECT k::BIGINT AS k, s FROM staged").forEach { (node, sql) ->
            post(
                "/api/v1/templates",
                mapOf(
                    "id" to "$WORKSPACE_NAME/${node}_$suffix.sql",
                    "dialect" to "DUCKDB",
                    "display_name" to node,
                    "description" to "Lane 1306 wide ordered appends",
                    "imports" to emptyList<String>(),
                    "body" to sql,
                ),
            )
        }
        return post(
            "/api/v1/pipelines",
            """
            {"schema_version":1,"name":"$WORKSPACE_NAME/run_$suffix","display_name":"Lane 1306","description":"Lane 1306 wide ordered appends",
             "settings":{"tempdb":{"engine":"DUCKDB"}},"parameters":{"batch_id":{"type":"STRING","required":true}},
             "nodes":[{"id":"land","description":"Read the immutable delivery","type":"DQL","source":"tempdb",
               "delivery":{"feed":"orders","id":"${'$'}batch_id"},"template":{"id":"$WORKSPACE_NAME/land_$suffix.sql","version":1},
               "output":{"target":"tempdb","table":"staged"},"depends_on":[]},
              {"id":"append","description":"Publish in the table's order","type":"DQL","source":"tempdb",
               "template":{"id":"$WORKSPACE_NAME/append_$suffix.sql","version":1},
               "output":{"target":"datasource","datasource":"$LAKE","table":"$NAMESPACE.$table","mode":"append"},
               "depends_on":["land"]}]}
            """.trimIndent(),
        )
    }

    /** POSTs [body] (JSON text, or a value to write as JSON) as the admin and returns the created id, if it has one. */
    private fun post(
        path: String,
        body: Any,
    ): String {
        val response =
            given()
                .port(port)
                .asSession(jwt(ADMIN, "super_admin"))
                .contentType(ContentType.JSON)
                .body(body as? String ?: json.writeValueAsString(body))
                .post(path)
                .then()
                .extract()
                .response()
        withClue("$path code=${response.jsonPath().getString("error.code")}") { response.statusCode() shouldBe 201 }
        return response.jsonPath().getString("data.id").orEmpty()
    }

    /** A CSV delivery, `k` descending: the arrival order is the reverse of the table's. */
    private fun deliver(rows: Int): String {
        val batch = "batch_" + UUID.randomUUID().toString()
        val file = Files.createTempFile("lane1306", ".csv")
        try {
            Files.newBufferedWriter(file).use { out ->
                out.write("k,s\n")
                repeat(rows) { i -> out.write("${rows - 1 - i},${nonRepeating(i.toLong(), WIDTH)}\n") }
            }
            SharedE2e.s3Client().use { client ->
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/input.csv") }, RequestBody.fromFile(file))
                client.putObject({ it.bucket(BUCKET).key("landing/orders/$batch/_done") }, RequestBody.empty())
            }
        } finally {
            Files.deleteIfExists(file)
        }
        return batch
    }

    private fun execute(
        id: String,
        batch: String,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/pipelines/$id/execute"))
                .timeout(Duration.ofSeconds(EXECUTE_TIMEOUT_SECONDS))
                .header("Cookie", E2eSession.cookieHeader(jwt(AUTHOR, "author")))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(mapOf("parameters" to mapOf("batch_id" to batch)))))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        response.statusCode() shouldBe 200
        return response.body()
    }

    private fun ledger(batch: String): Triple<String?, String?, String?> =
        jdbc
            .query(
                "SELECT state, failure_phase, failure_code FROM lake_deliveries WHERE delivery_id = ?",
                { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) },
                batch,
            ).single()

    private fun metadataLocation(table: String): String =
        requireNotNull(
            jdbc.queryForObject(
                "SELECT metadata_location FROM iceberg_tables WHERE table_namespace = ? AND table_name = ?",
                String::class.java,
                NAMESPACE,
                table,
            ),
        ) { "the catalog has no metadata location for $NAMESPACE.$table" }

    private fun jwt(
        user: UUID,
        role: String,
    ): String = E2eSession.jwt(SECRET, user.toString(), "$role@lane1306.test", WORKSPACE_NAME)

    /** One admission setting of the running application (`LakeProperties.admission`), by its Kotlin getter's name. */
    private fun admission(name: String): Any =
        call(call(context.getBean(Class.forName("co.datapipelines.lake.LakeProperties")), "getAdmission"), "get$name")

    private fun admissionBytes(name: String): Long = (admission(name) as DataSize).toBytes()

    private fun boundedThreads(): Any {
        val companion = Class.forName("co.datapipelines.staging.DuckDbStagingProperties").getField("Companion").get(null)
        return call(companion, "boundedThreads", Runtime.getRuntime().availableProcessors())
    }

    // ------------------------------------------------------------ the committed files

    private data class ParquetFile(
        val location: String,
        val rows: Int,
        val minKey: Long,
        val maxKey: Long,
        val inversions: Int,
    )

    /**
     * Iceberg's own reader and comparator over the table's current snapshot, reached by reflection: this module may
     * compile against app only (module-structure §4.2). Records are streamed one at a time; nothing but the previous
     * record and the set of keys seen is kept.
     */
    private class CommittedParquet(
        metadataLocation: String,
        tableName: String,
    ) : AutoCloseable {
        private val io: Any =
            type("$ICEBERG.aws.s3.S3FileIO").getConstructor().newInstance().also { io ->
                on(
                    FILE_IO,
                    io,
                    "initialize",
                    mapOf(
                        "s3.endpoint" to "http://${SharedE2e.minioEndpoint}",
                        "s3.path-style-access" to "true",
                        "s3.access-key-id" to SharedE2e.MINIO_USER,
                        "s3.secret-access-key" to SharedE2e.MINIO_PASSWORD,
                        "client.region" to "us-east-1",
                        "http-client.type" to "urlconnection",
                    ),
                )
            }
        private val table: Any =
            type("$ICEBERG.StaticTableOperations")
                .getConstructor(String::class.java, type(FILE_IO))
                .newInstance(metadataLocation, io)
                .let { ops ->
                    type("$ICEBERG.BaseTable")
                        .getConstructor(type("$ICEBERG.TableOperations"), String::class.java)
                        .newInstance(ops, tableName)
                }
        private val schema = on(TABLE, table, "schema")
        private val order = on(TABLE, table, "sortOrder")

        override fun close() = (io as AutoCloseable).close()

        /** Every committed file, its records checked against the generated rows `0 until` [expectedRows] as they pass. */
        fun read(expectedRows: Int): List<ParquetFile> {
            val orderId = on("$ICEBERG.SortOrder", order, "orderId") as Int
            orderId shouldBeGreaterThan 0
            val seen = BitSet(expectedRows)
            val tasks = on("$ICEBERG.Scan", on(TABLE, table, "newScan"), "planFiles") as Iterable<*>
            val files =
                tasks.map { task ->
                    val file = on("$ICEBERG.ContentScanTask", task, "file")
                    val location = on(CONTENT_FILE, file, "location") as String
                    withClue("$location: sort order stamp") { on(CONTENT_FILE, file, "sortOrderId") shouldBe orderId }
                    readFile(location, expectedRows, seen)
                }
            (tasks as AutoCloseable).close()
            withClue("every key exactly once") { seen.cardinality() shouldBe expectedRows }
            return files
        }

        private fun readFile(
            location: String,
            expectedRows: Int,
            seen: BitSet,
        ): ParquetFile {
            @Suppress("UNCHECKED_CAST")
            val comparator = on("$ICEBERG.SortOrderComparators", null, "forSchema", schema, order) as Comparator<Any?>
            val wrappers = List(2) { wrapper() }
            val records = open(location)
            val field = type(RECORD).getMethod("getField", String::class.java)
            var previous: Any? = null
            var rows = 0
            var inversions = 0
            var minKey = Long.MAX_VALUE
            var maxKey = Long.MIN_VALUE
            records.forEach { reused ->
                val record = on(RECORD, reused, "copy")
                val k = field.invoke(record, "k") as Long
                withClue("$location: key $k") {
                    (k in 0 until expectedRows) shouldBe true
                    withClue("seen twice") { seen.get(k.toInt()) shouldBe false }
                    seen.set(k.toInt())
                    val expected = nonRepeating(expectedRows - 1L - k, WIDTH)
                    withClue("payload digest") { sha256(field.invoke(record, "s") as String) shouldBe sha256(expected) }
                }
                if (previous != null && comparator.compare(wrap(wrappers[0], previous), wrap(wrappers[1], record)) > 0) inversions++
                previous = record
                rows++
                minKey = minOf(minKey, k)
                maxKey = maxOf(maxKey, k)
            }
            (records as AutoCloseable).close()
            return ParquetFile(location, rows, minKey, maxKey, inversions)
        }

        private fun open(location: String): Iterable<*> {
            val parquet = type("$ICEBERG.parquet.Parquet")
            val input = on(FILE_IO, io, "newInputFile", location)
            val builder = parquet.getMethod("read", type("$ICEBERG.io.InputFile")).invoke(null, input)
            val builderType = type("$ICEBERG.parquet.Parquet\$ReadBuilder")
            val buildReader =
                type("$ICEBERG.data.parquet.GenericParquetReaders")
                    .getMethod("buildReader", type("$ICEBERG.Schema"), type("org.apache.parquet.schema.MessageType"))
            builderType.getMethod("project", type("$ICEBERG.Schema")).invoke(builder, schema)
            builderType
                .getMethod("createReaderFunc", Function::class.java)
                .invoke(builder, Function<Any, Any> { fileSchema -> buildReader.invoke(null, schema, fileSchema) })
            return builderType.getMethod("build").invoke(builder) as Iterable<*>
        }

        private fun wrapper(): Any =
            type("$ICEBERG.data.InternalRecordWrapper")
                .getConstructor(type("$ICEBERG.types.Types\$StructType"))
                .newInstance(on("$ICEBERG.Schema", schema, "asStruct"))

        private fun wrap(
            wrapper: Any,
            record: Any?,
        ): Any = type("$ICEBERG.data.InternalRecordWrapper").getMethod("wrap", type("$ICEBERG.StructLike")).invoke(wrapper, record)
    }

    companion object {
        private val SECRET = E2eSession.newSecret()
        private val oidc = OidcDiscoveryStub()
        private val WORKSPACE = UUID.randomUUID()
        private val ADMIN = UUID.randomUUID()
        private val AUTHOR = UUID.randomUUID()
        private const val WORKSPACE_NAME = "lane1306"
        private const val NAMESPACE = "lane1306"
        private const val LAKE = "lake1306e2e"
        private const val BUCKET = "dp1306-wide-e2e"
        private const val TABLE_NAME = "wide"
        private const val GIB = 1L shl 30
        private const val WIDTH = 100_000
        private const val EXECUTE_TIMEOUT_SECONDS = 600L
        private const val FIELDS =
            """{"fields":[{"id":1,"name":"k","type":"BIGINTEGER"},{"id":2,"name":"s","type":"STRING"}],"sort_field_ids":[1]}"""

        private const val ICEBERG = "org.apache.iceberg"
        private const val TABLE = "$ICEBERG.Table"
        private const val FILE_IO = "$ICEBERG.io.FileIO"
        private const val CONTENT_FILE = "$ICEBERG.ContentFile"
        private const val RECORD = "$ICEBERG.data.Record"

        private const val GOLDEN = -0x61c8864680b583ebL
        private const val GENERATOR_SEED = 0x632BE59BD9B4E019L
        private const val BASE_36 = 36

        /** The generator of the recorded #1306 capacity cases: base-36 text that never repeats, so it does not compress away. */
        private fun nonRepeating(
            i: Long,
            length: Int,
        ): String {
            var x = i * GOLDEN + GENERATOR_SEED
            val text = StringBuilder(length + 16)
            while (text.length < length) {
                x = x xor (x shl 13)
                x = x xor (x ushr 7)
                x = x xor (x shl 17)
                text.append(java.lang.Long.toUnsignedString(x, BASE_36))
            }
            text.setLength(length)
            return text.toString()
        }

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        private fun type(name: String): Class<*> = Class.forName(name)

        private fun call(
            receiver: Any,
            name: String,
            vararg arguments: Any?,
        ): Any =
            try {
                receiver.javaClass.methods
                    .single { it.name == name && it.parameterCount == arguments.size }
                    .invoke(receiver, *arguments) ?: Unit
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }

        /** Looked up on the public type that [declaring] names, so an implementation class's visibility never matters. */
        private fun on(
            declaring: String,
            receiver: Any?,
            name: String,
            vararg arguments: Any?,
        ): Any =
            try {
                type(declaring)
                    .methods
                    .single { m ->
                        m.name == name &&
                            !m.isBridge &&
                            m.parameterCount == arguments.size &&
                            m.parameterTypes.indices.all { i -> m.parameterTypes[i].isInstance(arguments[i]) }
                    }.invoke(receiver, *arguments) ?: Unit
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            SharedE2e.s3Client().use { it.createBucket { request -> request.bucket(BUCKET) } }
            // Infrastructure only: `datapipelines.lake.admission.*` stays at the shipped defaults.
            mapOf<String, () -> Any>(
                "management.server.port" to { "0" },
                "spring.datasource.url" to { SharedE2e.postgres.jdbcUrl },
                "spring.datasource.username" to { SharedE2e.postgres.username },
                "spring.datasource.password" to { SharedE2e.postgres.password },
                "datapipelines.redis.password" to { "" },
                "datapipelines.redis.host" to { SharedE2e.redisHost },
                "datapipelines.redis.port" to { SharedE2e.redisPort },
                "datapipelines.jwt.secret" to { SECRET },
                "datapipelines.db.encryption-key" to { SECRET },
                "datapipelines.auth.oidc.providers[0].name" to { "google" },
                "datapipelines.auth.oidc.providers[0].client-id" to { "test-client" },
                "datapipelines.auth.oidc.providers[0].client-secret" to { "test-client-secret" },
                "datapipelines.auth.oidc.providers[0].issuer-uri" to { oidc.issuer },
                "datapipelines.auth.base-url" to { "http://localhost:8080" },
                "datapipelines.lake.enabled" to { "true" },
                "datapipelines.lake.name" to { LAKE },
                "datapipelines.lake.storage.bucket" to { BUCKET },
                "datapipelines.lake.storage.region" to { "us-east-1" },
                "datapipelines.lake.storage.endpoint" to { "http://${SharedE2e.minioEndpoint}" },
                "datapipelines.lake.storage.path-style" to { "true" },
                "datapipelines.lake.storage.access-key" to { SharedE2e.MINIO_USER },
                "datapipelines.lake.storage.secret-key" to { SharedE2e.MINIO_PASSWORD },
            ).forEach { (name, value) -> registry.add(name, value) }
        }
    }
}
