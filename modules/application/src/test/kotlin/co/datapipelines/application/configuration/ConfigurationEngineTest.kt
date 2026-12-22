package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.ADAPTER_REJECTED
import co.datapipelines.application.configuration.ConfigurationReason.BIND_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.COMMIT_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.CROSS_FIELD
import co.datapipelines.application.configuration.ConfigurationReason.DUPLICATE_KEY
import co.datapipelines.application.configuration.ConfigurationReason.EMPTY_BATCH
import co.datapipelines.application.configuration.ConfigurationReason.INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.INPUT_UNAVAILABLE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_ALIAS
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.KEY_ABSENT_AT_REVISION
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_REQUIRED_INPUT
import co.datapipelines.application.configuration.ConfigurationReason.NO_CHANGE
import co.datapipelines.application.configuration.ConfigurationReason.READ_ONLY
import co.datapipelines.application.configuration.ConfigurationReason.REVISION_MISSING
import co.datapipelines.application.configuration.ConfigurationReason.STALE
import co.datapipelines.application.configuration.ConfigurationReason.UNKNOWN_KEY
import co.datapipelines.application.configuration.ConfigurationReason.UNRESOLVED_DERIVED_DEFAULT
import co.datapipelines.application.configuration.ConfigurationReason.UNRESOLVED_PROFILE_DEFAULT
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ConfigurationEngineTest {
    @Test
    fun firstRunImportsOnceAndResolvesDefaultTags() {
        val fixture = EngineFixture()
        val first = fixture.boot()
        first.id shouldBe ConfigurationHead(GEN, 1)
        first.minimumReaderVersion shouldBe 1
        first.values[WINDOW] shouldBe num(14)
        first.values[SUSPENDED] shouldBe null
        (SUSPENDED in first.values) shouldBe true
        first.origins.getValue(SUSPENDED).inputKind shouldBe ConfigurationInputKind.PACKAGED_DEFAULT
        first.origins.getValue(SUSPENDED).value shouldBe null
        first.values["datapipelines.fixture.switch"] shouldBe json.booleanNode(false)
        first.values["datapipelines.fixture.zero"] shouldBe num(0)
        first.values["datapipelines.fixture.empty"] shouldBe json.textNode("")
        first.values.forEach { (key, value) ->
            first.origins.getValue(key).value shouldBe value
            first.origins.getValue(key).alias shouldBe null
        }
        fixture.store.writes.size shouldBe 1
        fixture.events.takeLast(2) shouldBe listOf("stage", "commit")
        fixture.provider.capture()?.target shouldBe first
        fixture.failSupplier = true
        fixture.engine.initialize() shouldBe ConfigurationOutcome.Unchanged
        fixture.supplierCalls shouldBe 1
        fixture.store.writes.size shouldBe 1
    }

    @Test
    fun defaultResolutionMatrix() {
        val profile =
            "{kind: profile, profiles: {default: {kind: literal, value: 14}, a: {kind: literal, value: 7}, " +
                "b: {kind: literal, value: 21}}}"
        checkDefault(profile, listOf("a"), 7, ConfigurationInputKind.PROFILE)
        checkDefault(profile, listOf("a", "a"), 7, ConfigurationInputKind.PROFILE)
        checkDefault(profile, listOf("absent"), 14, ConfigurationInputKind.PACKAGED_DEFAULT)
        checkDefault(profile, emptyList(), 14, ConfigurationInputKind.PACKAGED_DEFAULT)
        for ((tag, reason) in listOf(
            "{kind: required}" to MISSING_REQUIRED_INPUT,
            "{kind: derived, rule: illustrative prose}" to UNRESOLVED_DERIVED_DEFAULT,
            profile to UNRESOLVED_PROFILE_DEFAULT,
        )) {
            val fixture = EngineFixture(windowDefault(tag))
            fixture.inputs = FirstRunInputs(activeProfiles = listOf("a", "b"))
            assertImportRefused(fixture, reason)
        }
        val noFallback =
            EngineFixture(editCatalog = { catalog ->
                val step = catalog.find(WINDOW)?.latest ?: error("missing window fixture")
                val descriptor = requireNotNull(step.definition)
                val shape = descriptor.shape.copy(default = SettingDefault.Profile(mapOf("a" to SettingDefault.Literal(num(7)))))
                SettingsCatalog(
                    catalog.releases.map { if (it.key == WINDOW) it.copy(definition = descriptor.copy(shape = shape)) else it },
                    catalog.reference,
                )
            })
        assertImportRefused(noFallback, UNRESOLVED_PROFILE_DEFAULT)
    }

    @Test
    fun validResolvedInputTakesPrecedenceForEveryDefaultKind() {
        val tags =
            listOf(
                "{kind: literal, value: 14}",
                "{kind: absent}",
                "{kind: required}",
                "{kind: derived, rule: illustrative prose}",
                "{kind: profile, profiles: {default: {kind: literal, value: 14}}}",
            )
        tags.forEach { tag ->
            listOf(null, WINDOW_ALIAS).forEach { alias ->
                val fixture = EngineFixture(windowDefault(tag))
                fixture.inputs = resolved(num(7), alias)
                val first = fixture.boot()
                first.values[WINDOW] shouldBe num(7)
                first.origins.getValue(WINDOW).inputKind shouldBe ConfigurationInputKind.ENVIRONMENT
                first.origins.getValue(WINDOW).alias shouldBe alias
            }
        }
        val unapproved = EngineFixture()
        unapproved.inputs = resolved(num(7), CANARY)
        assertImportRefused(unapproved, INVALID_ALIAS)
        val nullInput = EngineFixture()
        nullInput.inputs = resolved(json.nullNode())
        assertImportRefused(nullInput, MISSING_MANAGED_VALUE)
    }

    @Test
    fun initializedHeadSkipsSupplierAndClassifiesL5L6States() {
        val fixture = EngineFixture()
        val first = fixture.boot()
        fixture.failSupplier = true
        val extraText =
            engineCatalogText
                .substringAfter("  - key: $SUSPENDED\n")
                .substringBefore("\n\n")
                .replace("FIXTURE_SUSPENDED", "FIXTURE_EXTRA")
        val newer = fixture.load(engineCatalogText + "\n  - key: $EXTRA\n$extraText\n")
        val current =
            first.revise(
                id = first.id.copy(revision = 2),
                catalog = newer,
                values = first.values + (EXTRA to num(3)),
                origins =
                    first.origins + (EXTRA to ConfigurationOrigin(num(3), ConfigurationInputKind.PACKAGED_DEFAULT, initialAbsent = false)),
            )
        fixture.store.install(current)
        val applied = (fixture.engine.initialize(first.id) as ConfigurationOutcome.Applied).snapshot
        applied.unsupportedKeys.keys shouldBe setOf(EXTRA)
        applied.unsupportedKeys.getValue(EXTRA).reason shouldBe "unsupported_key"
        applied.unsupportedKeys.getValue(EXTRA).actual shouldBe null
        (applied.bound(WINDOW) as BoundNumber).value shouldBe 14
        applied.bound(SUSPENDED) shouldBe null
        applied.target.values[SUSPENDED] shouldBe first.values[SUSPENDED]
        fixture.engine.preview(current.id, listOf(ConfigurationEdit.Reset(WINDOW))).reason() shouldBe INCOMPATIBLE
        fixture.set(current.id, 7).reason() shouldBe INCOMPATIBLE

        val suspendedOnly = EngineFixture()
        val local = suspendedOnly.boot()
        suspendedOnly.engine.save(local.id, listOf(ConfigurationEdit.Set(SUSPENDED, num(9)))).reason() shouldBe READ_ONLY
        suspendedOnly.store.writes.size shouldBe 1
        verifyReconciliationRefusals(fixture, first, current)
        fixture.supplierCalls shouldBe 1
        fixture.store.writes.size shouldBe 1
    }

    @Test
    fun boundaryAndCrossFieldValidationRejectWholeBatch() {
        val candidates = listOf(num(0), num(1), num(36_500), num(36_501), num(Int.MAX_VALUE), json.numberNode(14.5), json.textNode("14"))
        for (candidate in candidates) {
            val valid = candidate in listOf(num(1), num(36_500))
            val importing = EngineFixture()
            importing.inputs = resolved(candidate)
            if (valid) importing.boot().values[WINDOW] shouldBe candidate else assertImportRefused(importing, INVALID_VALUE)
            checkBoundaryEdit(candidate, valid)
        }

        val fixture = EngineFixture()
        val first = fixture.boot()
        val captured = fixture.provider.capture()
        val cases =
            listOf(
                listOf(ConfigurationEdit.Set(WINDOW, num(20)), ConfigurationEdit.Set(LIMIT, num(19))) to CROSS_FIELD,
                listOf(ConfigurationEdit.Set(SUSPENDED, num(7))) to READ_ONLY,
                listOf(ConfigurationEdit.Set(CANARY, num(7))) to UNKNOWN_KEY,
                listOf(ConfigurationEdit.Set(WINDOW, num(14))) to NO_CHANGE,
                listOf(ConfigurationEdit.Reset(WINDOW), ConfigurationEdit.Reset(WINDOW)) to DUPLICATE_KEY,
                listOf(ConfigurationEdit.Set(LIMIT, num(20)), ConfigurationEdit.Set(WINDOW, num(0))) to INVALID_VALUE,
                emptyList<ConfigurationEdit>() to EMPTY_BATCH,
            )
        cases.forEach { (batch, reason) ->
            fixture.engine.preview(first.id, batch).reason() shouldBe reason
            fixture.engine.save(first.id, batch).reason() shouldBe reason
        }
        fixture.store.writes.size shouldBe 1
        fixture.provider.capture() shouldBe captured
        fixture.target() shouldBe first
        fixture.engine
            .save(first.id, listOf(ConfigurationEdit.Set(WINDOW, num(20)), ConfigurationEdit.Set(LIMIT, num(21))))
            .shouldBeSaved()
        fixture.target().values[WINDOW] shouldBe num(20)
    }

    @Test
    fun saveSetResetAndRestorePreserveBaselines() {
        val fixture = EngineFixture()
        val first = fixture.boot()
        fixture.set(first.id, 7).shouldBeSaved()
        val edited = fixture.target()
        edited.id.revision shouldBe 2
        edited.values[WINDOW] shouldBe num(7)
        fixture.engine.save(edited.id, listOf(ConfigurationEdit.Reset(WINDOW))).shouldBeSaved()
        val reset = fixture.target()
        reset.id.revision shouldBe 3
        reset.values[WINDOW] shouldBe num(14)
        fixture.engine.save(reset.id, listOf(ConfigurationEdit.Restore(WINDOW, 2))).shouldBeSaved()
        val restored = fixture.target()
        restored.id.revision shouldBe 4
        restored.values[WINDOW] shouldBe num(7)
        fixture.provider.capture()?.target shouldBe restored
        fixture.store.writes.forEach { write -> write.origins.mapValues { it.value.value } shouldBe first.values }
        fixture.store.history[edited.id] = edited.revise(values = edited.values - WINDOW)
        fixture.engine.save(restored.id, listOf(ConfigurationEdit.Restore(WINDOW, 2))).reason() shouldBe KEY_ABSENT_AT_REVISION
        fixture.engine.save(restored.id, listOf(ConfigurationEdit.Restore(WINDOW, 19))).reason() shouldBe REVISION_MISSING
        fixture.set(restored.id.copy(generation = OTHER_GEN), 9).reason() shouldBe STALE
        fixture.set(edited.id, 9).reason() shouldBe STALE
        fixture.store.writes.size shouldBe 4
        fixture.target() shouldBe restored
    }

    @Test
    fun providerCapturesImmutableSnapshotAndWithholdsFailedSwap() {
        val fixture = EngineFixture()
        val first = fixture.boot()
        val capture = requireNotNull(fixture.provider.capture())
        val originalBinding = capture.bound(LIMIT)
        fixture.events.clear()
        fixture.window.failBind = true
        fixture.set(first.id, 7).reason() shouldBe BIND_FAILED
        fixture.events.last() shouldBe "bind:$WINDOW"
        fixture.window.failBind = false
        fixture.store.failCommit = true
        fixture.set(first.id, 7).reason() shouldBe COMMIT_FAILED
        fixture.events.last() shouldBe "stage"
        fixture.store.writes.size shouldBe 1
        fixture.provider.capture() shouldBe capture
        fixture.store.failCommit = false
        fixture.set(first.id, 7).shouldBeSaved()
        val next = requireNotNull(fixture.provider.capture())
        capture.target.id.revision shouldBe 1
        capture.target.values[WINDOW] shouldBe num(14)
        next.target.id.revision shouldBe 2
        next.target.values[WINDOW] shouldBe num(7)
        (next.bound(LIMIT) === originalBinding) shouldBe true
        fixture.events.count { it == "bind:$LIMIT" } shouldBe 0
        fixture.provider.publish(capture) shouldBe false
        fixture.provider.capture() shouldBe next
        fixture.window.readBack() shouldBe null
        fixture.window.activate(next.bound(WINDOW) as BoundNumber)
        fixture.window.readBack()?.value shouldBe 7
    }

    @Test
    fun redactsRejectedCanaryFromOutcomesAndDiagnostics() {
        val fixture = EngineFixture()
        fixture.inputs = resolved(json.textNode(CANARY))
        assertImportRefused(fixture, INVALID_VALUE)
        fixture.failSupplier = true
        val sourceFailure = fixture.engine.initialize()
        sourceFailure.reason() shouldBe INPUT_UNAVAILABLE
        fixture.failSupplier = false
        fixture.inputs = FirstRunInputs()
        val first = fixture.boot()
        val invalid = ConfigurationEdit.Set(WINDOW, json.textNode(CANARY))
        val invalidSet = fixture.engine.save(first.id, listOf(invalid))
        invalidSet.reason() shouldBe INVALID_VALUE
        fixture.textAdapter.rejectText = true
        val adapterRejection = fixture.engine.save(first.id, listOf(ConfigurationEdit.Set(EMPTY, json.textNode(CANARY))))
        adapterRejection.reason() shouldBe ADAPTER_REJECTED
        val diagnostic = listOf(fixture.inputs, invalid, sourceFailure, invalidSet, adapterRejection, fixture.events, fixture.store.writes)
        diagnostic.toString().contains(CANARY) shouldBe false
        diagnostic.toString().contains("refused input") shouldBe false
        fixture.target() shouldBe first
        fixture.store.writes.size shouldBe 1
    }

    @Test
    fun anAbsentBaselineSurvivesALaterLiteralDefault() {
        val absent = windowDefault("{kind: absent}")
        val literal = "{kind: literal, value: 14}"
        val recorded = listOf(null, ConfigurationInputKind.PACKAGED_DEFAULT, null, true)

        val saved = fixtureWithoutRules(absent)
        val first = saved.boot()
        first.baseline(WINDOW) shouldBe recorded
        saved.set(first.id, 7).shouldBeSaved()
        val corrected = saved.load(withRelease(absent, WINDOW, 2, SettingPolicy.DEFINITION_ONLY, literal))
        (saved.engine(corrected).initialize() is ConfigurationOutcome.Applied) shouldBe true
        val upgraded = saved.target()
        upgraded.id.revision shouldBe 3
        upgraded.values[WINDOW] shouldBe num(7)
        upgraded.baseline(WINDOW) shouldBe recorded
        saved.shouldLoad(corrected)
        val reset = saved.engine(corrected).preview(upgraded.id, listOf(ConfigurationEdit.Reset(WINDOW)))
        reset shouldBe ConfigurationOutcome.Refused(MISSING_MANAGED_VALUE, WINDOW)
        saved.store.writes.size shouldBe 3
        saved.signals shouldBe listOf(upgraded.id)

        val unsaved = fixtureWithoutRules(absent)
        unsaved.boot()
        unsaved.shouldRefuseValue(corrected)

        val replaced = fixtureWithoutRules(absent)
        replaced.boot()
        val both = replaced.load(withRelease(absent, WINDOW, 2, SettingPolicy.BOTH, literal, value = 12))
        (replaced.engine(both).initialize() is ConfigurationOutcome.Applied) shouldBe true
        replaced.target().values[WINDOW] shouldBe num(12)
        replaced.target().baseline(WINDOW) shouldBe recorded
        replaced.shouldLoad(both)
    }

    @Test
    fun aLostOrInventedBaselineIsRefusedWhateverTheHistoryAllows() {
        val history = withRelease(windowDefault("{kind: absent}"), WINDOW, 2, SettingPolicy.DEFINITION_ONLY, "{kind: literal, value: 14}")
        val fixture = fixtureWithoutRules(history)
        val first = fixture.boot()
        first.baseline(WINDOW) shouldBe listOf(num(14), ConfigurationInputKind.PACKAGED_DEFAULT, null, false)
        fixture.set(first.id, 7).shouldBeSaved()
        val intact = fixture.target()
        fixture.reviseBaseline(WINDOW, value = null, initialAbsent = false)
        fixture.shouldRefuseValue(fixture.catalog)
        fixture.store.install(intact)
        fixture.shouldLoad(fixture.catalog)
        fixture.reviseBaseline(WINDOW, value = num(14), initialAbsent = true)
        fixture.shouldRefuseValue(fixture.catalog)
    }

    @Test
    fun oneProfileDefaultRecordsAbsenceForTheProfileThatWasAbsent() {
        val text =
            windowDefault(
                "{kind: profile, profiles: {default: {kind: literal, value: 14}, a: {kind: absent}, b: {kind: literal, value: 14}}}",
            )
        val (absent, literal) =
            listOf("a", "b").map { profile ->
                fixtureWithoutRules(text).also { fixture ->
                    fixture.inputs = FirstRunInputs(activeProfiles = listOf(profile))
                    fixture.set(fixture.boot().id, 7).shouldBeSaved()
                }
            }
        val lost = absent.target().baseline(WINDOW)
        lost shouldBe listOf(null, ConfigurationInputKind.PROFILE, null, true)
        absent.shouldLoad(absent.catalog)

        literal.target().baseline(WINDOW) shouldBe listOf(num(14), ConfigurationInputKind.PROFILE, null, false)
        literal.reviseBaseline(WINDOW, value = null, initialAbsent = false)
        literal.target().values[WINDOW] shouldBe absent.target().values[WINDOW]
        literal.target().baseline(WINDOW) shouldBe lost.dropLast(1) + false
        literal.shouldRefuseValue(literal.catalog)
    }

    @Test
    fun aPromotedKeyTakesItsSeedAsTargetAndBaseline() {
        val fixture = fixtureWithoutRules(catalogWithExternalExtra)
        (EXTRA in fixture.boot().values) shouldBe false
        val managed =
            withRelease(catalogWithExternalExtra, EXTRA, 2, SettingPolicy.BOTH, "{kind: absent}", value = 14)
                .let { it.substringBeforeLast("owner: deployment") + "owner: database" + it.substringAfterLast("owner: deployment") }
        val promoted = fixture.load(managed)
        fixture.failSupplier = true
        (fixture.engine(promoted).initialize() is ConfigurationOutcome.Applied) shouldBe true
        fixture.supplierCalls shouldBe 1
        fixture.target().values[EXTRA] shouldBe num(14)
        fixture.target().baseline(EXTRA) shouldBe listOf(num(14), ConfigurationInputKind.RELEASE_SEED, null, false)
        fixture.shouldLoad(promoted)
        fixture.reviseBaseline(EXTRA, value = null, initialAbsent = false)
        fixture.shouldRefuseValue(promoted, EXTRA)
    }

    @Test
    fun anUpgradeThatReplacesASavedValueOutsideItsLimitsIsRefused() {
        val fixture = EngineFixture()
        fixture.boot()
        fixture.reviseValues(WINDOW to num(OUT_OF_RANGE))
        fixture.shouldRefuseValue(fixture.load(replacingWindow), reason = INVALID_VALUE).version shouldBe null
    }

    @Test
    fun anUpgradeThatWidensTheLimitsOverASavedValueOutsideThemIsRefused() {
        val fixture = EngineFixture()
        fixture.boot()
        fixture.reviseValues(WINDOW to num(0))
        val definition = windowRelease(engineCatalogText, SettingPolicy.DEFINITION_ONLY)
        val limits = "constraints: {min: 1, max: 36500}"
        val lowered = definition.substringBeforeLast(limits) + "constraints: {min: 0, max: 36500}" + definition.substringAfterLast(limits)
        fixture.shouldRefuseValue(fixture.load(lowered), reason = INVALID_VALUE).version shouldBe null
    }

    @Test
    fun theSameUpgradeInstallsOverAValidSavedValue() {
        val fixture = EngineFixture()
        fixture.boot()
        fixture.shouldInstall(fixture.load(replacingWindow), 10)
    }

    @Test
    fun theSavedHeadIsNotCheckedByThisBuildsRules() {
        val fixture = EngineFixture()
        fixture.boot()
        fixture.reviseValues(LIMIT to num(5))
        fixture.shouldInstall(fixture.load(windowRelease(engineCatalogText, SettingPolicy.BOTH, value = 3)), 3)
    }

    @Test
    fun theSavedHeadIsNotCheckedByThisBuildsAdapters() {
        val fixture = EngineFixture()
        fixture.boot()
        fixture.window.rejectValue = num(14)
        fixture.shouldInstall(fixture.load(replacingWindow), 10)
    }

    @Test
    fun theFirstSavedValueRefusedIsTheFirstByKey() {
        val (fixture, shipped) = twoInvalidValues()
        val keys = fixture.catalog.settings.map { it.definition.key }
        (keys.indexOf(WINDOW) < keys.indexOf(LIMIT)) shouldBe true
        fixture.shouldRefuseValue(shipped, LIMIT, INVALID_VALUE).version shouldBe null
    }

    /** A new process installs [catalog] over the head: one revision, one upgrade and one signal, with the window at [value]. */
    private fun EngineFixture.shouldInstall(
        catalog: SettingsCatalog,
        value: Int,
    ) {
        val writes = store.writes.size
        val outcome = engine(catalog).initialize()
        check(outcome is ConfigurationOutcome.Applied) { "Expected the release to install, received $outcome" }
        target().values[WINDOW] shouldBe num(value)
        store.writes.size shouldBe writes + 1
        store.upgrades.size shouldBe 1
        signals shouldBe listOf(target().id)
    }
}
