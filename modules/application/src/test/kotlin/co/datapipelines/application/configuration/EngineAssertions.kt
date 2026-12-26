package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.GENERATION_CHANGED
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_SINGLETON
import co.datapipelines.application.configuration.ConfigurationReason.READER_FLOOR_INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.REVISION_REGRESSED
import co.datapipelines.application.configuration.ConfigurationReason.UNEXPECTED_FIRST_RUN
import io.kotest.matchers.shouldBe

internal fun windowDefault(tag: String): String = engineCatalogText.replace("default: {kind: literal, value: 14}", "default: $tag")

internal fun checkDefault(
    tag: String,
    profiles: List<String>,
    expected: Int,
    kind: ConfigurationInputKind,
) {
    val fixture = EngineFixture(windowDefault(tag))
    fixture.inputs = FirstRunInputs(activeProfiles = profiles)
    val value = fixture.boot()
    value.values[WINDOW] shouldBe num(expected)
    value.origins.getValue(WINDOW).inputKind shouldBe kind
    value.origins.getValue(WINDOW).alias shouldBe null
}

internal fun resolved(
    value: com.fasterxml.jackson.databind.JsonNode,
    alias: String? = null,
): FirstRunInputs = FirstRunInputs(values = mapOf(WINDOW to ResolvedConfigurationInput(value, ConfigurationInputKind.ENVIRONMENT, alias)))

internal fun assertImportRefused(
    fixture: EngineFixture,
    reason: ConfigurationReason,
) {
    val refusal = fixture.engine.initialize()
    refusal.reason() shouldBe reason
    refusal.toString().contains(CANARY) shouldBe false
    fixture.store.state shouldBe ConfigurationState(firstRun = true)
    fixture.store.writes.size shouldBe 0
    fixture.provider.capture() shouldBe null
}

internal fun ConfigurationOutcome.shouldBeSaved() {
    val observed = (this as? ConfigurationOutcome.Refused)?.reason?.wire ?: javaClass.simpleName
    check(this is ConfigurationOutcome.Saved) { "Expected a saved target, received $observed" }
}

internal fun checkBoundaryEdit(
    candidate: com.fasterxml.jackson.databind.JsonNode,
    valid: Boolean,
) {
    val fixture = EngineFixture()
    val first = fixture.boot()
    val edits = listOf(ConfigurationEdit.Set(WINDOW, candidate))
    val preview = fixture.engine.preview(first.id, edits)
    fixture.target() shouldBe first
    if (valid) {
        (preview as ConfigurationOutcome.Preview).target.values[WINDOW] shouldBe candidate
        fixture.engine.save(first.id, edits).shouldBeSaved()
        fixture.target().values[WINDOW] shouldBe candidate
    } else {
        preview.reason() shouldBe INVALID_VALUE
        fixture.engine.save(first.id, edits).reason() shouldBe INVALID_VALUE
        fixture.store.writes.size shouldBe 1
        fixture.provider.capture()?.target shouldBe first
    }
}

internal fun verifyReconciliationRefusals(
    fixture: EngineFixture,
    first: ConfigurationRevision,
    current: ConfigurationRevision,
) {
    val applied = fixture.provider.capture()
    val installed = requireNotNull(fixture.store.state)
    val cases =
        listOf(
            null to MISSING_SINGLETON,
            ConfigurationState(firstRun = true) to UNEXPECTED_FIRST_RUN,
            installed.copy(firstRun = true) to INVALID_STATE,
            installed.copy(head = current.revise(values = current.values - SUSPENDED)) to MISSING_MANAGED_VALUE,
            installed.copy(head = current.revise(origins = current.origins - SUSPENDED)) to MISSING_MANAGED_VALUE,
            installed.copy(head = current.revise(values = current.values + (WINDOW to null))) to MISSING_MANAGED_VALUE,
        )
    cases.forEach { (state, reason) ->
        fixture.store.state = state
        val outcome = fixture.engine.initialize(current.id) as ConfigurationOutcome.Refused
        outcome.reason shouldBe reason
        outcome.requiresFence shouldBe true
    }
    val heads =
        listOf(
            current.revise(id = current.id.copy(generation = OTHER_GEN)) to GENERATION_CHANGED,
            first to REVISION_REGRESSED,
            current.revise(floor = 2) to READER_FLOOR_INCOMPATIBLE,
        )
    heads.forEach { (head, reason) ->
        fixture.store.install(head)
        val outcome = fixture.engine.initialize(current.id) as ConfigurationOutcome.Refused
        outcome.reason shouldBe reason
        outcome.requiresFence shouldBe true
    }
    fixture.store.install(current)
    fixture.engine.initialize(current.id) shouldBe ConfigurationOutcome.Unchanged
    fixture.provider.capture() shouldBe applied
}
