package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.BIND_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.COMMIT_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.READER_FLOOR_INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ConfigurationEngineBoundaryTest {
    @Test
    fun failedImportCanRetryWithoutCompletingFirstRunEarly() {
        val fixture = EngineFixture()
        fixture.window.failBind = true
        assertImportRefused(fixture, BIND_FAILED)
        fixture.window.failBind = false
        fixture.store.failCommit = true
        assertImportRefused(fixture, COMMIT_FAILED)
        fixture.store.failCommit = false
        fixture.boot().id.revision shouldBe 1
        fixture.supplierCalls shouldBe 3
        fixture.store.writes.size shouldBe 1
    }

    @Test
    fun refusesContradictoryAndUnavailableBootStateBeforeImport() {
        val fixture = EngineFixture()
        fixture.store.state = ConfigurationState(firstRun = true, hasHistory = true)
        fixture.engine.initialize().reason() shouldBe INVALID_STATE
        fixture.store.state = ConfigurationState(firstRun = true, initializedAt = NOW)
        fixture.engine.initialize().reason() shouldBe INVALID_STATE
        fixture.store.failRead = true
        fixture.engine.initialize().reason() shouldBe STORE_UNAVAILABLE
        fixture.supplierCalls shouldBe 0
        fixture.store.writes.size shouldBe 0
        fixture.provider.capture() shouldBe null
    }

    @Test
    fun readerFloorAndInstalledVersionsAreIndependentlyEnforced() {
        val fixture = EngineFixture()
        val first = fixture.boot()
        val newerVersion =
            fixture.load(
                engineCatalogText +
                    """
                |
                |  - key: $WINDOW
                |    version: 2
                |    policy: VALUE_ONLY
                |    minimum_reader_version: 1
                |    value: 7
                |
                    """.trimMargin(),
            )
        val newer = first.revise(id = first.id.copy(revision = 2), catalog = newerVersion)
        fixture.store.install(newer)
        (fixture.engine.initialize() as ConfigurationOutcome.Applied).snapshot.target.id shouldBe newer.id
        fixture.engine.preview(newer.id, listOf(ConfigurationEdit.Set(WINDOW, num(8)))).reason() shouldBe INCOMPATIBLE
        fixture.set(newer.id, 8).reason() shouldBe INCOMPATIBLE
        fixture.store.writes.size shouldBe 1

        val incompatible = EngineFixture(engineCatalogText.replace("minimum_reader_version: 1", "minimum_reader_version: 2"))
        assertImportRefused(incompatible, READER_FLOOR_INCOMPATIBLE)
        incompatible.supplierCalls shouldBe 0
    }

    @Test
    fun capturesDetachedJsonAndRebindsWhenBindingLimitsChange() {
        val fixture = EngineFixture()
        val first = fixture.boot()
        val old = requireNotNull(fixture.provider.capture())
        val mapKey = "datapipelines.fixture.limits.<name>"
        val raw = first.values.getValue(mapKey) as ObjectNode
        raw.put("small", 99)
        (first.origins.getValue(mapKey).value as ObjectNode).put("small", 88)
        (
            first.catalog
                .find(mapKey)
                ?.definition
                ?.shape
                ?.default as SettingDefault.Literal
        ).value.let {
            (it as ObjectNode).put("small", 77)
        }
        old.target.values
            .getValue(mapKey)
            ?.get("small") shouldBe num(2)
        old.target.origins
            .getValue(mapKey)
            .value
            ?.get("small") shouldBe num(2)
        (
            old.target.catalog
                .find(mapKey)
                ?.definition
                ?.shape
                ?.default as SettingDefault.Literal
        ).value.get("small") shouldBe num(2)

        val published =
            engineCatalogText
                .substringAfter("  - key: $WINDOW\n")
                .substringBefore("\n\n")
                .replace("version: 1\n    policy: BOTH\n    value: 6\n", "version: 2\n    policy: DEFINITION_ONLY\n")
                .replace("max: 36500", "max: 36000")
        val changed = fixture.load("$engineCatalogText\n  - key: $WINDOW\n$published\n")
        val head = first.revise(id = first.id.copy(revision = 2), catalog = changed)
        fixture.store.install(head)
        val next = (fixture.engine.initialize() as ConfigurationOutcome.Applied).snapshot
        (next.bound(WINDOW) === old.bound(WINDOW)) shouldBe false
        (next.bound(LIMIT) === old.bound(LIMIT)) shouldBe true
        old.target.id.revision shouldBe 1
    }

    @Test
    fun restartPreservesAbsenceResolvedFromAProfile() {
        val source =
            engineCatalogText.replace(
                "default: {kind: absent}",
                "default: {kind: profile, profiles: {default: {kind: literal, value: 14}, local: {kind: absent}}}",
            )
        val fixture = EngineFixture(source)
        fixture.inputs = FirstRunInputs(activeProfiles = listOf("local"))
        val first = fixture.boot()
        (SUSPENDED in first.values) shouldBe true
        first.values[SUSPENDED] shouldBe null
        first.origins.getValue(SUSPENDED).inputKind shouldBe ConfigurationInputKind.PROFILE
        fixture.failSupplier = true
        fixture.engine.initialize() shouldBe ConfigurationOutcome.Unchanged
        fixture.supplierCalls shouldBe 1
    }

    @Test
    fun sharedCatalogLoadsThroughTheSameEngine() {
        val adapters = CatalogFixture.adapters
        val catalog = CatalogFixture.load(adapters = adapters)
        val provider = ConfigurationSnapshotProvider()
        val store = RecordingStore(provider, mutableListOf())
        val engine =
            ConfigurationEngine(
                catalog,
                adapters,
                store,
                provider,
                { FirstRunInputs() },
                { GEN },
                { NOW },
                ConfigurationChangeNotifier.NONE,
            )
        val target = (engine.initialize() as ConfigurationOutcome.Applied).snapshot.target
        target.values shouldBe mapOf(WINDOW to num(14), CatalogFixture.SECRET to null)
        target.origins.keys shouldBe target.values.keys
        provider.capture()?.bound(WINDOW) shouldBe 14
    }

    @Test
    fun offlineValidatorAndRestartCheckKnownSuspendedValues() {
        val fixture = EngineFixture()
        val first = fixture.boot()
        val malformed = first.values + (SUSPENDED to json.textNode(CANARY))
        val validator = ConfigurationValidator(fixture.registry)
        validator.validate(fixture.catalog, first.values) shouldBe null
        validator.validate(fixture.catalog, malformed)?.reason shouldBe INVALID_VALUE
        fixture.store.install(first.revise(id = first.id.copy(revision = 2), values = malformed))
        fixture.engine.initialize().reason() shouldBe INVALID_VALUE
        fixture.provider.capture()?.target shouldBe first
        fixture.supplierCalls shouldBe 1
    }
}
