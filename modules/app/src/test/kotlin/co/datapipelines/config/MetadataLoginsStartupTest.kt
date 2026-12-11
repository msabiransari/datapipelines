package co.datapipelines.config

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.MetadataLogins
import co.datapipelines.MetadataLoginsInitializer
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

/**
 * The metadata logins' refusals at REAL start-up (#1236): the application is booted against an empty database with one
 * thing wrong, and afterwards the database still holds nothing — no table, no migration history, no schema. Which
 * rule refuses what is [ConfigValidatorMetadataDatabaseTest]'s and [MetadataLoginGuardIntegrationTest]'s; this is that
 * either of them comes before the first migration.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MetadataLoginsStartupTest {
    private val postgres get() = SharedPostgres.postgres
    private lateinit var url: String

    @BeforeEach
    fun emptyDatabase() {
        url = SharedPostgres.scratchDatabase("metadata_logins_startup")
        MetadataLogins.provision(url, postgres.username, postgres.password)
    }

    @Test
    fun `no migration login`() {
        refused("--${MetadataLoginsInitializer.OFF}=true") shouldContain "SPRING_FLYWAY_USER"
    }

    @Test
    fun `no migration password`() {
        refused("--spring.flyway.user=${MetadataLogins.MIGRATOR}") shouldContain "SPRING_FLYWAY_PASSWORD"
    }

    @Test
    fun `one login for both jobs`() {
        refused("--spring.flyway.user=${MetadataLogins.RUNTIME}", "--spring.flyway.password=${postgres.password}") shouldContain
            "two different ones"
    }

    @Test
    fun `a placeholder naming another login`() {
        val said = refused(*migrator(), "--spring.flyway.placeholders.runtimeRole=x\"; CREATE TABLE planted (id INT); --")

        said shouldContain "spring.flyway.placeholders.runtimeRole"
        said shouldNotContain "planted"
    }

    @Test
    fun `a runtime login that is not an identifier`() {
        refused(*migrator(), runtime = "x\"; CREATE TABLE planted (id INT); --") shouldContain "spring.datasource.username"
    }

    @Test
    fun `the database's administrator as the runtime login`() {
        refused(*migrator(), runtime = postgres.username) shouldContain "the runtime login is a superuser"
    }

    private fun migrator() = arrayOf("--spring.flyway.user=${MetadataLogins.MIGRATOR}", "--spring.flyway.password=${postgres.password}")

    /** Boots, requires the boot to fail, requires the database to be as empty as it was, and returns what was said. */
    private fun refused(
        vararg arguments: String,
        runtime: String = MetadataLogins.RUNTIME,
    ): String {
        val failure =
            shouldThrow<Exception> {
                SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*settings(runtime), *arguments).close()
            }

        val objects =
            JdbcTemplate(DriverManagerDataSource(url, postgres.username, postgres.password)).queryForList(
                "SELECT relname FROM pg_class WHERE relnamespace = 'public'::regnamespace " +
                    "UNION ALL SELECT nspname FROM pg_namespace WHERE nspname = 'customer_auth'",
                String::class.java,
            )
        withClue("the refused start changed the database") { objects shouldBe emptyList() }
        return generateSequence<Throwable>(failure) { it.cause }.last().message.orEmpty()
    }

    private fun settings(runtime: String) =
        arrayOf(
            "--server.port=0",
            "--management.server.port=0",
            "--spring.datasource.url=$url",
            "--spring.datasource.username=$runtime",
            "--spring.datasource.password=${postgres.password}",
            "--datapipelines.redis.host=${SharedRedis.host}",
            "--datapipelines.redis.port=${SharedRedis.port}",
            "--datapipelines.redis.password=${SharedRedis.PASSWORD}",
            "--datapipelines.jwt.secret=$SECRET",
            "--datapipelines.db.encryption-key=$SECRET",
            "--datapipelines.auth.local.enabled=true",
        )

    private companion object {
        private val SECRET = ConfigSnapshots.secret(32)
    }
}
