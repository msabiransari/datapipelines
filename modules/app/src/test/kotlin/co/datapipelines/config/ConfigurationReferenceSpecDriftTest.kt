package co.datapipelines.config

import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import java.io.File

/** Whole-reference coverage complements the domain-specific default and validation guards. */
class ConfigurationReferenceSpecDriftTest {
    private val activityKey = co.datapipelines.web.configuration.ActivitySetting.KEY
    private val inventory = ConfigurationReferenceInventory
    private val doc by lazy { File(inventory.root, "docs/configuration.md").readText() }
    private val resourceDir = File(inventory.root, "modules/app/src/main/resources")

    @Test
    fun `documented base template exactly matches every shipped key value and environment placeholder`() {
        val template = inventory.blocks(doc.substringAfter("## 5.").substringBefore("## 6.")).single()
        inventory.yaml(template) shouldBe inventory.yaml(File(resourceDir, "application.yml").readText())
    }

    @Test
    fun `every shipped posture file has an exact documented template`() {
        val shipped = resourceDir.listFiles().orEmpty().filter { it.name.startsWith("application-") && it.extension == "yml" }
        shipped.shouldNotBeEmpty()
        val blocks = inventory.blocks(doc.substringAfter("## 6.").substringBefore("## 7."))
        blocks.size shouldBe shipped.size
        shipped.forEach { file ->
            val block = blocks.single { it.lineSequence().first() == "# ${file.name}" }
            inventory.yaml(block) shouldBe inventory.yaml(file.readText())
        }
    }

    @Test
    fun `every shipped leaf has an explanatory reference row`() {
        val shipped = inventory.yaml(File(resourceDir, "application.yml").readText())
        shipped.keys.shouldNotBeEmpty()
        val rows = inventory.rows(doc.substringBefore("## 4."))
        rows.shouldNotBeEmpty()
        shipped.keys.filterNot { inventory.covered(it, rows) }.sorted() shouldContainExactly emptyList()
    }

    @Test
    fun `scalar defaults in explanatory tables agree with shipped fallback values`() {
        val shipped = inventory.yaml(File(resourceDir, "application.yml").readText())
        val defaults = inventory.scalarDefaults(doc.substringBefore("## 4.")).filterKeys { it in shipped }
        defaults.keys.shouldNotBeEmpty()
        defaults.forEach { (key, documented) ->
            val raw = shipped.getValue(key)
            val fallback = Regex("""^\$\{[^:}]+:(.*)}$""").matchEntire(raw)?.groupValues?.get(1) ?: raw
            (key to documented) shouldBe (key to fallback)
        }
    }

    @Test
    fun `every compiled property binding including unshipped fields has an explanatory row`() {
        val bindings = inventory.bindings()
        bindings.keys.shouldNotBeEmpty()
        val rows = inventory.rows(doc.substringBefore("## 4."))
        val missing = bindings.flatMap { (type, keys) -> keys.filterNot { inventory.covered(it, rows) }.map { "$type: $it" } }
        missing.sorted() shouldContainExactly emptyList()
    }

    @Test
    fun `direct property reads and key constants remain documented including refused legacy settings`() {
        val keys = inventory.directKeys()
        keys.shouldNotBeEmpty()
        val rows = inventory.rows(doc.substringBefore("## 4."))
        // Removed settings deliberately have refusal prose, not tunable rows.
        val removed = setOf("datapipelines.workspaces.provisioning-mode", "datapipelines.workspaces.open-join")
        keys.filterNot { inventory.covered(it, rows) || (it in removed && doc.contains("`$it`")) }.sorted() shouldContainExactly emptyList()
    }

    @Test
    fun `documented application rows still have a declaration`() {
        val known = inventory.bindings().values.flatten() + inventory.directKeys()
        val rows = inventory.rows(doc.substringBefore("## 4.")).filter { it.startsWith("datapipelines.") }
        rows
            .filterNot { inventory.covered(it, known.toSet()) || known.any { key -> inventory.covered(key, setOf(it)) } }
            .sorted() shouldContainExactly emptyList()
    }

    @Test
    fun `binding discovery walks actual constructor list map and array shapes`() {
        val keys = inventory.leaves(BindingFixture::class.java, "datapipelines.fixture")
        keys.sorted() shouldContainExactly
            listOf(
                "datapipelines.fixture.children[].timeout-seconds",
                "datapipelines.fixture.labels[]",
                "datapipelines.fixture.named.*.timeout-seconds",
                "datapipelines.fixture.nested.timeout-seconds",
            )
        keys.filterNot { inventory.covered(it, setOf("datapipelines.fixture.labels")) }.size shouldBe 3
    }

    @Test
    fun `source trace points to files that still exist`() {
        val trace = doc.substringAfter("## 8.").substringBefore("## 9.")
        val paths = Regex("`(modules/[^`]+\\.(?:kt|yml|xml))`").findAll(trace).map { it.groupValues[1] }.toSet()
        paths.shouldNotBeEmpty()
        paths.filterNot { File(inventory.root, it).isFile }.sorted() shouldContainExactly emptyList()
    }

    @Test
    fun `launcher arguments and sample defaults stay documented`() {
        val launchDoc = doc.substringAfter("## 10.").substringBefore("## Appendix")
        val launcher = File(inventory.root, "app.sh").readText()
        val caseFlags = Regex("(?m)^\\s*(--[a-z|-]+)\\)").findAll(launcher).flatMap { it.groupValues[1].split('|') }.toSet()
        caseFlags.shouldNotBeEmpty()
        caseFlags.filterNot { launchDoc.contains("`$it`") || launchDoc.contains("`$it ") }.sorted() shouldContainExactly emptyList()
        val defaults = inventory.scalarDefaults(launchDoc)
        val sample =
            Regex("(?m)^(SAMPLE_[A-Z_]+)=(.*)$")
                .findAll(File(inventory.root, "deploy/env/defaults.env").readText())
                .associate { it.groupValues[1] to it.groupValues[2] }
        sample.keys.shouldNotBeEmpty()
        sample.forEach { (key, value) -> (key to defaults[key]) shouldBe (key to value) }
        listOf("APP_COMPOSE_PROJECT", "APP_HOST_PORT", "HEALTH_WAIT_SECONDS", "LOADER_WAIT_SECONDS").forEach { key ->
            launcher.contains("\${$key:-${defaults.getValue(key)}}") shouldBe true
        }
    }

    @Test
    fun `Pages launcher declarations agree with the operator rows under section 10 point 2`() {
        val keys = Regex("""DP_PAGES_[A-Z0-9_]+""")
        val section = doc.substringAfter("### 10.2 ").substringBefore("### 10.3 ")
        val rows = Regex("""(?m)^\| `(DP_PAGES_[A-Z0-9_]+)` \|""").findAll(section).map { it.groupValues[1] }.toList()
        val shared = listOf("DP_PAGES_ADMISSION_MODE", "DP_PAGES_FLEET_CAPABILITIES_FILE", "DP_PAGES_FLEET_CAPABILITIES_SHA256")
        val reader =
            listOf(
                "DP_PAGES_ENROLLMENT_COORDINATES",
                "DP_PAGES_ENROLLMENT_READER_MOUNT",
                "DP_PAGES_ENROLLMENT_READER_USER",
                "DP_PAGES_INSTALLATION_ID",
            )
        val launchers =
            mapOf(
                "app.sh" to
                    (
                        shared +
                            listOf(
                                "DP_PAGES_HANDOFF_SECRET_DIR",
                                "DP_PAGES_INGRESS_DIR",
                                "DP_PAGES_REDIS_ACL_FILE",
                                "DP_PAGES_RUNTIME_DIRECTORY",
                                "DP_PAGES_RUNTIME_WITNESS",
                                "DP_PAGES_STORE_JVM_TMPDIR",
                            )
                    ).sorted(),
                "deploy/compose.yml" to (shared + reader).sorted(),
                "deploy/helm/datapipelines/templates/deployment.yaml" to
                    (
                        shared +
                            listOf(
                                "DP_PAGES_HANDOFF_PASSWORD_FILE",
                                "DP_PAGES_INGRESS_FILE",
                                "DP_PAGES_POD_IP",
                                "DP_PAGES_PREVIEW_RECOVERY_FILE",
                            )
                    ).sorted(),
            )
        val allNames =
            launchers.values
                .flatten()
                .distinct()
                .sorted()
        rows.sorted() shouldContainExactly allNames
        for ((file, expected) in launchers) {
            val text = File(inventory.root, file).readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
            keys
                .findAll(text)
                .map { it.value }
                .distinct()
                .sorted()
                .toList() shouldContainExactly expected
        }
    }

    @Test
    fun `inventory detects a missing row and changed defaults and environment mappings`() {
        val shipped = inventory.yaml("datapipelines:\n  probe: \${PROBE:10}")
        val changedDefault = inventory.yaml("datapipelines:\n  probe: \${PROBE:11}")
        val changedEnv = inventory.yaml("datapipelines:\n  probe: \${OTHER:10}")
        (shipped == changedDefault) shouldBe false
        (shipped == changedEnv) shouldBe false
        inventory.covered("datapipelines.probe", inventory.rows("Mention `datapipelines.probe` in prose.")) shouldBe false
        inventory.covered("datapipelines.probe", inventory.rows("| `datapipelines.probe` | `10` | Purpose |")) shouldBe true
        inventory.covered("datapipelines.providers[2].name", setOf("datapipelines.providers[].name")) shouldBe true
        inventory.covered("datapipelines.timeouts.lake", setOf("datapipelines.timeouts.<dialect>")) shouldBe true
        inventory.covered("datapipelines.timeouts.lake.extra", setOf("datapipelines.timeouts.<dialect>")) shouldBe false
    }

    @Test
    fun omittedBoundIdIsRejected() {
        val bound = "datapipelines.redis.command-timeout"
        val documented = inventory.rows(doc.substringBefore("## 4."))
        missingFrom(documented) shouldContainExactly emptyList()
        missingFrom(documented - bound) shouldContainExactly listOf(bound)
        val catalog =
            SettingsCatalogProbe
                .settings(
                    SettingsCatalogProbe.load(SettingsCatalogProbe.packaged().first, listOf(activityKey)),
                ).map {
                    it.key
                }.toSet()
        missingFrom(catalog - bound) shouldContainExactly listOf(bound)
    }

    @Test
    fun packagedCatalogAndReferenceMatchSourceInventory() {
        val (bytes, entries) = SettingsCatalogProbe.packaged()
        entries shouldBe 1
        bytes.contentEquals(File(inventory.root, SettingsCatalogProbe.RESOURCE).readBytes()) shouldBe true
        shouldThrow<RuntimeException> { SettingsCatalogProbe.load(bytes) }.message.orEmpty() shouldContain "MISSING_ADAPTER $activityKey"
        val catalog = SettingsCatalogProbe.load(bytes, listOf(activityKey))
        SettingsCatalogProbe.settings(catalog).filter { it.editable }.map { it.key } shouldContainExactly listOf(activityKey)
        val keys = SettingsCatalogProbe.settings(catalog).map { it.key }.toSet()

        keys.sorted() shouldContainExactly inventory.rows(doc.substringBefore("## 4.")).sorted()
        missingFrom(keys) shouldContainExactly emptyList()
        orphansOf(keys) shouldContainExactly emptyList()
        orphansOf(keys + "datapipelines.redis.orphan" + "spring.datasource.orphan") shouldContainExactly
            listOf("datapipelines.redis.orphan", "spring.datasource.orphan")

        val rendered = SettingsCatalogProbe.render(catalog, doc)
        rendered.lines().zip(doc.lines()).firstOrNull { (fresh, committed) -> fresh != committed } shouldBe null
        (rendered == doc) shouldBe true
    }

    /** #1363: a build whose database owns the setting reads no deployment text for it, and the reference stays the same. */
    @Test
    fun `the activity window keeps its leaf and its row whether the deployment or the database owns it`() {
        val key = "datapipelines.ui.actively-developed-days"
        val environment = MockEnvironment().withProperty(key, "malformed")

        val raw = listOf(false, true).map { ConfigValidator.snapshotFrom(environment, activityManaged = it).uiActivelyDevelopedDays }

        raw shouldContainExactly listOf("malformed", null)
        inventory
            .bindings()
            .values
            .flatten()
            .filter { it == key } shouldContainExactly emptyList()
        listOf(key).filterNot { it in inventory.directKeys() } shouldContainExactly emptyList()
        missingFrom(inventory.rows(doc.substringBefore("## 4.")) - key) shouldContainExactly listOf(key)
        shippedByPattern()[key] shouldBe listOf("\${DATAPIPELINES_UI_ACTIVELY_DEVELOPED_DAYS:14}")
    }

    @Test
    fun sharedFixtureLoadsFromAppClasspath() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/catalog-types.yml")).use { it.readBytes() }
        val editable = "datapipelines.fixture.window-days"
        val settings = SettingsCatalogProbe.settings(SettingsCatalogProbe.load(bytes, listOf(editable))).associateBy { it.key }
        settings.values.filter { it.editable }.map { it.key } shouldContainExactly listOf(editable)
        settings.getValue(editable).default.toString() shouldBe """{"kind":"literal","value":14}"""
        settings.getValue("datapipelines.fixture.enabled").default.toString() shouldBe """{"kind":"literal","value":false}"""
        settings.getValue("datapipelines.fixture.stance").default["kind"].textValue() shouldBe "profile"
        shouldThrow<RuntimeException> { SettingsCatalogProbe.load(bytes) }.message.orEmpty() shouldContain "MISSING_ADAPTER $editable"
    }

    @Test
    fun `catalog aliases are exactly the environment names the shipped configuration reads`() {
        val shipped = shippedByPattern()
        val settings = SettingsCatalogProbe.settings(SettingsCatalogProbe.load(SettingsCatalogProbe.packaged().first, listOf(activityKey)))
        settings.map { it.key }.shouldNotBeEmpty()
        settings.forEach { setting ->
            val names = shipped[setting.key].orEmpty().mapNotNull { ENV_NAME.find(it)?.groupValues?.get(1) }.distinct()
            val direct = names.filterNot { (setting.key to it) == PROFILE_USE_OF_POSTURE }
            val expected = UNSHIPPED_ALIASES[setting.key] ?: direct
            (setting.key to setting.aliases) shouldBe (setting.key to expected)
        }
        val posture = settings.filter { PROFILE_USE_OF_POSTURE.second in it.aliases }
        posture.map { it.key } shouldContainExactly listOf("datapipelines.posture")
        shipped.getValue(PROFILE_USE_OF_POSTURE.first) shouldContainExactly
            listOf("\${${PROFILE_USE_OF_POSTURE.second}:\${datapipelines.posture:}}")
    }

    @Test
    fun `typed catalog defaults agree with the shipped fallback values and posture files`() {
        val shipped = shippedByPattern()
        val settings = SettingsCatalogProbe.settings(SettingsCatalogProbe.load(SettingsCatalogProbe.packaged().first, listOf(activityKey)))
        // The provider entries that ship are two examples. A provider's own defaults are its binding's, checked in auth.
        val compared = settings.filter { it.key in shipped && !it.key.startsWith("datapipelines.auth.oidc.providers[]") }
        compared.size shouldBeGreaterThan compared.count { it.default["kind"].textValue() != "literal" }
        val hardened = inventory.yaml(File(resourceDir, "application-hardened.yml").readText())
        compared.forEach { setting ->
            val fallback = fallback(shipped.getValue(setting.key).first())
            val problem = defaultProblem(setting, setting.default, fallback)
            (setting.key to problem) shouldBe (setting.key to null)
        }
        val profiled = settings.filter { it.default["kind"].textValue() == "profile" }
        profiled.map { it.key }.sorted() shouldContainExactly hardened.keys.sorted()
        profiled.forEach {
            val typed = it.default["profiles"]["hardened"]["value"].asText()
            (it.key to typed) shouldBe (it.key to fallback(hardened.getValue(it.key)))
        }
    }

    /** Every shipped leaf, compiled binding and direct read that [keys] does not cover. */
    private fun missingFrom(keys: Set<String>): List<String> {
        val inputs = declared()
        inputs.shouldNotBeEmpty()
        return inputs.filterNot { inventory.covered(it, keys) || it in REMOVED }.sorted()
    }

    /** Every key of [keys] that no shipped leaf, compiled binding or direct read declares. A pattern stands for its members. */
    private fun orphansOf(keys: Set<String>): List<String> {
        val inputs = declared()
        return keys.filterNot { key -> inventory.covered(key, inputs) || inputs.any { inventory.covered(it, setOf(key)) } }.sorted()
    }

    private fun declared(): Set<String> =
        inventory.yaml(File(resourceDir, "application.yml").readText()).keys +
            inventory.bindings().values.flatten() + inventory.directKeys()

    /** The shipped raw values of each key, with list positions written as `[]`. */
    private fun shippedByPattern(): Map<String, List<String>> =
        inventory
            .yaml(File(resourceDir, "application.yml").readText())
            .entries
            .groupBy({ it.key.replace(Regex("\\[\\d+]"), "[]") }, { it.value })

    private fun fallback(raw: String): String = Regex("""^\$\{[^:}]+(?::(.*))?}$""").matchEntire(raw)?.groupValues?.get(1) ?: raw

    /** What is wrong with a typed [default] whose shipped fallback is [fallback], or null. */
    private fun defaultProblem(
        setting: SettingsCatalogProbe.Setting,
        default: JsonNode,
        fallback: String,
    ): String? {
        val agrees =
            when (default["kind"].textValue()) {
                "literal" -> default["value"].let { if (it.isBigDecimal) it.decimalValue().toPlainString() else it.asText() } == fallback
                "required", "absent" -> fallback.isEmpty()
                "derived" -> fallback.isEmpty() || fallback.startsWith("\${") || setting.key == DEMO_KEY
                "profile" -> defaultProblem(setting, default["profiles"]["default"], fallback) == null
                else -> false
            }
        return "$default does not agree with `$fallback`".takeUnless { agrees }
    }

    private data class BindingFixture(
        val nested: NestedFixture,
        val children: List<NestedFixture>,
        val named: Map<String, NestedFixture>,
        val labels: Array<String>,
    )

    private data class NestedFixture(
        val timeoutSeconds: Int,
    )

    private companion object {
        val ENV_NAME = Regex("""^\$\{([A-Z][A-Z0-9_]*)[:}]""")

        /** Removed settings, documented as refusals and never as rows. */
        val REMOVED = setOf("datapipelines.workspaces.provisioning-mode", "datapipelines.workspaces.open-join")

        /** The one placeholder that is a derived use of another setting's environment name, not an alias of its own. */
        val PROFILE_USE_OF_POSTURE = "spring.profiles.active" to "DATAPIPELINES_POSTURE"

        /** Environment names Spring binds by its naming rule, for settings that application.yml does not list by that name. */
        val UNSHIPPED_ALIASES =
            mapOf(
                "datapipelines.executor.node-query-timeout-seconds-by-dialect.<dialect>" to
                    listOf("DATAPIPELINES_EXECUTOR_NODE_QUERY_TIMEOUT_SECONDS_BY_DIALECT_LAKE"),
                "datapipelines.deployment.name" to listOf("DATAPIPELINES_DEPLOYMENT_NAME"),
                "datapipelines.db.encryption-key-current" to listOf("DATAPIPELINES_DB_ENCRYPTION_KEY_CURRENT"),
            )

        /** Its shipped value is public, and the catalog describes it in words instead of repeating it as a typed default. */
        const val DEMO_KEY = "datapipelines.bootstrap.demo-api-key"
    }
}
