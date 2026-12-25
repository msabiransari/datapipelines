package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow

/** The shared fixture catalog, edits of it that change one thing at a time, and the adapter its one editable entry needs. */
internal object CatalogFixture {
    const val EDITABLE = "datapipelines.fixture.window-days"
    const val SECRET = "datapipelines.fixture.access-token"

    val text: String by lazy {
        checkNotNull(javaClass.getResourceAsStream("/configuration/catalog-types.yml")).use { it.readBytes().decodeToString() }
    }

    val packagedAdapters: SettingsAdapterRegistry
        get() = SettingsAdapterRegistry(listOf(WindowAdapter("datapipelines.ui.actively-developed-days")))

    val adapters: SettingsAdapterRegistry get() = SettingsAdapterRegistry(listOf(WindowAdapter()))

    fun load(
        text: String = this.text,
        adapters: SettingsAdapterRegistry = this.adapters,
    ): SettingsCatalog = SettingsCatalogLoader(adapters).load(text.toByteArray())

    fun refusal(
        text: String,
        adapters: SettingsAdapterRegistry = this.adapters,
    ): List<CatalogProblem> = shouldThrow<SettingsCatalogException> { load(text, adapters) }.problems

    /** The fixture with [old] replaced by [new] in the entry of [key]. Fails when [old] is not there exactly once. */
    fun edit(
        key: String,
        old: String,
        new: String,
    ): String {
        val start = text.indexOf("  - key: $key\n").also { check(it >= 0) { "no entry $key" } }
        val end = text.indexOf("\n\n", start)
        return text.substring(0, start) + text.substring(start, end).once(old, new) + text.substring(end)
    }

    /** [base] with [entry], a YAML flow mapping, after its last setting. */
    fun append(
        entry: String,
        base: String = text,
    ): String = base.once("\nreference:\n", "\n  - ${entry.trimIndent().prependIndent("    ").trim()}\n\nreference:\n")

    fun String.once(
        old: String,
        new: String,
    ): String {
        check(split(old).size == 2) { "`$old` does not occur exactly once" }
        return replace(old, new)
    }

    /** A complete adapter over a real, if tiny, consumer: [readBack] asks the consumer, not the last activation. */
    class WindowAdapter(
        override val settingId: String = EDITABLE,
    ) : SettingAdapter<Int> {
        private var inUse: Int? = null

        override fun validate(candidate: JsonNode): List<String> = if (candidate.isInt) emptyList() else listOf("not a number of days")

        override fun snapshot(candidate: JsonNode): Int = candidate.intValue()

        override fun activate(snapshot: Int) {
            inUse = snapshot
        }

        override fun readBack(): Int? = inUse
    }
}
