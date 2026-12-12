package co.datapipelines.datasources

import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager

/**
 * The LAKE dialect and its connect-time setup (datasources.md §4.1/§4.2A, round 087).
 *
 * ## What is proven live, and what is only generated
 *
 * The LOCAL path is proven end to end against a real pool: a LAKE datasource whose
 * `properties.dialect.attach` names two DuckDB files opens, runs the adapter's `connectionInit`
 * through HikariCP's `connectionInitSql`, and reports both catalogs. That single test carries
 * three claims at once — the lock difference is real (the same datasource on `DUCKDB` cannot
 * `ATTACH`), `connectionInitSql` is genuinely wired (it was unreferenced before 087), and the
 * two-level namespace shape is what the engine actually reports.
 *
 * The S3 path is asserted at the level of the SQL the adapter GENERATES, not against a bucket.
 * That is deliberate and stated in the round's report: a real S3 needs cloud credentials a lane
 * must not have, and `INSTALL httpfs` needs egress to DuckDB's extension repository. The §7.3
 * spike the design note named has since answered the bundling question (089 §D: CAN — the
 * image ships the four extensions and the bundled-directory branch emits bare LOADs, asserted
 * here at the same generation level); running either branch against a bucket remains the lake
 * connector's job.
 */
@Suppress("LargeClass") // One dialect contract, with the credential and connection setup checks sharing the same adapter fixtures.
class LakeDialectAdapterTest {
    @TempDir
    lateinit var tempDir: File

    private val lake = DialectAdapters.forDialect(Dialect.LAKE)
    private val embedded = DialectAdapters.forDialect(Dialect.DUCKDB)

    /**
     * An adapter with the container memory pinned at 8 GiB — the default `memory_limit` is a
     * function of the machine otherwise, and the exact-statement assertions below must not be.
     * 8 GiB / 4 = 2048MB, comfortably inside the 64 MiB–4 GiB clamp.
     */
    private val lakeFixed = LakeDialectAdapter { 8L * 1024 * 1024 * 1024 }

    /** [lakeFixed] bound to the image's bundled extension directory (089 §D). */
    private val lakeBundled =
        LakeDialectAdapter(extensionDirectory = "/opt/duckdb/extensions") { 8L * 1024 * 1024 * 1024 }

    @Test
    fun `a local ATTACH lake opens through the real pool and reports both catalogs`() {
        seedDuckDbFile("one", "one_col")
        seedDuckDbFile("two", "two_col")

        // The REAL pool: HikariCP built by the adapter, connectionInitSql included.
        HikariDataSource(lake.buildHikariConfig(attachLake())).use { pool ->
            pool.connection.use { connection ->
                withClue("connectionInitSql did not run — the ATTACHes are missing") {
                    catalogsOf(connection).containsAll(listOf("a1", "a2")) shouldBe true
                }
                // And the data is genuinely readable through the attached catalogs.
                countOf(connection, "SELECT count(*) FROM a1.sales.orders") shouldBe 0
            }
        }
    }

    private fun catalogsOf(connection: java.sql.Connection): List<String> =
        connection.metaData.catalogs.use { rs ->
            buildList { while (rs.next()) add(rs.getString(1)) }
        }

    private fun countOf(
        connection: java.sql.Connection,
        sql: String,
    ): Int =
        connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                rs.next() shouldBe true
                rs.getInt(1)
            }
        }

    @Test
    fun `the SAME datasource on the embedded DUCKDB adapter cannot ATTACH - the lock is the whole difference`() {
        seedDuckDbFile("one", "one_col")
        // The falsification anchor for the test above: `enable_external_access = false` is a
        // RUNTIME lock, so the embedded adapter physically cannot do what the lake adapter does.
        // If this ever stops throwing, the embedded hardening has regressed and the lake
        // adapter's reason to exist has gone with it.
        val failure =
            runCatching {
                DriverManager
                    .getConnection("jdbc:duckdb:", java.util.Properties().apply { setProperty("enable_external_access", "false") })
                    .use { connection ->
                        connection.createStatement().use { it.execute("ATTACH '${tempDir.resolve("one.db")}' AS a1 (READ_ONLY)") }
                    }
            }.exceptionOrNull()

        withClue("duckdb no longer refuses ATTACH under enable_external_access=false") {
            failure?.message.orEmpty() shouldContain "file system operations are disabled"
        }
        assertAll(
            // The lake adapter does NOT set it; the embedded one does. Nothing else differs in
            // the five, and neither adapter lets `properties.jdbc` set any of them (§5.6).
            { embedded.defaultProperties["enable_external_access"] shouldBe "false" },
            { lake.defaultProperties["enable_external_access"].shouldBeNull() },
            { lake.defaultProperties["allow_unsigned_extensions"] shouldBe "false" },
            { lake.defaultProperties["allow_community_extensions"] shouldBe "false" },
            // Refusal sets are IDENTICAL, `enable_external_access` included: the lake adapter
            // opens the setting by not defaulting it, never by letting row data set it.
            { RefusedPropertyKeys.forDialect(Dialect.LAKE) shouldBe RefusedPropertyKeys.forDialect(Dialect.DUCKDB) },
            { RefusedPropertyKeys.isRefused("enable_external_access", RefusedPropertyKeys.forDialect(Dialect.LAKE)) shouldBe true },
        )
    }

    @Test
    fun `a local lake generates NO extension load and NO secret - an air-gapped deployment stays connectable`() {
        // `INSTALL httpfs` would need egress to DuckDB's extension repository, and `TYPE s3`
        // needs httpfs loaded. Emitting either for a lake over paths the process can already
        // reach would turn a working air-gapped configuration into a connect failure.
        // The randomized spill path is exercised through the real pool in LakeSpillIntegrationTest.
        lakeFixed.connectionInit(attachLake()).withoutGeneratedSpill() shouldContainExactly
            listOf(
                "SET GLOBAL allow_extension_repositories = 'forbidden'",
                "ATTACH '${tempDir.resolve("one.db")}' AS \"a1\" (READ_ONLY)",
                "ATTACH '${tempDir.resolve("two.db")}' AS \"a2\" (READ_ONLY)",
                "SET memory_limit = '2048MB'",
                "SET preserve_insertion_order = false",
            )
    }

    @Test
    fun `an S3 lake with the IAM chain loads httpfs and aws and creates a credential-chain secret`() {
        val init =
            lakeFixed.connectionInit(
                lakeDatasource(
                    credentialKind = CredentialKind.NONE,
                    dialectProperties = mapOf("catalog.kind" to "s3", "region" to "us-east-1"),
                ),
            )

        init.withoutGeneratedSpill() shouldContainExactly
            listOf(
                "INSTALL httpfs",
                "LOAD httpfs",
                "INSTALL aws",
                "LOAD aws",
                "SET GLOBAL aws_default_credentials = false",
                "SET GLOBAL allow_extension_repositories = 'forbidden'",
                "CREATE OR REPLACE SECRET dp_lake (TYPE s3, PROVIDER credential_chain, REGION 'us-east-1')",
                "SET memory_limit = '2048MB'",
                "SET preserve_insertion_order = false",
                "SET http_timeout = 10",
                "SET http_retries = 2",
                "SET http_retry_wait_ms = 100",
                "SET http_retry_backoff = 4",
            )
    }

    @Test
    fun `compaction gets a scoped version of either lake secret while ordinary setup keeps its original secret`() {
        val properties =
            mapOf(
                "catalog.kind" to "s3",
                "region" to "us-east-1",
                "endpoint" to "https://object.example.test/",
                "url_style" to "path",
            )
        val cases =
            listOf(
                lakeDatasource(dialectProperties = properties) to "PROVIDER credential_chain",
                lakeDatasource(CredentialKind.PASSWORD, "fixture-id", "fixture-value", properties) to
                    "KEY_ID 'fixture-id', SECRET 'fixture-value'",
            )
        for ((datasource, credentialOptions) in cases) {
            val options = "TYPE s3, $credentialOptions, REGION 'us-east-1', ENDPOINT 'object.example.test', URL_STYLE 'path', USE_SSL true"
            val normal = "CREATE OR REPLACE SECRET dp_lake ($options)"
            val output = "CREATE OR REPLACE SECRET dp_lake_outputs ($options, URL_COMPATIBILITY_MODE false, SCOPE 's3://b/it''s/data/run-')"
            lakeFixed.compactionOutputsSecretStatement(datasource, "s3://b/it's/data/run-") shouldBe output
            lakeFixed.storageInit(datasource).filter { it.startsWith("CREATE OR REPLACE SECRET ") } shouldBe listOf(normal)
            lakeFixed.connectionInit(datasource).filter { it.startsWith("CREATE OR REPLACE SECRET ") } shouldBe listOf(normal)
        }
    }

    @Test
    fun `compaction refuses to create an outputs secret without configured lake credentials`() {
        val catalog = mapOf("catalog.kind" to "s3")
        val cases =
            listOf(
                lakeDatasource(CredentialKind.PASSWORD, "fixture-id", "fixture-value"),
                lakeDatasource(CredentialKind.PASSWORD, "fixture-id", "fixture-value", catalog + ("unsigned" to "true")),
                lakeDatasource(CredentialKind.PASSWORD, "fixture-id", dialectProperties = catalog),
            )
        for (datasource in cases) {
            val failure =
                shouldThrow<IllegalStateException> {
                    lakeFixed.compactionOutputsSecretStatement(datasource, "s3://b/table/data/run-")
                }
            failure.message shouldBe "compaction needs a lake storage secret"
        }
    }

    @Test
    fun `a PUBLIC bucket declares unsigned and gets NO secret at all - the chain validates at create`() {
        val init =
            lakeFixed.connectionInit(
                lakeDatasource(
                    credentialKind = CredentialKind.NONE,
                    dialectProperties = mapOf("catalog.kind" to "s3", "region" to "us-east-1", "unsigned" to "true"),
                ),
            )

        // The extensions still load — only the secret is gone. On a credentials-free box the
        // credential_chain CREATE fails pool init (089 live gate); a public object needs no secret.
        init.withoutGeneratedSpill() shouldContainExactly
            listOf(
                "INSTALL httpfs",
                "LOAD httpfs",
                "INSTALL aws",
                "LOAD aws",
                "SET GLOBAL aws_default_credentials = false",
                "SET GLOBAL allow_extension_repositories = 'forbidden'",
                "SET memory_limit = '2048MB'",
                "SET preserve_insertion_order = false",
                "SET http_timeout = 10",
                "SET http_retries = 2",
                "SET http_retry_wait_ms = 100",
                "SET http_retry_backoff = 4",
            )
    }

    @Test
    fun `unsigned takes only true or false`() {
        val validator = DatasourceValidator()
        assertAll(
            {
                validator
                    .validate(lakeDatasource(dialectProperties = mapOf("unsigned" to "yes")), isCreate = true)
                    .errors
                    .single { it.field == "properties.dialect.unsigned" }
                    .message shouldContain "must be one of"
            },
            {
                validator
                    .validate(lakeDatasource(dialectProperties = mapOf("unsigned" to "false")), isCreate = true)
                    .valid shouldBe true
            },
        )
    }

    @Test
    fun `an Iceberg catalog kind additionally loads iceberg`() {
        val init =
            lake.connectionInit(
                lakeDatasource(
                    credentialKind = CredentialKind.NONE,
                    dialectProperties = mapOf("catalog.kind" to "glue", "catalog.ref" to "123456789012"),
                ),
            )

        // avro precedes iceberg in INSTALL mode too: LOAD iceberg auto-installs it and
        // autoinstall is off (CI, 2026-09-11).
        init.filter { it.startsWith("LOAD") } shouldContainExactly listOf("LOAD httpfs", "LOAD aws", "LOAD avro", "LOAD iceberg")
    }

    @Test
    fun `a bundled extension directory turns the S3 setup into SET + bare LOADs - never an INSTALL`() {
        // 089 §D (the §7.3 spike's CAN verdict, re-probed 2026-11-13): with the directory set, the statements are
        // SET extension_directory first, then bare LOADs — in DuckDB v1.5.6 LOAD reads only
        // already-present files, so an INSTALL would be the ONLY network path, and it is gone.
        val init =
            lakeBundled.connectionInit(
                lakeDatasource(
                    credentialKind = CredentialKind.NONE,
                    dialectProperties = mapOf("catalog.kind" to "s3", "region" to "us-east-1"),
                ),
            )

        init.withoutGeneratedSpill() shouldContainExactly
            listOf(
                "SET extension_directory = '/opt/duckdb/extensions'",
                "LOAD httpfs",
                "LOAD aws",
                "SET GLOBAL aws_default_credentials = false",
                "SET GLOBAL allow_extension_repositories = 'forbidden'",
                "CREATE OR REPLACE SECRET dp_lake (TYPE s3, PROVIDER credential_chain, REGION 'us-east-1')",
                "SET memory_limit = '2048MB'",
                "SET preserve_insertion_order = false",
                "SET http_timeout = 10",
                "SET http_retries = 2",
                "SET http_retry_wait_ms = 100",
                "SET http_retry_backoff = 4",
            )
    }

    @Test
    fun `the bundled Iceberg setup LOADs avro before iceberg, which auto-loads it`() {
        // The spike's hidden-dependency finding: LOAD iceberg auto-loads avro FROM THE
        // DIRECTORY, so a bundle without avro fails iceberg's init — the explicit LOAD avro
        // first keeps that failure about avro.
        val init =
            lakeBundled.connectionInit(
                lakeDatasource(
                    credentialKind = CredentialKind.NONE,
                    dialectProperties = mapOf("catalog.kind" to "glue", "catalog.ref" to "123456789012"),
                ),
            )

        init.filter { it.startsWith("LOAD") } shouldContainExactly
            listOf("LOAD httpfs", "LOAD aws", "LOAD avro", "LOAD iceberg")
        init.none { it.startsWith("INSTALL") } shouldBe true
    }

    /**
     * #818d (record §10 item 7) — every engine that loads `httpfs` ends its setup with the object-store request bounds,
     * literally these four, in this order, after the engine limits; one that loads nothing gets none (the settings do
     * not exist before `httpfs`). Literal text on purpose: a change to a `LakeHttpBounds` constant must go red here
     * and in the stalled-store integration test, never pass silently through a shared reference.
     */
    @Test
    fun `an engine that loads httpfs ends its setup with the HTTP request bounds - every catalog kind, and only then`() {
        val bounds =
            listOf("SET http_timeout = 10", "SET http_retries = 2", "SET http_retry_wait_ms = 100", "SET http_retry_backoff = 4")
        listOf("s3", "glue", "s3_tables", "rest").forEach { kind ->
            withClue(kind) {
                val init =
                    lake.connectionInit(
                        lakeDatasource(credentialKind = CredentialKind.NONE, dialectProperties = mapOf("catalog.kind" to kind)),
                    )
                init.takeLast(bounds.size) shouldContainExactly bounds
                init[init.size - bounds.size - 1] shouldBe "SET preserve_insertion_order = false"
            }
        }
        lake.connectionInit(attachLake()).none { it.startsWith("SET http_") } shouldBe true
        LakeHttpBounds.STATEMENTS shouldContainExactly bounds
    }

    /**
     * #845 (D2) — the managed row's whole setup, literal and in order, without and with the egress proxy: the proxy
     * `SET` is the LAST adapter statement, after the HTTP bounds, so it precedes the §15a lockdown the managed
     * generation runs after this init (ManagedLakeGeneration.LOCKDOWN_STATEMENTS). Literal text on purpose, like the
     * bounds test above.
     */
    @Test
    fun `845 - the managed row's full setup without and with the egress proxy, the proxy SET last`() {
        val withoutProxy =
            listOf(
                "SET extension_directory = '/opt/duckdb/extensions'",
                "LOAD httpfs",
                "LOAD aws",
                "SET GLOBAL aws_default_credentials = false",
                "SET GLOBAL allow_extension_repositories = 'forbidden'",
                "CREATE OR REPLACE SECRET dp_lake (TYPE s3, KEY_ID 'minioadmin', SECRET 'minio-secret', REGION 'us-east-1', " +
                    "ENDPOINT 'minio:9000', URL_STYLE 'path', USE_SSL false)",
                "SET memory_limit = '512MB'",
                "SET preserve_insertion_order = false",
                "SET http_timeout = 10",
                "SET http_retries = 2",
                "SET http_retry_wait_ms = 100",
                "SET http_retry_backoff = 4",
            )
        assertAll(
            { lakeBundled.connectionInit(managedRow(egressProxy = null)).withoutGeneratedSpill() shouldContainExactly withoutProxy },
            {
                lakeBundled.connectionInit(managedRow(egressProxy = "egress-proxy:3128")).withoutGeneratedSpill() shouldContainExactly
                    withoutProxy + "SET http_proxy = 'egress-proxy:3128'"
            },
        )
    }

    @Test
    fun `845 - egress_proxy is accepted only on a managed catalog row and only as host-colon-port`() {
        val validator = DatasourceValidator()
        val key = "properties.dialect.egress_proxy"

        fun errorsFor(dialect: Map<String, Any?>) = validator.validate(lakeDatasource(dialectProperties = dialect), isCreate = true).errors

        val managedCatalog = mapOf("catalog.kind" to "s3", "managed" to "true")
        listOf("egress-proxy:3128", "10.0.0.5:3128", "a:1", "proxy.dp.svc.cluster.local:65535").forEach { good ->
            withClue("'$good' is a host:port") { errorsFor(managedCatalog + ("egress_proxy" to good)) shouldBe emptyList() }
        }
        listOf(
            "egress-proxy",
            "egress-proxy:0",
            "egress-proxy:65536",
            "egress-proxy:123456",
            "http://egress-proxy:3128",
            "egress-proxy:3128/x",
            "user@egress-proxy:3128",
            "[::1]:3128",
            "-egress:3128",
            "egress-:3128",
            "egress proxy:3128",
            "e'x:3128",
            ":3128",
            "a".repeat(254) + ":3128",
        ).forEach { bad ->
            withClue("'$bad' is refused") {
                errorsFor(managedCatalog + ("egress_proxy" to bad)).single { it.field == key }.message shouldContain "host:port"
            }
        }
        // A blank value is refused ONCE, by the generic empty rule, not twice.
        errorsFor(managedCatalog + ("egress_proxy" to " ")).single { it.field == key }.code shouldBe DatasourceErrorCodes.PROPERTY_EMPTY
        // Not the managed row: refused whatever the value's shape.
        listOf(mapOf("catalog.kind" to "s3"), mapOf("catalog.kind" to "s3", "managed" to "false")).forEach { row ->
            withClue(row) {
                errorsFor(row + ("egress_proxy" to "egress-proxy:3128")).single { it.field == key }.message shouldContain "managed: true"
            }
        }
        // Managed, but no object-store client to apply it to.
        errorsFor(mapOf("managed" to "true", "egress_proxy" to "egress-proxy:3128")).single { it.field == key }.message shouldContain
            "catalog.kind"
    }

    @Test
    fun `a bundled local lake still emits no extension install or load statements`() {
        // The directory knob does not reopen what the catalog.kind conditional closes: a lake
        // over reachable paths needs no extensions, and SET extension_directory would be noise.
        lakeBundled.connectionInit(lakeDatasource()).none {
            it.startsWith("SET extension_directory") || it.startsWith("INSTALL") || it.startsWith("LOAD")
        } shouldBe true
    }

    @Test
    fun `a directory that would need escaping inside a SQL literal is refused at construction`() {
        // The temp_directory grammar's twin: the value interpolates into SET extension_directory
        // = '<dir>', so quotes, backslashes, whitespace, control characters and relative paths
        // are refused, not escaped — an operator value, refused anyway as defense in depth.
        listOf(
            "opt/duckdb/extensions",
            "/opt/duckdb/extensions ' OR '1'='1",
            "/opt/duckdb/my extensions",
            "/opt/duckdb\\extensions",
            "/opt/duckdb\\extensions",
            "/opt/duckdb\textensions",
        ).forEach { bad ->
            val failure = shouldThrow<IllegalArgumentException> { LakeDialectAdapter(extensionDirectory = bad) }
            withClue("refusal for '$bad' names the key") {
                failure.message.orEmpty() shouldContain "datapipelines.duckdb.extension-directory"
            }
        }
    }

    @Test
    fun `DialectAdapters binds the directory only for LAKE and only when set`() {
        assertAll(
            // LAKE + directory -> the bundled adapter, whose init leads with the SET.
            {
                DialectAdapters
                    .forDialect(Dialect.LAKE, "/opt/duckdb/extensions")
                    .connectionInit(
                        lakeDatasource(
                            credentialKind = CredentialKind.NONE,
                            dialectProperties = mapOf("catalog.kind" to "s3"),
                        ),
                    ).first() shouldBe "SET extension_directory = '/opt/duckdb/extensions'"
            },
            // LAKE without one -> the same directory-free singleton as ever.
            { DialectAdapters.forDialect(Dialect.LAKE, null) shouldBe DialectAdapters.forDialect(Dialect.LAKE) },
            // Every other dialect ignores the parameter outright.
            {
                DialectAdapters.forDialect(Dialect.POSTGRES, "/opt/duckdb/extensions") shouldBe
                    DialectAdapters.forDialect(Dialect.POSTGRES)
            },
            {
                DialectAdapters.forDialect(Dialect.DUCKDB, "/opt/duckdb/extensions") shouldBe
                    DialectAdapters.forDialect(Dialect.DUCKDB)
            },
        )
    }

    @Test
    fun `DialectAdapters binds the operator memory limit only for LAKE and only when set - either param alone still builds`() {
        assertAll(
            // LAKE + memory limit, no directory -> still the bundled (non-singleton) adapter.
            {
                DialectAdapters
                    .forDialect(Dialect.LAKE, null, "8GB")
                    .connectionInit(lakeDatasource())
                    .single { it.startsWith("SET memory_limit") } shouldBe "SET memory_limit = '8GB'"
            },
            // LAKE with neither -> the directory-free, memory-limit-free singleton.
            { DialectAdapters.forDialect(Dialect.LAKE, null, null) shouldBe DialectAdapters.forDialect(Dialect.LAKE) },
            // Every other dialect ignores the parameter outright, same as the directory.
            {
                DialectAdapters.forDialect(Dialect.POSTGRES, null, "8GB") shouldBe
                    DialectAdapters.forDialect(Dialect.POSTGRES)
            },
        )
    }

    @Test
    fun `an explicit key pair travels in the credential, quote-escaped, and never in properties`() {
        val init =
            lake.connectionInit(
                lakeDatasource(
                    credentialKind = CredentialKind.PASSWORD,
                    username = "AKIAEXAMPLE",
                    secret = "s3cr3t'with''quotes",
                    dialectProperties = mapOf("catalog.kind" to "s3", "endpoint" to "minio:9000", "url_style" to "path"),
                ),
            )

        val secret = init.single { it.startsWith("CREATE OR REPLACE SECRET") }
        assertAll(
            { secret shouldContain "KEY_ID 'AKIAEXAMPLE'" },
            // Single quotes doubled: the ONE interpolation this adapter does, escaped at it.
            { secret shouldContain "SECRET 's3cr3t''with''''quotes'" },
            { secret shouldContain "ENDPOINT 'minio:9000'" },
            { secret shouldContain "URL_STYLE 'path'" },
            // A declared endpoint is a deliberate non-AWS target (MinIO, on-prem), which is
            // plain HTTP in every deployment of it that exists.
            { secret shouldContain "USE_SSL false" },
            { secret shouldNotContain "credential_chain" },
        )
    }

    @Test
    fun `the endpoint's scheme decides USE_SSL and DuckDB receives host and port only (dp-lake call 24)`() {
        fun secretFor(endpoint: String): String =
            lake
                .connectionInit(
                    lakeDatasource(
                        credentialKind = CredentialKind.PASSWORD,
                        username = "AKIAEXAMPLE",
                        secret = "s3cr3t",
                        dialectProperties = mapOf("catalog.kind" to "s3", "endpoint" to endpoint),
                    ),
                ).single { it.startsWith("CREATE OR REPLACE SECRET") }

        val https = secretFor("https://s3.eu-central-1.example.com/")
        val http = secretFor("http://minio:9000")
        val bare = secretFor("minio:9000")
        assertAll(
            { https shouldContain "ENDPOINT 's3.eu-central-1.example.com'" },
            { https shouldContain "USE_SSL true" },
            { https shouldNotContain "USE_SSL false" },
            { https shouldNotContain "https://" },
            { http shouldContain "ENDPOINT 'minio:9000'" },
            { http shouldContain "USE_SSL false" },
            { http shouldNotContain "http://" },
            // Scheme-less keeps the pre-#785 reading: a declared non-AWS endpoint is plain HTTP.
            { bare shouldContain "ENDPOINT 'minio:9000'" },
            { bare shouldContain "USE_SSL false" },
        )
    }

    @Test
    fun `the pool config carries the init statements joined into HikariCP's single slot`() {
        val config = lakeFixed.buildHikariConfig(attachLake())

        requireNotNull(config.connectionInitSql).replace(Regex("SET temp_directory = '[^']*'; "), "") shouldBe
            "SET GLOBAL allow_extension_repositories = 'forbidden'; " +
            "ATTACH '${tempDir.resolve("one.db")}' AS \"a1\" (READ_ONLY); " +
            "ATTACH '${tempDir.resolve("two.db")}' AS \"a2\" (READ_ONLY); " +
            "SET memory_limit = '2048MB'; " +
            "SET preserve_insertion_order = false"
    }

    @Test
    fun `an unknown or ill-valued dialect key is refused, naming what is accepted`() {
        val validator = DatasourceValidator()

        val unknown = validator.validate(lakeDatasource(dialectProperties = mapOf("catalogue.kind" to "s3")), isCreate = true)
        val badEnum = validator.validate(lakeDatasource(dialectProperties = mapOf("catalog.kind" to "hdfs")), isCreate = true)

        assertAll(
            { unknown.errors.single { it.field == "properties.dialect.catalogue.kind" }.message shouldContain "accepted keys are" },
            { badEnum.errors.single { it.field == "properties.dialect.catalog.kind" }.message shouldContain "must be one of" },
            { validator.validate(lakeDatasource(dialectProperties = mapOf("catalog.kind" to "s3")), isCreate = true).valid shouldBe true },
        )
    }

    @Test
    fun `every OTHER dialect refuses the whole dialect namespace rather than ignoring it`() {
        // The default implementation, and the point of it: a dialect gains `dialect.*` keys by
        // DECLARING them. Silently accepting an unrecognized key would let a typo look like a
        // working setting — the exact failure this typed namespace exists to avoid.
        DialectAdapters.all().filter { it.dialect != Dialect.LAKE }.forEach { adapter ->
            withClue("${adapter.dialect.wire} silently accepted a dialect.* key") {
                adapter.validateDialectProperties(mapOf("warehouse" to "wh")).valid shouldBe false
            }
        }
        // …and every one of them generates no connect-time SQL, so the pool build is unchanged.
        DialectAdapters.all().filter { it.dialect != Dialect.LAKE }.forEach { adapter ->
            adapter.connectionInit(Fixtures.forDialect(adapter.dialect)) shouldBe emptyList()
        }
    }

    @Test
    fun `LAKE takes the IAM chain or a key pair, and refuses a token`() {
        assertAll(
            { lake.supportedCredentialKinds shouldBe setOf(CredentialKind.NONE, CredentialKind.PASSWORD) },
            { lake.namespaceShape shouldBe NamespaceShape.CATALOG_AND_SCHEMA },
            // Two BROWSABLE levels here, one on the embedded twin — the lock is why.
            { lake.namespaceShape.levels shouldBe 2 },
            { embedded.namespaceShape.levels shouldBe 1 },
        )
    }

    // ---------------------------------------------------------- 089 §D: engine limits

    private fun List<String>.withoutGeneratedSpill(): List<String> = filterNot { it.startsWith("SET temp_directory = ") }

    @Test
    fun `declared limit properties become SET statements after the attach setup`() {
        val init =
            lakeFixed.connectionInit(
                lakeDatasource(
                    dialectProperties =
                        mapOf(
                            "memory_limit" to "512MB",
                            "threads" to 4,
                            "temp_directory" to "${tempDir.absolutePath}/spill",
                        ),
                ),
            )

        init shouldContainExactly
            listOf(
                "SET GLOBAL allow_extension_repositories = 'forbidden'",
                "SET memory_limit = '512MB'",
                "SET threads = 4",
                "SET temp_directory = '${tempDir.absolutePath}/spill'",
                "SET preserve_insertion_order = false",
            )
    }

    @Test
    fun `the default memory limit is 25 percent of the container, floored at 64MB and capped at 4GB`() {
        fun defaultFor(totalBytes: Long): String =
            LakeDialectAdapter { totalBytes }
                .connectionInit(lakeDatasource())
                .single { it.startsWith("SET memory_limit") }

        assertAll(
            // 8 GiB / 4 = 2048MB — the plain fraction.
            { defaultFor(8L * 1024 * 1024 * 1024) shouldBe "SET memory_limit = '2048MB'" },
            // 64 GiB / 4 = 16 GiB, hard-capped: an uncapped fraction of a large host would let
            // one lake query evict the JVM it shares the box with.
            { defaultFor(64L * 1024 * 1024 * 1024) shouldBe "SET memory_limit = '4096MB'" },
            // 128 MiB / 4 = 32MB, floored: below 64MB the engine cannot usefully spill or scan.
            { defaultFor(128L * 1024 * 1024) shouldBe "SET memory_limit = '64MB'" },
        )
    }

    // ------------------------------------------------------- 153 (#136): operator default

    @Test
    fun `the operator default memory limit - empty keeps the derived default exactly`() {
        // Guard (1): empty (the shipped default) must not change today's behavior at all —
        // 8 GiB / 4 = 2048MB, the same figure the derived-default test above pins.
        LakeDialectAdapter(defaultMemoryLimit = null) { 8L * 1024 * 1024 * 1024 }
            .connectionInit(lakeDatasource())
            .single { it.startsWith("SET memory_limit") } shouldBe "SET memory_limit = '2048MB'"
    }

    @Test
    fun `the operator default memory limit is used verbatim, uncapped, when no datasource value is set`() {
        // Guard (2): 8GB stays 8GB — no MB conversion, no 4 GiB cap (the cap is only on the
        // DERIVED default; an explicit number, operator or datasource, is not capped). Pinned
        // at 64 GiB container so an uncapped derived default (16 GiB) would visibly differ from
        // the operator's 8GB if the wiring were wrong.
        LakeDialectAdapter(defaultMemoryLimit = "8GB") { 64L * 1024 * 1024 * 1024 }
            .connectionInit(lakeDatasource())
            .single { it.startsWith("SET memory_limit") } shouldBe "SET memory_limit = '8GB'"
    }

    @Test
    fun `a datasource's own memory_limit still wins over the operator default`() {
        // Guard (3): precedence is datasource property > operator default > derived default.
        LakeDialectAdapter(defaultMemoryLimit = "8GB") { 8L * 1024 * 1024 * 1024 }
            .connectionInit(lakeDatasource(dialectProperties = mapOf("memory_limit" to "512MB")))
            .single { it.startsWith("SET memory_limit") } shouldBe "SET memory_limit = '512MB'"
    }

    @Test
    fun `an invalid operator default memory limit is refused at construction, naming the key`() {
        // Guard (4): the same grammar as properties.dialect.memory_limit, but this is an
        // OPERATOR value — refused at construction (DomainConfiguration.kt eagerly constructs
        // one at Spring context start, so this is also the startup failure path).
        val failure = shouldThrow<IllegalArgumentException> { LakeDialectAdapter(defaultMemoryLimit = "notasize") }
        withClue("refusal for 'notasize' names the key") {
            failure.message.orEmpty() shouldContain "datapipelines.duckdb.memory-limit"
        }
    }

    @Test
    fun `bad limit values are refused at validation, and the valid ones pass`() {
        val validator = DatasourceValidator()

        fun errorsOf(properties: Map<String, Any?>) =
            validator
                .validate(lakeDatasource(dialectProperties = properties), isCreate = true)
                .errors

        assertAll(
            { errorsOf(mapOf("memory_limit" to "lots")).single().field shouldBe "properties.dialect.memory_limit" },
            // A percentage of an unknown base is not a size this adapter will set.
            { errorsOf(mapOf("memory_limit" to "25%")).single().field shouldBe "properties.dialect.memory_limit" },
            { errorsOf(mapOf("threads" to 0)).single().field shouldBe "properties.dialect.threads" },
            { errorsOf(mapOf("threads" to -2)).single().field shouldBe "properties.dialect.threads" },
            { errorsOf(mapOf("threads" to "abc")).single().field shouldBe "properties.dialect.threads" },
            // Relative, and an injection-shaped value — the string-literal boundary's refusal.
            { errorsOf(mapOf("temp_directory" to "relative/path")).single().field shouldBe "properties.dialect.temp_directory" },
            { errorsOf(mapOf("temp_directory" to "/tmp/with space")).single().field shouldBe "properties.dialect.temp_directory" },
            { errorsOf(mapOf("temp_directory" to "/tmp/x'); DROP")).single().field shouldBe "properties.dialect.temp_directory" },
            {
                validator
                    .validate(
                        lakeDatasource(
                            dialectProperties = mapOf("memory_limit" to "1.5GB", "threads" to 8, "temp_directory" to "/data/spill"),
                        ),
                        isCreate = true,
                    ).valid shouldBe true
            },
        )
    }

    @Test
    fun `the limit keys are declared - a typo in one is still an unknown-key refusal`() {
        val errors =
            DatasourceValidator()
                .validate(lakeDatasource(dialectProperties = mapOf("memory_lmit" to "2GB")), isCreate = true)
                .errors

        errors.single { it.field == "properties.dialect.memory_lmit" }.message shouldContain "memory_limit"
    }

    private fun attachLake(): Datasource =
        lakeDatasource(
            dialectProperties =
                mapOf("attach" to "a1=${tempDir.resolve("one.db")}, a2=${tempDir.resolve("two.db")}"),
        )

    /** The registrar's managed row (`ManagedLakeDatasourceRegistrar.desiredDatasource`'s shape), with an optional proxy. */
    private fun managedRow(egressProxy: String?): Datasource =
        lakeDatasource(
            credentialKind = CredentialKind.PASSWORD,
            username = "minioadmin",
            secret = "minio-secret",
            dialectProperties =
                buildMap {
                    put("catalog.kind", "s3")
                    put("managed", "true")
                    put("region", "us-east-1")
                    put("endpoint", "http://minio:9000")
                    put("url_style", "path")
                    put("memory_limit", "512MB")
                    egressProxy?.let { put(LakeHttpBounds.EGRESS_PROXY_KEY, it) }
                },
        )

    private fun lakeDatasource(
        credentialKind: CredentialKind = CredentialKind.NONE,
        username: String? = null,
        secret: String? = null,
        dialectProperties: Map<String, Any?> = emptyMap(),
    ): Datasource =
        Datasource(
            name = "lake_ds",
            displayName = "Lake",
            dialect = Dialect.LAKE,
            jdbcUrl = "jdbc:duckdb::memory:",
            username = username,
            credentialKind = credentialKind,
            secret = secret,
            properties = DatasourceProperties(dialect = dialectProperties),
        )

    private fun seedDuckDbFile(
        file: String,
        column: String,
    ) = DriverManager.getConnection("jdbc:duckdb:${tempDir.resolve("$file.db")}").use { seed ->
        seed.createStatement().use {
            it.execute("CREATE SCHEMA sales")
            it.execute("CREATE TABLE sales.orders(id INTEGER, $column VARCHAR)")
        }
    }

    @Test
    fun `a lake reads a local PARQUET file through the real pool, which the embedded adapter cannot`() {
        // The prompt's fixture: a file-backed Parquet read, not a real S3. DuckDB writes the file
        // through a plain connection (no lock), and the LAKE pool then reads it with
        // `read_parquet` — the shape a lake query takes once the registry rewrites a registered
        // table to it. The embedded adapter cannot even open it: `enable_external_access = false`
        // closes the filesystem, which is the whole reason the two adapters are two dialects.
        val parquet = tempDir.resolve("orders.parquet")
        DriverManager.getConnection("jdbc:duckdb:").use { writer ->
            writer.createStatement().use {
                it.execute("COPY (SELECT 1 AS id, 'a' AS label UNION ALL SELECT 2, 'b') TO '$parquet' (FORMAT PARQUET)")
            }
        }

        HikariDataSource(lake.buildHikariConfig(lakeDatasource())).use { pool ->
            pool.connection.use { connection ->
                countOf(connection, "SELECT count(*) FROM read_parquet('$parquet')") shouldBe 2
            }
        }

        // …and the same read under the embedded adapter's lock is refused.
        val refused =
            runCatching {
                HikariDataSource(embedded.buildHikariConfig(embeddedDuckDb())).use { pool ->
                    pool.connection.use { connection -> countOf(connection, "SELECT count(*) FROM read_parquet('$parquet')") }
                }
            }.exceptionOrNull()
        withClue("the embedded DuckDB adapter read a local Parquet file — its external-access lock has regressed") {
            refused shouldNotBe null
        }
    }

    @Test
    fun `a readonly lake builds a pool - the duckdb driver's setReadOnly refusal is not pushed to it`() {
        // 089 §F, found live by the MinIO suite: HikariCP applies the pool's readOnly flag to
        // every new connection at init, and DuckDB's driver THROWS from setReadOnly — so an
        // unguarded flag failed the ENTIRE pool build of a readonly lake (which is what the
        // demo's sample-lake is). The DuckDB-family adapters declare
        // driverSupportsConnectionReadOnly = false instead; both are pinned here because the
        // flag must also stay SET for drivers that honor it (the H2 pool test covers that half).
        val readonlyLake = lakeDatasource().copy(isReadonly = true)
        assertAll(
            { lake.buildHikariConfig(readonlyLake).isReadOnly shouldBe false },
            { embedded.buildHikariConfig(readonlyLake.copy(dialect = Dialect.DUCKDB)).isReadOnly shouldBe false },
        )
        // …and the pool that config builds actually opens (the pre-fix failure was at init).
        HikariDataSource(lake.buildHikariConfig(readonlyLake)).use { pool ->
            pool.connection.use { connection ->
                countOf(connection, "SELECT 1") shouldBe 1
            }
        }
    }

    private fun embeddedDuckDb(): Datasource =
        Datasource(
            name = "embedded_ds",
            displayName = "Embedded DuckDB",
            dialect = Dialect.DUCKDB,
            jdbcUrl = "jdbc:duckdb::memory:",
            credentialKind = CredentialKind.NONE,
        )
}
