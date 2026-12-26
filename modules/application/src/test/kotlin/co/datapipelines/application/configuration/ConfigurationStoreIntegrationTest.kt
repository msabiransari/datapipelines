package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import co.datapipelines.application.configurationstore.metadataConfigurationTime
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import co.datapipelines.application.configuration.ConfigurationRefusalCode as Code

class ConfigurationStoreIntegrationTest {
    @BeforeEach
    fun reset() {
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE public.system_config_state, public.system_config_revisions, public.system_config_settings CASCADE",
        )
        SharedPostgres.ownerJdbc.execute("INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE)")
    }

    @Test
    fun `round trips every shipped release`() {
        roundTrip(SettingsCatalogLoader(CatalogFixture.packagedAdapters).loadPackaged(), CatalogFixture.packagedAdapters, 323)
    }

    @Test
    fun `round trips the complete catalog type and default matrix`() {
        roundTrip(CatalogFixture.load(), CatalogFixture.adapters, 10)
    }

    @Test
    fun `round trips the engine catalog including its typed seeds`() {
        val fixture = EngineFixture()
        val origins = roundTrip(fixture.catalog, fixture.registry, 8).origins
        (origins.values.count { it.initialAbsent } > 0) shouldBe true
        (origins.values.count { !it.initialAbsent } > 0) shouldBe true
        val stored = mapper.readTree(owner.queryForObject("SELECT origins_json FROM public.system_config_revisions", String::class.java))
        stored.properties().map { it.key }.toSet() shouldBe origins.keys
        stored.forEach { origin ->
            origin.properties().map { it.key }.toSet() shouldBe setOf("value", "input_kind", "alias", "initial_absent")
            origin["initial_absent"].isBoolean shouldBe true
            origin["initial_absent"].booleanValue() shouldBe origin["value"].isNull
        }
    }

    @Test
    fun `refuses an origin without its recorded absence`() {
        val fixture = importEngineCatalog()
        owner.update("UPDATE public.system_config_revisions SET origins_json = origins_json #- ARRAY[?, 'initial_absent']", WINDOW) shouldBe
            1
        val before = facts()
        val provider = ConfigurationSnapshotProvider()
        engine(fixture.catalog, fixture.registry, provider).initialize().reason() shouldBe ConfigurationReason.INVALID_STATE
        provider.capture() shouldBe null
        facts() shouldBe before
    }

    @Test
    fun `a baseline recorded absent beside a value is refused`() {
        val stored = refuseChangedAbsence(WINDOW, recorded = true)
        stored["value"].intValue() shouldBe 14
        stored["input_kind"].textValue() shouldBe "packaged_default"
    }

    @Test
    fun `a null baseline that was not recorded absent is refused`() {
        val stored = refuseChangedAbsence(SUSPENDED, recorded = false)
        stored["value"].isNull shouldBe true
        stored["input_kind"].textValue() shouldBe "packaged_default"
    }

    @Test
    fun `an installed history with a missing step is a version gap`() {
        val fixture = importEngineCatalog()
        owner.update("DELETE FROM public.system_config_settings WHERE key = ?", WINDOW) shouldBe 1
        val before = facts()
        engine(fixture.catalog, fixture.registry, ConfigurationSnapshotProvider()).initialize() shouldBe
            ConfigurationOutcome.Refused(ConfigurationReason.VERSION_GAP, WINDOW)
        facts() shouldBe before
    }

    @Test
    fun `retains scientific notation scale on an installed constraint`() {
        val key = "datapipelines.fixture.share"
        val modified = CatalogFixture.edit(key, "max: 0.99", "max: 1.0e+2")
        val catalog = CatalogFixture.load(modified)
        val bound =
            requireNotNull(
                catalog
                    .find(key)
                    ?.definition
                    ?.shape
                    ?.constraints
                    ?.max,
            )
        bound.scale() shouldBe -1
        roundTrip(catalog, CatalogFixture.adapters, 10)
    }

    @Test
    fun `restores nested decimal targets and origins after JSONB normalization`() {
        val fixture = EngineFixture(engineCatalogText.replace("small: 2, large: 8", "'small~/': 2.0e+2, large: 8"))
        val definition = requireNotNull(fixture.catalog.find("datapipelines.fixture.limits.<name>")).definition
        val default = definition.shape.default as SettingDefault.Literal
        default.value.path("small~/").isBigDecimal shouldBe true
        roundTrip(fixture.catalog, fixture.registry, 8)
    }

    @Test
    fun `every command returns and stores its documented example`() {
        val tables = CommandTables()
        val fixture = CommandFixture(tables)
        val proposal = CommandDocuments.JSON.writeValueAsBytes(golden("proposal"))
        val request = fixture.request()

        fun at(minute: Int) {
            fixture.now = fixture.now.plusSeconds(60L * minute - fixture.now.epochSecond % 3600)
        }

        val first = fixture.build().start()
        first.preview(fixture.head(), proposal).payload() shouldBe golden("preview")
        first
            .preview(fixture.head(), edit(0))
            .refusal()
            .details()
            .wire() shouldBe golden("validation-error")

        at(minute = 1)
        val operation = id("0b1")
        val base = fixture.head()
        first.save(base, proposal, operation).payload() shouldBe golden("receipt")
        first.save(base, proposal, operation).payload() shouldBe golden("receipt").replayed()
        CommandDocuments.JSON.readTree(tables.command()) shouldBe golden("stored-command")

        at(minute = 2)
        val third = fixture.build(CommandFixture.releases(3)).start()
        third.server.historyDetail(request, 3).payload() shouldBe golden("history-detail")

        at(minute = 3)
        third.repair(fixture.head(), reset(DAYS), id("0b2")).payload()["changed_keys"].map { it.textValue() } shouldBe listOf(DAYS)
        third.server.catalog(request).payload() shouldBe golden("catalog")
        third.server.values(request).payload() shouldBe golden("values")
        third.host.export(fixture.request(OPERATOR)).payload() shouldBe golden("values")
        third.server.history(request).payload() shouldBe golden("history")

        at(minute = 4)
        fixture.generation = SECOND
        val old = fixture.head()
        third.rotate(old, id("0b3")).payload() shouldBe golden("rotation-receipt")
        third.rotate(old, id("0b3")).refusal().reason shouldBe ConfigurationReason.GENERATION_CHANGED
        val next = fixture.build(CommandFixture.releases(3))
        next.rotate(old, id("0b3")).payload() shouldBe golden("rotation-receipt").replayed()
    }

    @Test
    fun `a retry keeps the number kind of the accepted value`() {
        val tables = CommandTables()
        val fixture = CommandFixture(tables)
        val build = fixture.build(numberedNote).start()
        val base = fixture.head()
        val first = id("0b1")
        val proposal = numberToken("1e1", NOTE)
        build.save(base, proposal).shouldRefuse(Code.READ_ONLY, ConfigurationReason.READ_ONLY, NOTE)
        val receipt = build.repair(base, proposal, first).payload()
        // JSONB respells the accepted token, so the stored request alone cannot tell 1e1 from 10.
        val stored =
            checkNotNull(
                owner.queryForObject(
                    "SELECT command_json FROM public.system_config_commands WHERE operation_id = ?",
                    String::class.java,
                    first,
                ),
            )
        mapper.readTree(stored)["changes"].single()["value"].isIntegralNumber shouldBe true
        build.repair(fixture.head(), edit(11, key = NOTE), id("0b2")).payload()
        val current = fixture.head()
        fixture.unchanged {
            build.repair(base, proposal, first).payload() shouldBe receipt.replayed()
            build.repair(base, edit(10, key = NOTE), first).shouldRefuse(Code.COMMAND_CONFLICT, ConfigurationReason.COMMAND_CONFLICT)
        }
        fixture.counts() shouldBe listOf(3, 2, 3)
        fixture.failures() shouldBe
            listOf(
                listOf("save", ADMIN.actor, "invalid", "1", "[]", CORRELATION.toString()),
                listOf("repair", OPERATOR.actor, "conflict", "${current.revision}", "[]", CORRELATION.toString()),
            )
    }

    @Test
    fun `a failure row needs a first import that has committed`() {
        val tables = CommandTables()
        val store = tables.commandStore()
        val failure = CommandFailure(OPERATOR.actor, CommandKind.REPAIR, target = null, reason = "unavailable", correlationId = CORRELATION)
        // A migrated database on which nothing has started stays empty.
        store.recordFailure(failure)
        tables.failures().shouldBeEmpty()

        val owner = TransactionTemplate(DataSourceTransactionManager(checkNotNull(SharedPostgres.ownerJdbc.dataSource)))
        owner.executeWithoutResult {
            // A first import in flight: its revision is written on the owner's connection and committed to nobody else yet.
            SharedPostgres.ownerJdbc.update(
                "INSERT INTO public.system_config_revisions (generation, revision, versions_json, minimum_reader_version, values_json, " +
                    "origins_json, actor, action) VALUES (?, 1, '{}', 1, '{}', '{}', 'system:import', 'import')",
                UUID.randomUUID(),
            )
            store.recordFailure(failure)
            tables.failures().shouldBeEmpty()
        }
        // Committed, the same history says the first import is behind it, and the refusal is recorded without a target.
        store.recordFailure(failure)
        tables.failures() shouldBe listOf(listOf("repair", OPERATOR.actor, "unavailable", null, "[]", CORRELATION.toString()))
    }

    /** The first catalog with the note as a reference-only number, which only a host repair may set. */
    private val numberedNote =
        CommandFixture
            .releases(1)
            .replace("example: hello\n", "example: 10\n")
            .replace(
                "type: string\n    constraints: {min_length: 0, max_length: 100}\n",
                "type: number\n    constraints: {min: 0, max: 100}\n",
            )

    @Test
    fun `a lost audit row takes the whole command with it`() {
        val tables = CommandTables()
        val fixture = CommandFixture(tables)
        val build = fixture.build().start()
        fixture.unchanged {
            tables.failingAudit("success") {
                build.save(fixture.head(), edit(7)).shouldRefuse(Code.UNAVAILABLE, ConfigurationReason.AUDIT_FAILED)
            }
        }
        fixture.failures().single() shouldBe listOf("save", ADMIN.actor, "audit_failed", "1", "[]", CORRELATION.toString())
        build.storageFailures.size shouldBe 1

        tables
            .failingAudit("failure") { build.save(fixture.head(), edit(CANARY)) }
            .shouldRefuse(Code.INVALID, ConfigurationReason.INVALID_VALUE, DAYS)
        fixture.failures().size shouldBe 1
        build.storageFailures.size shouldBe 2
        build.signals.shouldBeEmpty()
    }

    @Test
    fun `a refused commit is recorded once it is known to have failed`() {
        val tables = CommandTables()
        val fixture = CommandFixture(tables)
        val build = fixture.build().start()
        fixture.unchanged {
            tables.failingAudit("success", deferred = true) {
                build.save(fixture.head(), edit(7)).shouldRefuse(Code.UNAVAILABLE, ConfigurationReason.COMMIT_FAILED)
            }
        }
        fixture.failures().map { it[2] } shouldContainExactly listOf("unavailable")
    }

    @Test
    fun `a commit whose answer was lost stands, and a retry finds it`() {
        val tables = CommandTables()
        val fixture = CommandFixture(tables)
        fixture.build().start()
        val lost = fixture.build(store = tables.commandStore { LostAnswer(it, commits = true) })
        val base = fixture.head()
        lost.save(base, edit(7), id("0b1")).shouldRefuse(Code.UNAVAILABLE, ConfigurationReason.COMMIT_FAILED)
        fixture.head().revision shouldBe 2
        fixture.failures().shouldBeEmpty()
        lost.save(base, edit(7), id("0b1")).payload()["replayed"].booleanValue() shouldBe true
    }

    @Test
    fun `a commit still in doubt records no failure`() {
        val tables = CommandTables()
        val fixture = CommandFixture(tables)
        fixture.build().start()
        lateinit var manager: LostAnswer
        val hanging = fixture.build(store = tables.commandStore { LostAnswer(it, commits = false).also { made -> manager = made } })
        val base = fixture.head()
        try {
            hanging.save(base, edit(7), id("0b1")).shouldRefuse(Code.UNAVAILABLE, ConfigurationReason.COMMIT_FAILED)
        } finally {
            manager.release()
        }
        fixture.failures().shouldBeEmpty()
        hanging.storageFailures.size shouldBe 2
        fixture.head() shouldBe base
        hanging.save(base, edit(7), id("0b1")).payload()["replayed"].booleanValue() shouldBe false
    }

    @Test
    fun `a damaged history answers with a closed reason`() {
        val tables = CommandTables()
        val fixture = CommandFixture(tables)
        val build = fixture.build(CommandFixture.releases(3)).start()
        tables.loseRelease(DAYS, version = 2)
        build.server.values(fixture.request()).shouldRefuse(Code.UNAVAILABLE, ConfigurationReason.VERSION_GAP, DAYS)
        build.repair(fixture.head(), reset(DAYS)).shouldRefuse(Code.UNAVAILABLE, ConfigurationReason.VERSION_GAP, DAYS)
    }

    private fun JsonNode.replayed(): JsonNode = deepCopy<ObjectNode>().put("replayed", true)

    /** Loses the answer of the first commit, whether the database got it or not. */
    private class LostAnswer(
        private val delegate: PlatformTransactionManager,
        private val commits: Boolean,
    ) : PlatformTransactionManager by delegate {
        private var held: TransactionStatus? = null
        private var lost = false

        override fun commit(status: TransactionStatus) {
            if (lost) return delegate.commit(status)
            lost = true
            if (commits) delegate.commit(status) else held = status
            throw TransactionSystemException(CANARY)
        }

        fun release() = delegate.rollback(checkNotNull(held))
    }

    private fun roundTrip(
        catalog: SettingsCatalog,
        registry: SettingsAdapterRegistry,
        expectedSteps: Int,
    ): ConfigurationRevision {
        val dataSource = SharedPostgres.dataSource()
        val store = MetadataConfigurationStore(dataSource, DataSourceTransactionManager(dataSource))
        val result = engine(catalog, registry, ConfigurationSnapshotProvider()).initialize()
        check(result is ConfigurationOutcome.Applied && result.imported) { "first import outcome: $result" }
        val written = result.snapshot.target
        val read =
            store.withLockedState { transaction ->
                val state = requireNotNull(transaction.readState())
                state.firstRun shouldBe false
                state.initializedAt shouldBe written.savedAt
                state.head?.id shouldBe written.id
                requireNotNull(transaction.readRevision(written.id))
            }
        read.minimumReaderVersion shouldBe written.minimumReaderVersion
        read.savedAt shouldBe written.savedAt
        read.values shouldBe written.values
        read.origins.keys shouldBe written.origins.keys
        for ((key, baseline) in written.origins) {
            val returned = read.origins.getValue(key)
            returned.value shouldBe baseline.value
            returned.inputKind shouldBe baseline.inputKind
            returned.alias shouldBe baseline.alias
            returned.initialAbsent shouldBe baseline.initialAbsent
        }
        val original = written.catalog.releases.associateBy { it.key to it.version }
        val restored = read.catalog.releases.associateBy { it.key to it.version }
        original.size shouldBe expectedSteps
        restored.keys shouldBe original.keys
        original.forEach { (identity, release) ->
            withClue(identity) {
                restored.getValue(identity) shouldBe release
                canonicalReleaseEntry(restored.getValue(identity).authored) shouldBe canonicalReleaseEntry(release.authored)
            }
        }
        println("Compared ${original.size} stored release steps")
        return read
    }

    private fun importEngineCatalog(): EngineFixture =
        EngineFixture().also { fixture ->
            val outcome = engine(fixture.catalog, fixture.registry, ConfigurationSnapshotProvider()).initialize()
            check(outcome is ConfigurationOutcome.Applied && outcome.imported) { "first import outcome: $outcome" }
        }

    /** Changes only the recorded absence of [key] on a fresh import. The engine must see what the row says, not what its value implies. */
    private fun refuseChangedAbsence(
        key: String,
        recorded: Boolean,
    ): JsonNode {
        val fixture = importEngineCatalog()
        val control = ConfigurationSnapshotProvider()
        val loaded = engine(fixture.catalog, fixture.registry, control).initialize() as ConfigurationOutcome.Applied
        control.capture() shouldBe loaded.snapshot
        owner.update(
            "UPDATE public.system_config_revisions SET origins_json = jsonb_set(origins_json, ARRAY[?, 'initial_absent'], to_jsonb(?))",
            key,
            recorded,
        ) shouldBe 1
        val origins = owner.queryForObject("SELECT origins_json FROM public.system_config_revisions", String::class.java)
        val stored = mapper.readTree(origins)[key]
        stored.properties().map { it.key }.toSet() shouldBe setOf("value", "input_kind", "alias", "initial_absent")
        stored["alias"].isNull shouldBe true
        stored["initial_absent"].booleanValue() shouldBe recorded
        val before = facts()
        val provider = ConfigurationSnapshotProvider()
        engine(fixture.catalog, fixture.registry, provider).initialize() shouldBe
            ConfigurationOutcome.Refused(ConfigurationReason.MISSING_MANAGED_VALUE, key)
        provider.capture() shouldBe null
        facts() shouldBe before
        return stored
    }

    private fun engine(
        catalog: SettingsCatalog,
        registry: SettingsAdapterRegistry,
        provider: ConfigurationSnapshotProvider,
    ): ConfigurationEngine {
        val dataSource = SharedPostgres.dataSource()
        return ConfigurationEngine(
            catalog,
            registry,
            MetadataConfigurationStore(dataSource, DataSourceTransactionManager(dataSource)),
            provider,
            { FirstRunInputs() },
            UUID::randomUUID,
            { metadataConfigurationTime(dataSource) },
            ConfigurationChangeNotifier.NONE,
        )
    }

    private fun facts(): Map<String, Any?> =
        owner.queryForMap(
            """
            SELECT (SELECT count(*) FROM public.system_config_revisions) AS revisions,
                (SELECT count(*) FROM public.system_config_audit) AS audits,
                (SELECT count(*) FROM public.system_config_settings) AS entries,
                generation, head_revision, first_run, initialized_at
            FROM public.system_config_state
            """.trimIndent(),
        )

    private val owner get() = SharedPostgres.ownerJdbc
    private val mapper = ObjectMapper()
}
