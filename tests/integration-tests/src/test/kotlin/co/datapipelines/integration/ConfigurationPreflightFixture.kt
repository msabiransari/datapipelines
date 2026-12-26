package co.datapipelines.integration

import co.datapipelines.integration.ShippedSettings.Companion.definitionOnly
import co.datapipelines.integration.ShippedSettings.Companion.history
import co.datapipelines.integration.ShippedSettings.Companion.narrowed
import co.datapipelines.integration.ShippedSettings.Companion.note
import co.datapipelines.integration.ShippedSettings.Companion.seededNote
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.MapPropertySource
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.util.UUID

/** Managed input that is no integer. */
internal const val MANAGED_CANARY = "canary-managed-input"

/** Text inside a stored document that the store cannot decode. */
internal const val STORED_CANARY = "canary-stored-kind"
private const val SECRET_CANARY = "canary-unrelated-secret"
private const val OUT_OF_RANGE = "987654321"

/** The message of an adapter that fails to bind a value it accepted. */
internal const val BIND_CANARY = "canary-bind-failure"
internal val PREFLIGHT_CANARIES = listOf(MANAGED_CANARY, STORED_CANARY, SECRET_CANARY, OUT_OF_RANGE, BIND_CANARY)

/** One state, build and input, the report they give and what starting that build on a copy then does. */
internal class PreflightCase(
    val name: String,
    golden: String,
    val shipped: ShippedSettings,
    val prepare: () -> UpgradeInstallation,
    val input: () -> ConfigurationBootInputs = { preflightInput(null) },
    /** How often one run reads the deployment input of [UPGRADE_TEST_KEY]. */
    val reads: Int = 0,
    /** The baseline the start leaves, unless it is refused. */
    val baseline: List<Any?> = listOf(14, "packaged_default", null, false),
    /** Why the start is refused. The report has the same exit unless the installation is merely newer than the build. */
    val refusal: String? = null,
    val exit: Int = if (refusal == null) 0 else 1,
) {
    val expected: String =
        requireNotNull(PreflightCase::class.java.getResourceAsStream("/preflight/$golden.json")) { "No golden report $golden" }
            .use { it.readBytes().decodeToString() }
            .removeSuffix("\n")

    companion object {
        val all: List<PreflightCase> = imports() + upgrades()

        private fun preModule(name: String): () -> UpgradeInstallation = { UpgradeInstallation.preModule("report_$name") }

        private fun imports(): List<PreflightCase> =
            listOf(
                PreflightCase(
                    "supplied 21",
                    "import-input",
                    history(1),
                    preModule("input"),
                    { preflightInput("21") },
                    reads = 1,
                    baseline = listOf(21, "unknown", null, false),
                ),
                PreflightCase("nothing supplied", "import-default", history(1), preModule("default"), reads = 1),
                PreflightCase(
                    "nothing supplied on the first-run seed",
                    "import-default",
                    history(1),
                    { UpgradeInstallation.create("report_seed") },
                    reads = 1,
                ),
                PreflightCase("absent default", "import-absent-default", history(1).plus(note()), preModule("absent"), reads = 1),
                PreflightCase(
                    "text that is no integer",
                    "import-invalid-text",
                    history(1),
                    preModule("text"),
                    { preflightInput(MANAGED_CANARY) },
                    reads = 1,
                    refusal = "input_unavailable",
                ),
                PreflightCase(
                    "out of range",
                    "import-out-of-range",
                    history(1),
                    preModule("range"),
                    { preflightInput(OUT_OF_RANGE) },
                    reads = 1,
                    refusal = "invalid_value",
                ),
                PreflightCase(
                    "an alias that nothing references",
                    "import-default",
                    history(1),
                    preModule("alias"),
                    { preflightInput(null, mapOf("DP_UPGRADE_WINDOW" to "21")) },
                    reads = 1,
                ),
                PreflightCase(
                    "an alias that spells the key",
                    "import-input",
                    history(1),
                    preModule("spelling"),
                    { preflightInput(null, mapOf("TEST_WINDOW_DAYS" to "21")) },
                    reads = 1,
                    baseline = listOf(21, "environment", "TEST_WINDOW_DAYS", false),
                ),
            ) + bindFailure()

        /** A valid input whose binding fails: the report keeps the input and refuses the target. */
        private fun bindFailure(): PreflightCase =
            PreflightCase(
                "valid input that does not bind",
                "import-bind-failed",
                history(1).failingBind(),
                preModule("bind"),
                { preflightInput("21") },
                reads = 1,
                refusal = "bind_failed",
            )

        private fun upgrades(): List<PreflightCase> =
            listOf(
                PreflightCase("saved 7", "upgrade-saved", ShippedSettings.window, { installed("saved", history(1), saved = 7) }),
                promotion("promoted", "upgrade-promoted", "21"),
                promotion("promoted_invalid", "upgrade-promoted-invalid-input", MANAGED_CANARY),
                PreflightCase("matching", "upgrade-matching", history(1), { installed("matching", history(1)) }),
                PreflightCase(
                    "altered entry",
                    "upgrade-altered-entry",
                    history(1).edit(0, "edted", "edited"),
                    { installed("altered", history(1)) },
                    refusal = "altered_entry",
                ),
                PreflightCase(
                    "newer installed",
                    "upgrade-newer-installed",
                    history(1),
                    { installed("newer", history(1).plus(definitionOnly(2))) },
                    exit = 1,
                ),
                PreflightCase(
                    "retained value refused",
                    "upgrade-retained-refused",
                    history(1).plus(narrowed(2)),
                    { installed("retained", history(1), saved = 7) },
                    refusal = "invalid_value",
                ),
                PreflightCase(
                    "invalid saved value",
                    "upgrade-invalid-saved-value",
                    replacedAndSeeded,
                    {
                        installed("invalid_saved", ShippedSettings.valueFirst.first(1), saved = 7)
                            .also { it.reviseHeadValue(UPGRADE_TEST_KEY, OUT_OF_RANGE.toInt()) }
                    },
                    refusal = "invalid_value",
                ),
                PreflightCase(
                    "replaced and seeded",
                    "upgrade-replaced-and-seeded",
                    replacedAndSeeded,
                    { installed("replaced_seeded", ShippedSettings.valueFirst.first(1), saved = 7) },
                ),
            )

        /** The review's build: the replacement of [UPGRADE_TEST_KEY] at version 2 and the seeded [UPGRADE_NOTE_KEY]. */
        private val replacedAndSeeded: ShippedSettings get() = ShippedSettings.valueFirst.first(2).plus(seededNote())

        private fun promotion(
            name: String,
            golden: String,
            input: String,
        ) = PreflightCase(
            name,
            golden,
            ShippedSettings.promoted,
            { installed(name, ShippedSettings.promoted.first(1).external()) },
            { preflightInput(input) },
            reads = 1,
            baseline = listOf(14, "release_seed", null, false),
        )

        private fun installed(
            name: String,
            shipped: ShippedSettings,
            saved: Int? = null,
        ): UpgradeInstallation =
            UpgradeInstallation.create("report_$name").also { installation ->
                installation.start(shipped) {}
                saved?.let { installation.database.saveWindow(it, UPGRADE_TEST_KEY) }
            }
    }
}

/** Deployment input for [UPGRADE_TEST_KEY] with a secret of no concern to it, counting the reads of the key. */
internal fun preflightInput(
    text: String?,
    variables: Map<String, String> = emptyMap(),
): ConfigurationBootInputs =
    ConfigurationBootInputs(
        variables + ("DP_FIXTURE_PASSWORD" to SECRET_CANARY),
        mapOf("datapipelines.fixture.password" to SECRET_CANARY) + text?.let { mapOf(UPGRADE_TEST_KEY to it) }.orEmpty(),
        countedKey = UPGRADE_TEST_KEY,
    )

/** `dp-admin config-preflight` of the build that ships [shipped], in process. */
internal fun preflight(
    database: SharedE2e.SharedPostgresRef,
    shipped: ShippedSettings,
    input: ConfigurationBootInputs,
    args: List<String> = emptyList(),
    out: PrintStream? = null,
): DpAdminCli.Result =
    DpAdminCli.run(
        arrayOf("config-preflight") + args,
        database,
        mapOf("spring.datasource.hikari.connection-timeout" to "2000"),
        out,
        extraInitializers =
            listOf(
                ApplicationContextInitializer<GenericApplicationContext> { context ->
                    val sources = context.environment.propertySources
                    sources.addFirst(MapPropertySource("upgrade-test-properties", input.properties))
                    input.install(sources)
                    shipped.register(context)
                },
            ),
    )

/** Runs the preview, compares its whole stdout and proves that it neither changed the database nor printed a canary. */
internal fun UpgradeInstallation.shouldPreflight(
    shipped: ShippedSettings,
    input: ConfigurationBootInputs = preflightInput(null),
    exit: Int,
    expected: String,
    args: List<String> = emptyList(),
): DpAdminCli.Result {
    val before = metadataFingerprint(database)
    val result = preflight(database.database, shipped, input, args)
    withClue("stderr: ${result.stderr}") {
        result.stdout.removeSuffix(System.lineSeparator()) shouldBe expected
        result.exitCode shouldBe exit
    }
    metadataFingerprint(database) shouldBe before
    for (canary in PREFLIGHT_CANARIES) {
        result.stdout shouldNotContain canary
        result.stderr shouldNotContain canary
    }
    return result
}

internal fun refusedReport(
    reason: String,
    key: String? = null,
): String = """{"mode":"upgrade","changes":[],"errors":[{"key":${key?.let { "\"$it\"" }},"reason":"$reason"}]}"""

/** The application log of every run, which must hold log lines at all for the absence of a canary to mean something. */
internal fun CapturedOutput.shouldHoldNoCanary() {
    all shouldContain "HikariPool"
    PREFLIGHT_CANARIES.forEach { all shouldNotContain it }
}

/** Every public table with its contents, and the columns, constraints, indexes, triggers and grants around them. */
internal fun metadataFingerprint(database: ConfigurationBootDatabase): Map<String, String?> {
    val observer = database.migrator
    val tables =
        observer
            .queryForList("SELECT tablename FROM pg_catalog.pg_tables WHERE schemaname = 'public' ORDER BY 1", String::class.java)
            .map { checkNotNull(it) }
    check(tables.size >= FINGERPRINT_FLOOR) { "The fingerprint saw only ${tables.size} tables" }
    val contents =
        tables.associateWith { table ->
            observer.queryForObject(
                """SELECT count(*) || ':' || md5(coalesce(string_agg(t::text, E'\n' ORDER BY t::text), '')) FROM public."$table" t""",
                String::class.java,
            )
        }
    return contents +
        SCHEMA_INVENTORY.mapValues { (_, query) ->
            observer.queryForObject("SELECT string_agg(item, E'\n' ORDER BY item) FROM ($query) inventory(item)", String::class.java)
        }
}

private const val FINGERPRINT_FLOOR = 40
private val SCHEMA_INVENTORY =
    mapOf(
        "schema:columns" to
            """
            SELECT concat_ws('|', table_name, ordinal_position, column_name, data_type, is_nullable, column_default)
            FROM information_schema.columns WHERE table_schema = 'public'
            """,
        "schema:constraints" to
            """
            SELECT concat_ws('|', conrelid::regclass, conname, pg_get_constraintdef(oid))
            FROM pg_catalog.pg_constraint WHERE connamespace = 'public'::regnamespace
            """,
        "schema:indexes" to "SELECT indexdef FROM pg_catalog.pg_indexes WHERE schemaname = 'public'",
        "schema:triggers" to "SELECT pg_get_triggerdef(oid) FROM pg_catalog.pg_trigger WHERE NOT tgisinternal",
        "schema:relations" to
            """
            SELECT concat_ws('|', relname, relkind, relowner::regrole, relacl::text)
            FROM pg_catalog.pg_class WHERE relnamespace = 'public'::regnamespace
            """,
    )

/** Both outcomes of an MFA bootstrap, neither of which may depend on the configuration tables. */
internal fun UpgradeInstallation.shouldStillBootstrapMfa() {
    val member = UUID.randomUUID()
    insertCliUser(member)
    database.migrator.queryForObject("SELECT count(*) FROM public.users WHERE id = ?", Int::class.java, member) shouldBe 1
    val key = mapOf("datapipelines.db.encryption-key" to E2eSession.newSecret())
    val issued = DpAdminCli.run(arrayOf("mfa-bootstrap", "--member", member.toString()), database.database, key)
    issued.exitCode shouldBe 0
    E2eMfa.assertRedactedMatches(issued.stdout, Regex("[^\\s]+\n"), "bootstrap stdout")
    val refused = DpAdminCli.run(arrayOf("mfa-bootstrap", "--member", UUID.randomUUID().toString()), database.database, key)
    refused.exitCode shouldBe 1
    E2eMfa.assertRedactedEmpty(refused.stdout, "refused bootstrap stdout")
}

/** The person as the schema requires them: with a login-directory row, or without on a database stopped before V78 made the table. */
private fun UpgradeInstallation.insertCliUser(member: UUID) {
    val email = "preflight@cli.test"
    if (database.migrator.queryForObject("SELECT to_regclass('public.auth_identities') IS NOT NULL", Boolean::class.java) == true) {
        SharedE2e.insertHumanUser(
            jdbc = database.migrator,
            id = member,
            email = email,
            displayName = "CLI User",
            provider = "local",
            providerSubject = email,
            isAdmin = true,
        )
    } else {
        database.migrator.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (?, ?, 'CLI User', 'local', ?, true, true, 'human')",
            member,
            email,
            email,
        )
    }
}

/** A stdout on a full disk. */
internal class FullOutput :
    PrintStream(
        object : OutputStream() {
            override fun write(byte: Int): Unit = throw IOException("no space left")
        },
    )
