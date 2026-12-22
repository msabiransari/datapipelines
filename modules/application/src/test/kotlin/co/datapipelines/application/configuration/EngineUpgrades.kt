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

/** A new process over the store of this fixture is refused for [key], writes nothing and publishes nothing. */
internal fun EngineFixture.shouldRefuseValue(
    catalog: SettingsCatalog,
    key: String = WINDOW,
) {
    val writes = store.writes.size
    val head = target()
    val provider = ConfigurationSnapshotProvider()
    val refusal = engine(catalog, provider).initialize() as ConfigurationOutcome.Refused
    (refusal.reason to refusal.key) shouldBe (MISSING_MANAGED_VALUE to key)
    provider.capture() shouldBe null
    store.writes.size shouldBe writes
    target() shouldBe head
}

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
