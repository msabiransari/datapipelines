package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.once
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_MANAGED_VALUE
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.matchers.shouldBe

/** A fixture whose window may be absent, so the rule between the window and the ceiling is left out. */
internal fun fixtureWithoutRules(text: String): EngineFixture = EngineFixture(text, rules = emptyList())

/** [text] with one more release of [key], copied from its first entry. */
internal fun withRelease(
    text: String,
    key: String,
    version: Int,
    policy: SettingPolicy,
    default: String,
    value: Int? = null,
): String {
    val entry = entryOf(text, key)
    val authored = entry.lines().single { it.trimStart().startsWith("default:") }
    val step =
        entry
            .lines()
            .filterNot { it.trimStart().startsWith("value:") }
            .joinToString("\n")
            .once(authored, "    default: $default")
            .replace(
                Regex("version: 1\n    policy: \\w+"),
                "version: $version\n    policy: $policy" + value?.let { "\n    value: $it" }.orEmpty(),
            )
    return "${text.trimEnd()}\n\n  - key: $key\n$step\n"
}

private fun entryOf(
    text: String,
    key: String,
): String = text.substringAfter("  - key: $key\n").substringBefore("\n\n").trimEnd()

/** The fixture with [EXTRA] as a deployment setting that has the form of the suspended one. */
internal val catalogWithExternalExtra: String by lazy {
    val external =
        entryOf(engineCatalogText, SUSPENDED)
            .once("FIXTURE_SUSPENDED", "FIXTURE_EXTRA")
            .once("policy: BOTH", "policy: DEFINITION_ONLY")
            .once("owner: database", "owner: deployment")
    "${engineCatalogText.trimEnd()}\n\n  - key: $EXTRA\n$external\n"
}

/** The fixture with [EXTRA] as a managed setting that no build of the fixture edits, as a newer build would add it. */
internal val catalogWithManagedExtra: String by lazy {
    "${engineCatalogText.trimEnd()}\n\n  - key: $EXTRA\n${entryOf(
        engineCatalogText,
        SUSPENDED,
    ).once("FIXTURE_SUSPENDED", "FIXTURE_EXTRA")}\n"
}

/** All four stored properties of a baseline. */
internal fun ConfigurationOrigin.facts(): List<Any?> = listOf(value, inputKind, alias, initialAbsent)

internal fun ConfigurationRevision.baseline(key: String): List<Any?> = origins.getValue(key).facts()

/** A new process over the store of this fixture loads its head and writes nothing. */
internal fun EngineFixture.shouldLoad(catalog: SettingsCatalog) {
    val writes = store.writes.size
    val provider = ConfigurationSnapshotProvider()
    val outcome = engine(catalog, provider).initialize()
    check(outcome is ConfigurationOutcome.Applied) { "Expected the head to load, received $outcome" }
    provider.capture()?.target shouldBe target()
    store.writes.size shouldBe writes
}

/** A new process over the store of this fixture is refused for [key] with [reason], writes nothing and publishes nothing. */
internal fun EngineFixture.shouldRefuseValue(
    catalog: SettingsCatalog,
    key: String = WINDOW,
    reason: ConfigurationReason = MISSING_MANAGED_VALUE,
): ConfigurationOutcome.Refused {
    val writes = store.writes.size
    val upgrades = store.upgrades.size
    val signalled = signals.size
    val head = target()
    val provider = ConfigurationSnapshotProvider()
    val outcome = engine(catalog, provider).initialize()
    check(outcome is ConfigurationOutcome.Refused) {
        "Expected a refusal, received ${outcome.javaClass.simpleName} with $key at ${target().values[key]}"
    }
    val refusal = outcome
    (refusal.reason to refusal.key) shouldBe (reason to key)
    provider.capture() shouldBe null
    store.writes.size shouldBe writes
    store.upgrades.size shouldBe upgrades
    signals.size shouldBe signalled
    target() shouldBe head
    return refusal
}

/** Replaces saved values in the head and nothing else, as a store edited by hand would hold them. */
internal fun EngineFixture.reviseValues(vararg values: Pair<String, JsonNode?>) {
    val head = target()
    store.install(head.revise(values = head.values + values))
}

/** [text] with the window at version 2 under [policy], its default unchanged and [value] as the release value. */
internal fun windowRelease(
    text: String,
    policy: SettingPolicy,
    value: Int? = null,
): String = withRelease(text, WINDOW, 2, policy, "{kind: literal, value: 14}", value)

/** The fixture catalog with a second release that replaces the window with 10. */
internal val replacingWindow: String by lazy { windowRelease(engineCatalogText, SettingPolicy.BOTH, value = 10) }

/**
 * The fixture catalog with the window in the category that sorts first. In the catalog's own order the window then comes before
 * the ceiling, and in key order after it.
 */
internal val windowBeforeCeiling: String by lazy {
    val first = "category: Fixture editing"
    val at = engineCatalogText.indexOf(first)
    check(engineCatalogText.substring(0, at).substringAfterLast("  - key: ").startsWith("$WINDOW\n"))
    engineCatalogText.replaceRange(at, at + first.length, "category: Fixture deployment")
}

/** A booted fixture whose head holds a window and a ceiling outside their limits, and a build that changes only the note. */
internal fun twoInvalidValues(): Pair<EngineFixture, SettingsCatalog> {
    val fixture = EngineFixture(windowBeforeCeiling)
    fixture.boot()
    fixture.reviseValues(WINDOW to num(OUT_OF_RANGE), LIMIT to num(OUT_OF_RANGE))
    val shipped = withRelease(windowBeforeCeiling, EMPTY, 2, SettingPolicy.DEFINITION_ONLY, "{kind: literal, value: \"hello\"}")
    return fixture to fixture.load(shipped)
}

internal const val OUT_OF_RANGE = 987_654_321

/** Replaces the stored baseline of [key] in the head and nothing else. */
internal fun EngineFixture.reviseBaseline(
    key: String,
    value: JsonNode?,
    initialAbsent: Boolean,
) {
    val head = target()
    val origin = head.origins.getValue(key)
    store.install(head.revise(origins = head.origins + (key to ConfigurationOrigin(value, origin.inputKind, initialAbsent, origin.alias))))
}
