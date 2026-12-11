package co.datapipelines.config

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/** The §2 / §7 / §3.26 rules #1236 added: the metadata database's two logins, and the other names of its host. */
class ConfigValidatorMetadataDatabaseTest {
    private fun violations(change: ConfigSnapshot.() -> ConfigSnapshot) =
        ConfigValidator.validate(ConfigSnapshots.valid().change()).violations

    private fun runtimeLogin(login: String): ConfigSnapshot.() -> ConfigSnapshot =
        { copy(datasourceUsername = login, flywayPlaceholders = mapOf("runtimeRole" to login)) }

    @Test
    fun `two separate logins start cleanly`() {
        violations { this }.shouldBeEmpty()
        // Set to the application's own URL it says nothing new.
        violations { copy(flywayUrl = datasourceUrl) }.shouldBeEmpty()
        violations { copy(metadataHostAliases = "db-2.internal,10.0.0.5") }.shouldBeEmpty()
    }

    @Test
    fun `a missing migration login or password refuses startup and names the variable to set`() {
        listOf(null, "", "  ").forEach { absent ->
            violations { copy(flywayUser = absent) }.also { it shouldHaveSize 1 }.single() shouldContain "SPRING_FLYWAY_USER"
            violations { copy(flywayPassword = absent) }.also { it shouldHaveSize 1 }.single() shouldContain "SPRING_FLYWAY_PASSWORD"
        }
    }

    @Test
    fun `one login for both jobs refuses startup`() {
        violations { copy(flywayUser = datasourceUsername) }.also { it shouldHaveSize 1 }.single() shouldContain "two different ones"
    }

    @Test
    fun `migrations pointed at another database refuse startup`() {
        violations { copy(flywayUrl = "jdbc:postgresql://elsewhere.internal/other") }.also { it shouldHaveSize 1 }.single() shouldContain
            "spring.flyway.url"
    }

    @Test
    fun `a login that is not a plain identifier refuses startup before any SQL could hold it`() {
        listOf(
            "bad\"; DROP TABLE users; --",
            "1starts_with_digit",
            "has space",
            "dash-ed",
            "x".repeat(64),
            "naïve",
            "line\nbreak",
        ).forEach { login ->
            withClue(login) {
                violations(runtimeLogin(login)).also { it shouldHaveSize 1 }.single() shouldContain "spring.datasource.username"
                violations { copy(flywayUser = login) }.also { it shouldHaveSize 1 }.single() shouldContain "spring.flyway.user"
            }
        }
        violations(runtimeLogin("x".repeat(63))).shouldBeEmpty()
        violations(runtimeLogin("_Ok9")).shouldBeEmpty()
    }

    @Test
    fun `a placeholder override that names another login refuses startup, however the name is spelled`() {
        listOf("runtimeRole", "runtimerole", "RUNTIMEROLE").forEach { name ->
            withClue(name) {
                violations { copy(flywayPlaceholders = mapOf("runtimeRole" to "dp_runtime", name to "someone_else")) }
                    .also { it shouldHaveSize 1 }
                    .single() shouldContain "spring.flyway.placeholders.runtimeRole"
            }
        }
    }

    @Test
    fun `a malformed host alias refuses startup naming the key`() {
        violations { copy(metadataHostAliases = "db-2.internal,db-3.internal:5432") }.also { it shouldHaveSize 1 }.single() shouldContain
            "datapipelines.datasources.metadata-host-aliases"
    }

    @Test
    fun `no violation and no printed snapshot repeats a password or a refused login`() {
        val secret = "hunter2 in the wrong key"
        val snapshot =
            ConfigSnapshots.valid().copy(
                datasourceUsername = secret,
                datasourcePassword = "runtime-pw",
                flywayUser = secret,
                flywayPassword = "migration-pw",
                metadataHostAliases = secret,
            )

        val said = ConfigValidator.validate(snapshot).violations.joinToString()
        listOf(secret, "runtime-pw", "migration-pw").forEach { said shouldNotContain it }
        listOf("runtime-pw", "migration-pw").forEach { snapshot.toString() shouldNotContain it }
    }
}
