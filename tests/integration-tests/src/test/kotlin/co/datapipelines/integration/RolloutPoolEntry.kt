package co.datapipelines.integration

import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configurationstore.ConfigurationConnections
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.springframework.web.util.HtmlUtils
import java.net.URI
import java.time.Duration

/** The two settings of the metadata pool, whose text states limits that the running binary has as constants (#1376). */
internal enum class RolloutPoolEntry(
    val key: String,
) {
    SIZE("spring.datasource.hikari.maximum-pool-size"),
    WAIT("spring.datasource.hikari.connection-timeout"),
    ;

    /** The tracked entry, as the loader typed it. */
    private val tracked: JsonNode by lazy {
        SettingsCatalogLoader
            .loadPackagedReference()
            .releases
            .single { it.key == key }
            .authored
    }
    private val usual: Int get() = tracked["default"]["value"].intValue()
    private val sample: Int get() = tracked["example"].intValue()

    /** Everything a reader is told, in the order of the reference. */
    fun shouldBeReadIn(
        surface: String,
        body: String,
    ) {
        val text = plain(body)
        withClue("$key in $surface") {
            for (field in listOf("description", "example_help")) (plain(tracked[field].textValue()) in text) shouldBe true
            (key in text) shouldBe true
        }
    }

    /** The definition lines of [shown] are the tracked entry's own fields. */
    fun shouldEqualTracked(shown: List<String>) {
        val fields = shown.associate { it.removePrefix("- ").substringBefore(": ") to it.substringAfter(": ") }
        withClue("$key: $fields") {
            for (field in listOf("description", "example_help")) {
                plain(fields.getValue(field)) shouldBe plain(tracked[field].textValue())
            }
            plain(fields.getValue("example")) shouldBe "$sample"
            plain(fields.getValue("default")) shouldBe "$usual"
        }
    }

    /** The numbers that [shown] states are the ones the serving binary keeps to. */
    fun shouldMeanWhatTheBinaryDoes(shown: List<String>) {
        fun field(name: String) = shown.single { it.startsWith("- $name: ") }.substringAfter(": ")
        withClue(key) { faults(field("description"), field("example_help"), usual, sample).shouldBeEmpty() }
    }

    /** What the text gets wrong about a primary pool with the limits [usual] and [sample]. Empty when it gets nothing wrong. */
    fun faults(
        description: String,
        help: String,
        usual: Int,
        sample: Int,
    ): List<String> =
        when (this) {
            SIZE -> {
                val more = ConfigurationConnections.SIZE
                listOfNotNull(
                    description.lacks("the refresh's own limit", more, 1),
                    description.lacks("the total of the default", usual + more, usual),
                    description.lacks("the total of the example", sample + more, sample),
                    help.lacks("the example's limit", sample),
                    help.lacks("the refresh's share and the total of the example", more, sample + more),
                )
            }

            WAIT -> {
                val own = ConfigurationConnections.CHECKOUT
                val shorter = Duration.ofMillis(SHORTER_MILLIS)
                val refresh = seconds(minOf(own, Duration.ofMillis(sample.toLong())))
                listOfNotNull(
                    description.lacks("the refresh's own wait", seconds(own)),
                    description.lacks("both waits of the example", sample, sample / MILLIS, refresh),
                    description.lacks("the wait under a shorter setting", SHORTER_MILLIS.toInt(), seconds(minOf(own, shorter))),
                    help.lacks("the example's wait", sample / MILLIS),
                    help.lacks("the refresh's wait", seconds(own)),
                )
            }
        }

    companion object {
        private const val MILLIS = 1000
        private const val SHORTER_MILLIS = 2000L
        private val SENTENCE = Regex("(?<=[.;:])\\s+")
        private val NUMBER = Regex("(?<![\\d.#§-])\\d+(?![\\d.]*\\d)")

        private fun seconds(time: Duration) = time.toSeconds().toInt()

        /** Null when one sentence states every one of [numbers]. */
        private fun String.lacks(
            what: String,
            vararg numbers: Int,
        ): String? =
            what.takeUnless {
                plain(this).split(SENTENCE).any { sentence ->
                    NUMBER
                        .findAll(sentence)
                        .mapNotNull { it.value.toIntOrNull() }
                        .toSet()
                        .containsAll(numbers.toList())
                }
            }

        /** The words a reader sees, without the markup of Markdown or HTML. */
        fun plain(body: String): String =
            HtmlUtils
                .htmlUnescape(body.replace(Regex("<[^>]+>"), ""))
                .replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
                .replace(Regex("[`*\\\\]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()

        /** Every route, tool and resource that carries setting text shows both entries, directly and through [proxy]. */
        fun shouldBeReadEverywhere(readers: ConfigurationHelpReaders) {
            fun check(
                surface: String,
                body: String,
            ) = entries.forEach { it.shouldBeReadIn(surface, body) }
            for (route in ConfigurationHelpRoute.installed + ConfigurationHelpRoute("/docs/configuration", authenticated = true)) {
                for (origin in listOf(readers.server.origin, readers.proxy.uri)) {
                    check("${route.path} ${route.accept}", route.verify(origin))
                }
            }
            val parts = readers.mcp.parts().map { it["markdown"].textValue() }
            check("docs_get", parts.joinToString("\n"))
            check("resources/read", readers.mcp.resource())
            val shown = settingEntries(parts)
            entries.forEach { it.shouldEqualTracked(shown.getValue(it.key)) }
        }

        /** The figures of the assembled manual and of the deployment page, once on one boot. */
        fun shouldMeanWhatTheBinaryDoes(
            mcp: ConfigurationHelpMcp,
            origin: URI,
        ) {
            val shown = settingEntries(mcp.parts().map { it["markdown"].textValue() })
            entries.forEach { it.shouldMeanWhatTheBinaryDoes(shown.getValue(it.key)) }
            val deployment = ConfigurationHelpRoute("/docs/deployment.md", policy = ConfigurationHelpRoute.SHORT).verify(origin)
            deployment.lacks("the figure for the default", SIZE.usual, SIZE.usual + ConfigurationConnections.SIZE) shouldBe null
        }
    }
}
