package co.datapipelines.config

import co.datapipelines.web.config.MetadataHostAliasSetting
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.Environment

/**
 * §2 / §7 (#1236) — the two logins the metadata database is used through, judged as TEXT before any SQL runs: the
 * runtime login the application pool signs in as, and the migration login Flyway alone signs in as.
 *
 * What the database says about those logins (does the role exist, does it own anything) is [MetadataLoginGuard]'s
 * half, asked as the migration owner just before the first migration. This half is first because a runtime login that
 * is not a plain identifier must never reach a migration's SQL: `${runtimeRole}` is interpolated into it.
 */
internal object MetadataDatabaseRules {
    /** The migrations' placeholder for the runtime login; Flyway matches placeholder names ignoring case. */
    private const val RUNTIME_ROLE_PLACEHOLDER = "runtimeRole"

    private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]{0,62}")

    /** Every rule of this file. */
    fun judge(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        checkMigrationLogin(snapshot, violations)
        checkRuntimeLogin(snapshot, violations)
        checkMetadataHostAliases(snapshot, violations)
    }

    /** §2 — the migration login is present, usable and not the runtime one. */
    fun checkMigrationLogin(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        if (snapshot.flywayUser.isNullOrBlank()) {
            violations += "spring.flyway.user is missing (set SPRING_FLYWAY_USER) — required by configuration.md §2."
        } else {
            requireIdentifier(snapshot.flywayUser, "spring.flyway.user", violations)
            if (snapshot.flywayUser == snapshot.datasourceUsername) {
                violations +=
                    "spring.flyway.user is the same login as spring.datasource.username; §2 requires the login that owns the " +
                    "schema and the login the application runs as to be two different ones."
            }
        }
        if (snapshot.flywayPassword.isNullOrBlank()) {
            violations += "spring.flyway.password is missing (set SPRING_FLYWAY_PASSWORD) — required by configuration.md §2."
        }
        if (!snapshot.flywayUrl.isNullOrBlank() && snapshot.flywayUrl != snapshot.datasourceUrl) {
            violations +=
                "spring.flyway.url is set and is not spring.datasource.url; " +
                "§2 requires the migrations and the application to use one database."
        }
    }

    /** §7 — the runtime login is what the migrations will name, and a plain identifier wherever they name it. */
    fun checkRuntimeLogin(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        val login = snapshot.datasourceUsername
        // A missing one is §2's to report, once.
        if (login.isNullOrBlank()) return
        requireIdentifier(login, "spring.datasource.username", violations)
        val disagreeing =
            snapshot.flywayPlaceholders
                .filterKeys { it.equals(RUNTIME_ROLE_PLACEHOLDER, ignoreCase = true) }
                .values
                .any { it != login }
        if (disagreeing) {
            violations +=
                "spring.flyway.placeholders.$RUNTIME_ROLE_PLACEHOLDER is not spring.datasource.username; §7 requires the " +
                "migrations to grant to the login the application runs as. Remove the override."
        }
    }

    /** §3.26 — every metadata-host alias is a DNS name or an IP literal. */
    fun checkMetadataHostAliases(
        snapshot: ConfigSnapshot,
        violations: MutableList<String>,
    ) {
        MetadataHostAliasSetting.violationOf(snapshot.metadataHostAliases)?.let { violations += "$it (§3.26)." }
    }

    /** The value itself is not echoed: a login is not a secret, but a mistyped one may be a password in the wrong key. */
    private fun requireIdentifier(
        login: String,
        key: String,
        violations: MutableList<String>,
    ) {
        if (!IDENTIFIER.matches(login)) {
            violations += "$key is not a plain PostgreSQL identifier; " +
                "§7 requires a letter or underscore, then letters, digits or underscores, 63 at most."
        }
    }
}

/** This snapshot with the settings [MetadataDatabaseRules] judges, read from [environment]. */
internal fun ConfigSnapshot.withMetadataDatabase(environment: Environment): ConfigSnapshot =
    copy(
        flywayUser = environment.getProperty("spring.flyway.user"),
        flywayPassword = environment.getProperty("spring.flyway.password"),
        flywayUrl = environment.getProperty("spring.flyway.url"),
        flywayPlaceholders =
            Binder
                .get(environment)
                .bind("spring.flyway.placeholders", Bindable.mapOf(String::class.java, String::class.java))
                .orElseGet { emptyMap() },
        metadataHostAliases = environment.getProperty("datapipelines.datasources.metadata-host-aliases"),
    )
