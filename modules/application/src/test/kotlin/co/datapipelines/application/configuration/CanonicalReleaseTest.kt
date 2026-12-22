package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.WindowAdapter
import co.datapipelines.application.configuration.CatalogFixture.once
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class CanonicalReleaseTest {
    private val stored = ObjectMapper().readTree(resource("first-writer-rows.json"))
    private val authored = history(resource("first-writer-catalog.yml"))

    @Test
    fun canonicalReleaseEntryDropsSpellingAndKeepsPresence() {
        val text =
            "{b: [2, 1.50], a: {z: true, 10: x, 9: null}, " +
                "\uFF5E: 1.0e+2, \uD83D\uDE00: 0.0, t: \"q\\\"\\\\\\n\\u0001é\"}"
        val entry = CatalogYaml.read(text.toByteArray())
        canonicalReleaseEntry(entry) shouldBe
            "{\"a\":{\"10\":\"x\",\"9\":null,\"z\":true},\"b\":[2,1.5],\"t\":\"q\\\"\\\\\\n\\u0001é\",\"\uFF5E\":100,\"\uD83D\uDE00\":0}"
        canonicalReleaseEntry(CatalogYaml.read("{a: 1}".toByteArray())) shouldNotBe
            canonicalReleaseEntry(CatalogYaml.read("{a: '1'}".toByteArray()))
        canonicalReleaseEntry(CatalogYaml.read("{a: 1}".toByteArray())) shouldNotBe
            canonicalReleaseEntry(CatalogYaml.read("{a: 1, b: null}".toByteArray()))
    }

    @Test
    fun canonicalReleaseEntryMatchesTheIndependentlyWrittenArray() {
        val expected = resource("window-history-canonical.json").removeSuffix("\n")
        val catalog = history(resource("window-history.yml"))
        catalog.releases.joinToString(",", "[", "]") { canonicalReleaseEntry(it.authored) } shouldBe expected
        val digest = MessageDigest.getInstance("SHA-256").digest(expected.toByteArray())
        releaseIdentity(catalog) shouldBe digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun formattingDoesNotChangeAnEntryAndAnAuthoredDefaultDoes() {
        val original = authored.releases.first()
        val text = resource("first-writer-catalog.yml")
        val moved =
            text
                .once("    label: Test window\n", "")
                .once("    description: Counts", "    # moved\n    label:   \"Test window\"\n    description: Counts")
        canonicalReleaseEntry(history(moved).releases.first().authored) shouldBe canonicalReleaseEntry(original.authored)
        val anchored =
            history(
                text.once("    dependencies: []\n", "    dependencies: []\n    help_anchor: test.window-days\n"),
            ).releases.first()
        anchored.definition shouldBe original.definition
        canonicalReleaseEntry(anchored.authored) shouldNotBe canonicalReleaseEntry(original.authored)
    }

    /** The first writer stored the resolved dependencies of every entry, so it lost whether an author had written them. */
    @Test
    fun firstWriterKeptOnlyAnEntryThatAuthoredItsDependencies() {
        val (lossless, lossy) = authored.releases
        canonicalReleaseEntry(stored[0]["release_json"]) shouldBe canonicalReleaseEntry(lossless.authored)
        lossy.authored.has("dependencies") shouldBe false
        stored[1]["release_json"]["dependencies"] shouldBe json.arrayNode()
        canonicalReleaseEntry(stored[1]["release_json"]) shouldNotBe canonicalReleaseEntry(lossy.authored)
        val withDependencies = lossy.authored.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        withDependencies.set<JsonNode>("dependencies", json.arrayNode())
        canonicalReleaseEntry(stored[1]["release_json"]) shouldBe canonicalReleaseEntry(withDependencies)
    }

    private fun history(text: String): SettingsCatalog =
        SettingsCatalogLoader(SettingsAdapterRegistry(listOf(WindowAdapter("test.window-days")))).load(text.toByteArray())

    private fun resource(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/configuration/upgrade/$name")).use { it.readBytes().decodeToString() }
}
