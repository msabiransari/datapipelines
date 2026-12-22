package co.datapipelines.lake

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.fail
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.io.FileSystemResource
import org.springframework.util.unit.DataSize
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.time.Duration

/**
 * The `datapipelines.lake.*` keys (configuration.md §3.36), pinned in the three places they have to agree — the
 * doc (the authority), `application.yml` (the shipped defaults) and [LakeProperties] (the binding) — the
 * `SchedulerConfigKeysSpecDriftTest` shape. The defaults are compared property by property by binding an isolated
 * empty source alongside the bundled YAML placeholder defaults through Spring's [Binder], validating non-String
 * raw fallbacks before binding and checking the four credential keys with boolean emptiness assertions only.
 */
class LakeConfigKeysSpecDriftTest {
    private val shipped: Map<String, Any?> by lazy { load("modules/app/src/main/resources/application.yml") }

    @Test
    fun `configuration_md, application_yml and LakeProperties name exactly the same keys`() {
        val documented =
            KEY_REGEX
                .findAll(LakeTestDb.repoFile("docs/configuration.md").readText())
                .map { it.value }
                .distinct()
                .sorted()
                .toList()
        val inYaml = shipped.keys.filter { it.startsWith("$PREFIX.") }.sorted()
        val bound = keysOf(LakeProperties::class.java, PREFIX).sorted()

        documented shouldContainExactly EXPECTED
        inYaml shouldContainExactly EXPECTED
        bound shouldContainExactly EXPECTED
    }

    @Test
    fun `the shipped defaults bind to exactly the binding's defaults`() {
        val inYaml = shipped.keys.filter { it.startsWith("$PREFIX.") }.sorted()
        inYaml shouldContainExactly EXPECTED

        val defaults = EXPECTED.associateWith { defaultOf(it) }
        val bindingDefaults = bind(emptyMap())
        val defaultLeaves = leavesOf(bindingDefaults)
        defaultLeaves.map { it.key }.sorted() shouldContainExactly EXPECTED
        assertNonStringFallbacksPresent(defaultLeaves, defaults)

        val yamlBound = bind(defaults)
        compareBindings(defaultLeaves, leavesOf(yamlBound), defaults)
    }

    @Test
    fun `every key reads its own DATAPIPELINES_LAKE environment variable`() {
        val variables = EXPECTED.map { key -> extractEnvVar(key, shipped[key]?.toString()) }
        variables.filterNot { it.startsWith("DATAPIPELINES_LAKE_") } shouldContainExactly emptyList()
        variables.distinct().size shouldBe EXPECTED.size
    }

    @Test
    fun `typed leaf comparison honors numeric decimal, duration and size equality and rejects drift by key`() {
        assertLeafEquals("$PREFIX.admission.memory-headroom", BigDecimal("0.10"), BigDecimal("0.1"))
        assertLeafEquals("$PREFIX.admission.job-timeout", Duration.ofHours(2), Duration.ofMinutes(120))
        assertLeafEquals("$PREFIX.maintenance.compaction-bytes-per-second", DataSize.ofMegabytes(2), DataSize.ofKilobytes(2048))
        assertLeafEquals("$PREFIX.enabled", false, false)
        assertNonStringFallbacksPresent(
            listOf(Leaf("$PREFIX.storage.bucket", String::class.java, "")),
            mapOf("$PREFIX.storage.bucket" to ""),
        )

        val decimalDrift =
            shouldThrow<AssertionError> {
                assertLeafEquals("$PREFIX.admission.memory-headroom", BigDecimal("0.10"), BigDecimal("0.20"))
            }
        decimalDrift.message.orEmpty() shouldContain "$PREFIX.admission.memory-headroom"

        val durationDrift =
            shouldThrow<AssertionError> {
                assertLeafEquals("$PREFIX.admission.job-timeout", Duration.ofHours(2), Duration.ofHours(1))
            }
        durationDrift.message.orEmpty() shouldContain "$PREFIX.admission.job-timeout"

        val sizeDrift =
            shouldThrow<AssertionError> {
                assertLeafEquals("$PREFIX.maintenance.compaction-bytes-per-second", DataSize.ofMegabytes(2), DataSize.ofMegabytes(3))
            }
        sizeDrift.message.orEmpty() shouldContain "$PREFIX.maintenance.compaction-bytes-per-second"

        val boolDrift = shouldThrow<AssertionError> { assertLeafEquals("$PREFIX.enabled", false, true) }
        boolDrift.message.orEmpty() shouldContain "$PREFIX.enabled"

        val rateKey = "$PREFIX.maintenance.compaction-bytes-per-second"
        val rateLeaf = listOf(Leaf(rateKey, DataSize::class.java, DataSize.ofMegabytes(2)))
        listOf(emptyMap(), mapOf(rateKey to ""), mapOf(rateKey to "   ")).forEach { rawMap ->
            val blankFailure = shouldThrow<AssertionError> { assertNonStringFallbacksPresent(rateLeaf, rawMap) }
            blankFailure.message.orEmpty() shouldContain rateKey
        }

        val defaultLeaves = leavesOf(bind(emptyMap()))
        val missingLeaf = defaultLeaves.drop(1)
        val extraLeaf = defaultLeaves + Leaf("$PREFIX.extra", String::class.java, "")
        val emptyDefaults = EXPECTED.associateWith { "" }
        shouldThrow<AssertionError> { compareBindings(defaultLeaves, missingLeaf, emptyDefaults) }
        shouldThrow<AssertionError> { compareBindings(defaultLeaves, extraLeaf, emptyDefaults) }
    }

    @Test
    fun `credential and placeholder failures report only the key and never raw text`() {
        val key = "$PREFIX.storage.access-key"
        val probe = "disposable-probe-value-1017"

        listOf(
            shouldThrow<AssertionError> { assertEmptyCredential(key, probe, "", "") },
            shouldThrow<AssertionError> { assertEmptyCredential(key, "", probe, "") },
            shouldThrow<AssertionError> { assertEmptyCredential(key, "", "", probe) },
            shouldThrow<IllegalStateException> { extractDefault(key, probe) },
            shouldThrow<IllegalStateException> { extractEnvVar(key, probe) },
        ).forEach { failure ->
            val message = failure.message.orEmpty()
            message shouldContain key
            message shouldNotContain probe
        }
    }

    private fun bind(properties: Map<String, String>): LakeProperties =
        Binder(MapConfigurationPropertySource(properties)).bindOrCreate(PREFIX, LakeProperties::class.java)

    private fun assertNonStringFallbacksPresent(
        leaves: List<Leaf>,
        defaults: Map<String, String>,
    ) {
        leaves.forEach { leaf ->
            if (leaf.type != String::class.java) {
                val raw = defaults[leaf.key]
                withClue("${leaf.key} must declare a non-blank YAML fallback for ${leaf.type.simpleName}") {
                    (!raw.isNullOrBlank()) shouldBe true
                }
            }
        }
    }

    private fun compareBindings(
        defaultLeaves: List<Leaf>,
        yamlLeaves: List<Leaf>,
        defaults: Map<String, String>,
    ) {
        defaultLeaves.map { it.key }.sorted() shouldContainExactly EXPECTED
        yamlLeaves.map { it.key }.sorted() shouldContainExactly EXPECTED
        val defaultByKey = defaultLeaves.associateBy { it.key }
        val yamlByKey = yamlLeaves.associateBy { it.key }
        val visited = linkedSetOf<String>()
        EXPECTED.forEach { key ->
            withClue("each expected leaf must be visited once: $key") { visited.add(key) shouldBe true }
            val expectedLeaf = defaultByKey.getValue(key)
            val actualLeaf = yamlByKey.getValue(key)
            withClue("$key declared type mismatch") { actualLeaf.type shouldBe expectedLeaf.type }
            if (key in CREDENTIALS) {
                assertEmptyCredential(key, defaults[key], expectedLeaf.value, actualLeaf.value)
            } else {
                assertLeafEquals(key, expectedLeaf.value, actualLeaf.value)
            }
        }
        visited.sorted() shouldContainExactly EXPECTED
        CREDENTIALS.forEach { key -> withClue("$key must be verified") { (key in visited) shouldBe true } }
    }

    private fun assertEmptyCredential(
        key: String,
        rawFallback: String?,
        bindingDefault: Any?,
        yamlBound: Any?,
    ) {
        assertAll(
            {
                withClue("$key raw YAML fallback must be empty") {
                    (rawFallback != null && rawFallback.isEmpty()) shouldBe true
                }
            },
            {
                withClue("$key binding default must be empty") {
                    (bindingDefault is String && bindingDefault.isEmpty()) shouldBe true
                }
            },
            {
                withClue("$key bound YAML leaf must be empty") {
                    (yamlBound is String && yamlBound.isEmpty()) shouldBe true
                }
            },
        )
    }

    private fun assertLeafEquals(
        key: String,
        expected: Any?,
        actual: Any?,
    ) {
        when (expected) {
            is BigDecimal -> {
                withClue("$key: YAML default $actual != binding default $expected") {
                    (actual is BigDecimal && actual.compareTo(expected) == 0) shouldBe true
                }
            }

            is Duration -> {
                withClue(key) { actual shouldBe expected }
            }

            is DataSize -> {
                withClue(key) { actual shouldBe expected }
            }

            is Boolean, is Int, is Long, is String -> {
                withClue(key) { actual shouldBe expected }
            }

            else -> {
                fail("$key has unsupported leaf value type ${expected?.javaClass?.name}")
            }
        }
    }

    /** The binding's keys: each constructor-bound field, kebab-cased, recursing into LakeProperties' own nested classes. */
    private fun keysOf(
        type: Class<*>,
        prefix: String,
    ): List<String> =
        nonStaticFields(type).flatMap { field ->
            val key = "$prefix.${kebab(field.name)}"
            if (isNestedBinding(field.type)) {
                val nested = keysOf(field.type, key)
                check(nested.isNotEmpty()) { "$key nested binding has no fields" }
                nested
            } else {
                check(field.type in SUPPORTED_LEAF_TYPES) { "$key has unsupported binding type ${field.type.name}" }
                listOf(key)
            }
        }

    private fun leavesOf(
        instance: Any,
        type: Class<*> = instance.javaClass,
        prefix: String = PREFIX,
    ): List<Leaf> =
        nonStaticFields(type).flatMap { field ->
            val key = "$prefix.${kebab(field.name)}"
            field.isAccessible = true
            val value = field.get(instance)
            if (isNestedBinding(field.type)) {
                val nestedInstance = checkNotNull(value) { "$key nested binding object is null" }
                val nested = leavesOf(nestedInstance, field.type, key)
                check(nested.isNotEmpty()) { "$key nested binding has no fields" }
                nested
            } else {
                check(field.type in SUPPORTED_LEAF_TYPES) { "$key has unsupported binding type ${field.type.name}" }
                listOf(Leaf(key, field.type, value))
            }
        }

    private fun nonStaticFields(type: Class<*>): List<Field> = type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }

    private fun isNestedBinding(type: Class<*>): Boolean =
        generateSequence(type.declaringClass) { it.declaringClass }.any { it == LakeProperties::class.java }

    private fun defaultOf(key: String): String = extractDefault(key, shipped[key]?.toString())

    private fun extractDefault(
        key: String,
        raw: String?,
    ): String {
        val text = checkNotNull(raw) { "application.yml has no $key" }
        return checkNotNull(PLACEHOLDER.find(text)) { "$key is not a placeholder with a default" }.groupValues[2]
    }

    private fun extractEnvVar(
        key: String,
        raw: String?,
    ): String {
        val text = checkNotNull(raw) { "application.yml has no $key" }
        return checkNotNull(PLACEHOLDER.find(text)) { "$key is not a placeholder" }.groupValues[1]
    }

    private fun load(relative: String): Map<String, Any?> =
        YamlPropertySourceLoader()
            .load(relative, FileSystemResource(LakeTestDb.repoFile(relative)))
            .filterIsInstance<EnumerablePropertySource<*>>()
            .flatMap { source -> source.propertyNames.map { name -> name to source.getProperty(name) } }
            .toMap()

    private fun kebab(camel: String): String = camel.replace(UPPER) { "-" + it.value.lowercase() }

    private data class Leaf(
        val key: String,
        val type: Class<*>,
        val value: Any?,
    )

    private companion object {
        const val PREFIX = LakeProperties.PREFIX
        val KEY_REGEX = Regex("""datapipelines\.lake\.[a-z0-9-]+(?:\.[a-z0-9-]+)*""")

        /** `${VAR:default}` — the default may itself contain `:` (`02:00-05:00`), so it runs to the closing brace. */
        val PLACEHOLDER = Regex("""^\$\{([A-Z0-9_]+):(.*)}$""")
        val UPPER = Regex("[A-Z]")

        val SUPPORTED_LEAF_TYPES: Set<Class<*>> =
            setOf(
                Boolean::class.java,
                Boolean::class.javaObjectType,
                Int::class.java,
                Int::class.javaObjectType,
                Long::class.java,
                Long::class.javaObjectType,
                String::class.java,
                Duration::class.java,
                DataSize::class.java,
                BigDecimal::class.java,
            )

        val CREDENTIALS =
            listOf(
                "$PREFIX.storage.access-key",
                "$PREFIX.storage.secret-key",
                "$PREFIX.storage.reader-access-key",
                "$PREFIX.storage.reader-secret-key",
            )

        /** Written out — the oracle is never the code under test. */
        val EXPECTED =
            listOf(
                "$PREFIX.admission.job-timeout",
                "$PREFIX.admission.lease-wait-seconds",
                "$PREFIX.admission.max-concurrent-ingestions",
                "$PREFIX.admission.max-concurrent-maintenance",
                "$PREFIX.admission.max-delivery-bytes",
                "$PREFIX.admission.max-open-partitions-per-append",
                "$PREFIX.admission.memory-headroom",
                "$PREFIX.admission.process-reserve",
                "$PREFIX.admission.scratch-bytes",
                "$PREFIX.admission.staging-expansion-factor",
                "$PREFIX.admission.staging-memory-limit",
                "$PREFIX.catalog.lock-timeout-seconds",
                "$PREFIX.catalog.statement-timeout-seconds",
                "$PREFIX.enabled",
                "$PREFIX.maintenance.compaction-bytes-per-second",
                "$PREFIX.maintenance.compaction-scratch-factor",
                "$PREFIX.maintenance.max-bytes-rewritten-per-run",
                "$PREFIX.maintenance.plan-interval",
                "$PREFIX.maintenance.plan-max-abandoned-reads",
                "$PREFIX.maintenance.plan-page-size",
                "$PREFIX.maintenance.plan-table-timeout",
                "$PREFIX.maintenance.window",
                "$PREFIX.mode",
                "$PREFIX.name",
                "$PREFIX.reads.egress-max-age-seconds",
                "$PREFIX.reads.egress-proxy",
                "$PREFIX.reads.freshness-tick-seconds",
                "$PREFIX.reads.max-generation-age-seconds",
                "$PREFIX.reads.max-retired-generations",
                "$PREFIX.reads.memory-limit",
                "$PREFIX.retention.orphan-grace-hours",
                "$PREFIX.retention.protection-days",
                "$PREFIX.storage.access-key",
                "$PREFIX.storage.bucket",
                "$PREFIX.storage.endpoint",
                "$PREFIX.storage.kind",
                "$PREFIX.storage.landing-prefix",
                "$PREFIX.storage.path-style",
                "$PREFIX.storage.prefix",
                "$PREFIX.storage.reader-access-key",
                "$PREFIX.storage.reader-secret-key",
                "$PREFIX.storage.region",
                "$PREFIX.storage.secret-key",
            )
    }
}
