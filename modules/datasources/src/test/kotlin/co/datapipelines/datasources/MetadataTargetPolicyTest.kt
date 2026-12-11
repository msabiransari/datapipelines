package co.datapipelines.datasources

import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * [MetadataTargetPolicy] (#1236, datasources.md §5.9): the table of ways a PostgreSQL datasource can end up in the
 * metadata database, or signed in as one of its logins, each read the way the DRIVER would read it — and the ways it
 * can come close and must stay allowed.
 */
class MetadataTargetPolicyTest {
    private val policy =
        MetadataTargetPolicy.of(
            metadataUrl = "jdbc:postgresql://meta.internal:5432/datapipelines",
            logins = setOf("dp_runtime", "dp_migrator"),
            hostAliases = MetadataHostAliases.parse("meta-alias.internal, 10.0.0.5"),
        )

    /** The same database on the machine the application runs on: where a URL that names no host goes. */
    private val local = MetadataTargetPolicy.of("jdbc:postgresql:datapipelines", setOf("dp_runtime", "dp_migrator"))

    private fun pg(
        url: String,
        username: String? = "business",
        jdbc: Map<String, String> = emptyMap(),
        hikari: Map<String, Any?> = emptyMap(),
    ) = Fixtures.postgres(jdbcUrl = url, properties = DatasourceProperties(hikari = hikari, jdbc = jdbc)).copy(username = username)

    // ------------------------------------------------------------------ the target rule

    @Test
    fun `every URL that reaches the metadata database is refused, whoever signs in`() {
        listOf(
            "jdbc:postgresql://meta.internal:5432/datapipelines",
            "jdbc:postgresql://meta.internal/datapipelines",
            "jdbc:postgresql://META.Internal.:5432/datapipelines",
            "jdbc:postgresql://meta.internal/data%70ipelines",
            "jdbc:postgresql://meta.internal:5432/datapipelines?ssl=true&connectTimeout=5",
            "jdbc:postgresql://meta-alias.internal/datapipelines",
            "jdbc:postgresql://10.0.0.5:5432/datapipelines",
            "jdbc:postgresql://10.5/datapipelines",
            // Every host of a multi-host list counts, wherever it stands in the list.
            "jdbc:postgresql://standby.internal:5432,meta.internal:5432/datapipelines",
            "jdbc:postgresql://meta.internal,standby.internal:6000/datapipelines",
            // The driver's own arguments, which override what the URL says before the question mark.
            "jdbc:postgresql://elsewhere.internal/other?PGHOST=meta.internal&PGDBNAME=datapipelines",
        ).forEach { url -> withClue(url) { policy.refusalFor(pg(url)) shouldBe MetadataTargetReason.TARGET } }
    }

    @Test
    fun `connection properties that redirect the target are followed`() {
        listOf(
            mapOf("PGHOST" to "meta.internal"),
            mapOf("PGHOST" to "elsewhere.internal", "PGDBNAME" to "datapipelines"),
        ).forEach { properties ->
            // Whatever the driver makes of each, the policy must agree with the driver's own reading.
            val read = PostgresEffectiveTarget.resolve("jdbc:postgresql://meta.internal/other", properties, "business")
            val reaches = read == null || (read.database == "datapipelines" && HostPort("meta.internal", 5432) in read.hosts)
            withClue("$properties reads as $read") {
                (policy.refusalFor(pg("jdbc:postgresql://meta.internal/other", jdbc = properties)) != null) shouldBe reaches
            }
        }
    }

    @Test
    fun `a URL that names no database means the one named after the login`() {
        policy.refusalFor(pg("jdbc:postgresql://meta.internal/", username = "datapipelines")) shouldBe MetadataTargetReason.TARGET
        policy.refusalFor(pg("jdbc:postgresql://meta.internal/", username = "business")) shouldBe null
    }

    @Test
    fun `a URL that names no host means this machine`() {
        listOf(
            "jdbc:postgresql:datapipelines",
            "jdbc:postgresql:///datapipelines",
            "jdbc:postgresql://localhost/datapipelines",
            "jdbc:postgresql://127.0.0.1:5432/datapipelines",
            "jdbc:postgresql://[::1]/datapipelines",
        ).forEach { url -> withClue(url) { local.refusalFor(pg(url)) shouldBe MetadataTargetReason.TARGET } }
        local.refusalFor(pg("jdbc:postgresql:datapipelines", username = "datapipelines")) shouldBe MetadataTargetReason.TARGET
        local.refusalFor(pg("jdbc:postgresql:other")) shouldBe null
    }

    @Test
    fun `a target nobody can determine is refused as a match`() {
        listOf(
            "jdbc:postgresql://elsewhere.internal/other?service=prod",
            "jdbc:postgresql://elsewhere.internal/other?SERVICE=prod",
            "jdbc:postgresql://elsewhere.internal/oth%zzer",
            "jdbc:postgresql://elsewhere.internal:notaport/other",
            "jdbc:postgresql://elsewhere.internal:70000/other",
        ).forEach { url -> withClue(url) { policy.refusalFor(pg(url)) shouldBe MetadataTargetReason.TARGET } }
        policy.refusalFor(pg("jdbc:postgresql://elsewhere.internal/other", jdbc = mapOf("service" to "prod"))) shouldBe
            MetadataTargetReason.TARGET
        // A pool built from a DataSource class connects wherever its own properties say, not where the URL does.
        policy.refusalFor(
            pg(
                "jdbc:postgresql://elsewhere.internal/other",
                hikari = mapOf("dataSourceClassName" to "org.postgresql.ds.PGSimpleDataSource"),
            ),
        ) shouldBe MetadataTargetReason.TARGET
    }

    @Test
    fun `a value the server would cut short is judged by what the server would use`() {
        // The start-up packet ends each value at a NUL: the first of these names the database `datapipelines` on the wire.
        listOf(
            pg("jdbc:postgresql://meta.internal/datapipelines%00x"),
            pg("jdbc:postgresql://meta.internal/other%00database%00datapipelines"),
            pg("jdbc:postgresql://meta.internal/other", username = "business\u0000user\u0000dp_runtime"),
            pg("jdbc:postgresql://meta.internal/other?ApplicationName=x%00database%00datapipelines"),
            pg("jdbc:postgresql://meta.internal/other", jdbc = mapOf("ApplicationName" to "x\u0000user\u0000dp_runtime")),
        ).forEach { withClue("${it.jdbcUrl} as ${it.username}") { policy.refusalFor(it) shouldBe MetadataTargetReason.TARGET } }

        val longest = "d".repeat(63)
        MetadataTargetPolicy
            .of("jdbc:postgresql://meta.internal/$longest", setOf("dp_runtime"))
            .refusalFor(pg("jdbc:postgresql://meta.internal/${longest}x")) shouldBe MetadataTargetReason.TARGET
    }

    // ------------------------------------------------------------------ the login rule

    @Test
    fun `either metadata login is refused on any database, however it is named`() {
        listOf("dp_runtime", "dp_migrator").forEach { login ->
            listOf(
                pg("jdbc:postgresql://elsewhere.internal/other", username = login),
                pg("jdbc:postgresql://meta.internal/other", username = login),
                pg("jdbc:postgresql://elsewhere.internal/other?user=$login"),
                pg("jdbc:postgresql://elsewhere.internal/other", jdbc = mapOf("user" to login)),
            ).forEach {
                withClue("$login in ${it.jdbcUrl} ${it.properties.jdbc}") {
                    policy.refusalFor(it) shouldBe MetadataTargetReason.LOGIN
                }
            }
        }
    }

    @Test
    fun `a login the URL itself carries in the metadata settings is reserved too`() {
        val embedded = MetadataTargetPolicy.of("jdbc:postgresql://meta.internal/datapipelines?user=dp_url_login", setOf("dp_runtime"))

        embedded.refusalFor(pg("jdbc:postgresql://elsewhere.internal/other", username = "dp_url_login")) shouldBe MetadataTargetReason.LOGIN
    }

    // ------------------------------------------------------------------ what stays allowed

    @Test
    fun `a separate database, host or port under its own login is an ordinary datasource`() {
        listOf(
            "jdbc:postgresql://meta.internal:5432/warehouse",
            "jdbc:postgresql://meta.internal:5433/datapipelines",
            "jdbc:postgresql://other.internal:5432/datapipelines",
            "jdbc:postgresql://meta-alias.internal/warehouse",
            // PostgreSQL's database names are case-sensitive: this one is another database.
            "jdbc:postgresql://meta.internal/DataPipelines",
        ).forEach { url -> withClue(url) { policy.refusalFor(pg(url)) shouldBe null } }
    }

    @Test
    fun `only POSTGRES datasources are judged`() {
        Dialect.entries.filter { it != Dialect.POSTGRES }.forEach { dialect ->
            withClue(dialect) { policy.refusalFor(Fixtures.forDialect(dialect).copy(username = "dp_runtime")) shouldBe null }
        }
    }

    @Test
    fun `no policy refuses nothing`() {
        val metadata = pg("jdbc:postgresql://meta.internal:5432/datapipelines", username = "dp_runtime")
        MetadataTargetPolicy.NONE.refusalFor(metadata) shouldBe null
    }

    // ------------------------------------------------------------------ what a refusal says

    @Test
    fun `a refusal carries the code, an escaped name and the reason - never the URL, the host or the login`() {
        val row =
            pg("jdbc:postgresql://meta.internal:5432/datapipelines?password=hunter2", username = "dp_runtime")
                .copy(name = "bad\nname=forged", secret = "s3cr3t-value")

        val refused = shouldThrow<MetadataTargetForbiddenException> { policy.requireAllowed(row) }

        refused.code shouldBe DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN
        refused.details shouldBe mapOf("datasource" to "bad\\u000aname\\u003dforged", "reason" to "target")
        val said = "${refused.message} ${refused.details}"
        listOf("jdbc:", "meta.internal", "dp_runtime", "hunter2", "s3cr3t-value", "\n").forEach { said shouldNotContain it }
    }

    @Test
    fun `a name is bounded in a diagnostic`() {
        "x".repeat(5_000).safeForDiagnostics().length shouldBe 128
    }

    // ------------------------------------------------------------------ save-time validation

    @Test
    fun `a refused datasource fails validation on the field that is wrong, and a safe one passes`() {
        val validator = DatasourceValidator(metadataTargets = policy)

        listOf(true, false).forEach { isCreate ->
            fun errors(datasource: Datasource) = validator.validate(datasource, isCreate).errors.map { it.code to it.field }
            errors(pg("jdbc:postgresql://meta.internal/datapipelines")) shouldContainExactly
                listOf(DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN to "jdbc_url")
            errors(pg("jdbc:postgresql://meta.internal/warehouse", username = "dp_migrator")) shouldContainExactly
                listOf(DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN to "username")
            errors(pg("jdbc:postgresql://meta.internal/warehouse")) shouldBe emptyList()
        }
    }

    // ------------------------------------------------------------------ the aliases setting

    @Test
    fun `the alias list is hosts, folded to one spelling each`() {
        MetadataHostAliases.parse(null) shouldBe emptySet()
        MetadataHostAliases.parse("  ") shouldBe emptySet()
        MetadataHostAliases.parse("DB.Internal., 10.5 ,[::1],db.internal") shouldContainExactlyInAnyOrder
            setOf("db.internal", "10.0.0.5", HostNames.LOOPBACK)
    }

    @Test
    fun `an alias that is not a host is refused by position, without repeating it`() {
        listOf("a,b:5432", "a,", "a,jdbc:postgresql://x", "a,b c").forEach { raw ->
            val refused = shouldThrow<IllegalArgumentException> { MetadataHostAliases.parse(raw) }
            withClue(raw) { refused.message shouldContain "${MetadataHostAliases.CONFIG_KEY} entry 2" }
        }
    }
}
