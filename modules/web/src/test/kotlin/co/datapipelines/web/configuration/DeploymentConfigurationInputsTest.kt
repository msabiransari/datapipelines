package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationInputKind.ENVIRONMENT
import co.datapipelines.application.configuration.ConfigurationInputKind.UNKNOWN
import co.datapipelines.application.configuration.ConfigurationInputReading
import co.datapipelines.application.configuration.ResolvedConfigurationInput
import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingDefinition
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingType
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.SettingsCatalogLoader
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.support.SystemEnvironmentPropertySourceEnvironmentPostProcessor
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
import org.springframework.core.env.StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

class DeploymentConfigurationInputsTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @TestFactory
    fun resolvedEntries(): List<DynamicTest> =
        deploymentInputCases().flatMap { case ->
            val sourceKinds = if (case.plainAndBootEnvironment) listOf("plain", "boot") else listOf("boot")
            sourceKinds.map { sourceKind ->
                dynamicTest("${case.name} ($sourceKind environment)") {
                    val environment = environment(case, bootOrigin = sourceKind == "boot")
                    case.escapeCharacter?.let(environment::setEscapeCharacter)
                    assertResolved(case, environment, binderText(environment, case.key))
                }
            }
        }

    @Test
    fun `M6 unresolved name refuses with a value free exception`() {
        val file = "$MODE_KEY: '\${DP_TEST_UNSET_1360}'"
        val environment = environment(DeploymentInputCase("unresolved", ExpectedDeploymentInput("", UNKNOWN), file, key = MODE_KEY))
        binderText(environment, MODE_KEY) shouldBe "\${DP_TEST_UNSET_1360}"

        val failure = shouldThrow<IllegalArgumentException> { inputs(environment, MODE_KEY, listOf(MODE_ALIAS)).read() }

        failure.message shouldBe "invalid_deployment_placeholder"
        failure.message.orEmpty() shouldNotContain "DP_TEST_UNSET_1360"
        failure.cause shouldBe null
        val reading = readOne(environment, MODE_KEY, listOf(MODE_ALIAS))
        reading shouldBe ConfigurationInputReading.Failed("invalid_deployment_input")
        reading.toString() shouldNotContain "DP_TEST_UNSET_1360"
    }

    @Test
    fun `one setting that does not convert fails without its text`() {
        val file = "$WINDOW_KEY: canary-not-a-number"
        val environment = environment(DeploymentInputCase("text", ExpectedDeploymentInput("", UNKNOWN), file))
        readOne(environment, WINDOW_KEY, emptyList()) shouldBe ConfigurationInputReading.Failed("invalid_deployment_input")
    }

    @Test
    fun `a setting outside the database or a secret one is never looked up`() {
        val environment = environment(DeploymentInputCase("supplied", ExpectedDeploymentInput("21", UNKNOWN), "$WINDOW_KEY: 21"))
        val inputs = inputs(environment, WINDOW_KEY, emptyList())
        val definition = definition(WINDOW_KEY, emptyList())
        val source = LookupRecorder()
        environment.propertySources.addFirst(source)
        inputs.read(definition.copy(change = definition.change.copy(owner = SettingOwner.DEPLOYMENT))) shouldBe
            ConfigurationInputReading.Absent
        val secret = definition.copy(key = "datapipelines.fixture.password", shape = definition.shape.copy(type = SettingType.STRING))
        secret.secret shouldBe true
        inputs.read(secret) shouldBe ConfigurationInputReading.Absent
        source.names shouldBe emptyList<String>()
        (inputs.read(definition) as ConfigurationInputReading.Resolved).input.value?.intValue() shouldBe 21
        source.names shouldContain WINDOW_KEY
    }

    @Test
    fun `M23 nested names are read exactly as often as Binder reads them`() {
        val case =
            DeploymentInputCase(
                "changing names",
                ExpectedDeploymentInput("21", ENVIRONMENT, "DP_WINDOW_AB"),
                "$WINDOW_KEY: '\${DP_WINDOW_\${PICK}\${PICK}}'",
                variables = mapOf("DP_WINDOW_AB" to "21"),
                aliases = listOf("DP_WINDOW_AB"),
            )
        assertReadParity(case, "PICK", listOf("A", "B"))
    }

    @Test
    fun `M24 relayed answers are read exactly as often as Binder reads them`() {
        val case =
            DeploymentInputCase(
                "changing values",
                ExpectedDeploymentInput("12", UNKNOWN),
                "$MODE_KEY: '\${fixture.pick}\${fixture.pick}'",
                key = MODE_KEY,
            )
        assertReadParity(case, "fixture.pick", listOf("1", "2"))
    }

    @Test
    fun `M25 alias checks the exact held name without listing or reading properties`() {
        val variables = mapOf(WINDOW_ALIAS to "21", WINDOW_ENV to "30")
        val source = CountingEnvironment(variables)
        val declared = listOf(WINDOW_ALIAS)
        approvedEnvironmentAlias(source, WINDOW_ALIAS, declared) shouldBe WINDOW_ALIAS
        approvedEnvironmentAlias(source, "Dp_Test.Window", declared) shouldBe null
        approvedEnvironmentAlias(source, WINDOW_ENV, declared) shouldBe null
        approvedEnvironmentAlias(MapPropertySource("map", variables), WINDOW_ALIAS, declared) shouldBe null
        source.nameLists shouldBe 0
        source.reads shouldBe 0
        source.containsChecks shouldBe 0

        val bootEnvironment = StandardEnvironment()
        bootEnvironment.propertySources.replace(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, source)
        SystemEnvironmentPropertySourceEnvironmentPostProcessor().postProcessEnvironment(bootEnvironment, SpringApplication())
        val bootSource = requireNotNull(bootEnvironment.propertySources[SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME])
        (bootSource === source) shouldBe false
        approvedEnvironmentAlias(bootSource, WINDOW_ALIAS, declared) shouldBe WINDOW_ALIAS
        approvedEnvironmentAlias(bootSource, "dp_test_window", declared) shouldBe null
    }

    @Test
    fun `missing and unwired deployment inputs are omitted`() {
        val empty = DeploymentInputCase("absent", ExpectedDeploymentInput("", UNKNOWN), file = "")
        val unwired = empty.copy(variables = mapOf(WINDOW_ALIAS to "21"))
        for (case in listOf(empty, unwired)) {
            val environment = environment(case)
            Binder.get(environment).bind(WINDOW_KEY, String::class.java).isBound shouldBe false
            inputs(environment, WINDOW_KEY, listOf(WINDOW_ALIAS)).read().find(WINDOW_KEY) shouldBe null
            readOne(environment, WINDOW_KEY, listOf(WINDOW_ALIAS)) shouldBe ConfigurationInputReading.Absent
        }
    }

    private fun assertReadParity(
        case: DeploymentInputCase,
        name: String,
        answers: List<String>,
    ) {
        val binderEnvironment = environment(case)
        val binderSource = ChangingSource(name, answers)
        binderEnvironment.propertySources.addLast(binderSource)
        val binderValue = binderText(binderEnvironment, case.key)

        binderSource.reads shouldBe 2
        for (resolve in listOf(::readAll, ::readSingle)) {
            val supplierEnvironment = environment(case)
            val supplierSource = ChangingSource(name, answers)
            supplierEnvironment.propertySources.addLast(supplierSource)
            assertInput(case, resolve(supplierEnvironment, case), binderValue)
            supplierSource.reads shouldBe binderSource.reads
        }
    }

    private fun assertResolved(
        case: DeploymentInputCase,
        environment: StandardEnvironment,
        binderValue: String,
    ) {
        for (resolve in listOf(::readAll, ::readSingle)) assertInput(case, resolve(environment, case), binderValue)
    }

    private fun readAll(
        environment: StandardEnvironment,
        case: DeploymentInputCase,
    ): ResolvedConfigurationInput =
        requireNotNull(inputs(environment, case.key, case.aliases).read().find(case.key)) { "The supplier omitted ${case.key}" }

    private fun readSingle(
        environment: StandardEnvironment,
        case: DeploymentInputCase,
    ): ResolvedConfigurationInput = (readOne(environment, case.key, case.aliases) as ConfigurationInputReading.Resolved).input

    private fun readOne(
        environment: StandardEnvironment,
        key: String,
        aliases: List<String>,
    ): ConfigurationInputReading = inputs(environment, key, aliases).read(definition(key, aliases))

    private fun definition(
        key: String,
        aliases: List<String>,
    ): SettingDefinition = requireNotNull(catalog(key, aliases).find(key)).definition

    private fun assertInput(
        case: DeploymentInputCase,
        value: ResolvedConfigurationInput,
        binderValue: String,
    ) {
        value.value?.asText() shouldBe case.expected.text
        value.inputKind shouldBe case.expected.kind
        value.alias shouldBe case.expected.alias
        value.value?.asText() shouldBe binderValue
    }

    private fun environment(
        case: DeploymentInputCase,
        bootOrigin: Boolean = true,
    ): StandardEnvironment {
        val directory = Files.createTempDirectory(temporaryDirectory, "deployment-")
        if (case.file.isNotEmpty()) directory.resolve("application.yml").writeText(case.file)
        val variables = mutableMapOf<String, Any>()
        variables.putAll(case.variables)
        variables["SPRING_CONFIG_LOCATION"] = directory.toUri().toString()
        case.profile?.let {
            variables["SPRING_PROFILES_ACTIVE"] = "fixture"
            directory.resolve("application-fixture.yml").writeText(it)
        }
        val environment = StandardEnvironment()
        val sources = environment.propertySources
        sources.replace(SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, MapPropertySource(SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, case.properties))
        sources.replace(
            SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
        if (bootOrigin) {
            SystemEnvironmentPropertySourceEnvironmentPostProcessor().postProcessEnvironment(environment, SpringApplication())
        }
        ConfigDataEnvironmentPostProcessor.applyTo(environment)
        ConfigurationPropertySources.attach(environment)
        return environment
    }

    private fun binderText(
        environment: StandardEnvironment,
        key: String,
    ): String = Binder.get(environment).bind(key, String::class.java).get()

    private fun inputs(
        environment: StandardEnvironment,
        key: String,
        aliases: List<String>,
    ): DeploymentConfigurationInputs = DeploymentConfigurationInputs(environment, catalog(key, aliases))

    private fun catalog(
        key: String,
        aliases: List<String>,
    ): SettingsCatalog {
        val isMode = key == MODE_KEY
        val type = if (isMode) "string" else "integer"
        val example = if (isMode) "compact" else "21"
        val default = if (isMode) "standard" else "14"
        val constraints = if (isMode) "min_length: 1, max_length: 50" else "min: 1, max: 36500"
        val yaml =
            """
            settings:
              - key: $key
                version: 1
                policy: BOTH
                category: Fixture
                label: Test value
                description: The setting read during first import.
                example: $example
                example_help: An alternative deployment value.
                default: {kind: literal, value: $default}
                minimum_reader_version: 1
                aliases: [${aliases.joinToString()}]
                type: $type
                constraints: {$constraints}
                scope: installation
                owner: database
                change_via: configuration
                apply_mode: next_request
            """.trimIndent()
        val adapter =
            object : SettingAdapter<JsonNode> {
                override val settingId: String = key

                override fun validate(candidate: JsonNode): List<String> = emptyList()

                override fun snapshot(candidate: JsonNode): JsonNode = candidate

                override fun activate(snapshot: JsonNode) = Unit

                override fun readBack(): JsonNode? = null
            }
        return SettingsCatalogLoader(SettingsAdapterRegistry(listOf(adapter))).load(yaml.encodeToByteArray())
    }

    private class ChangingSource(
        private val requestedName: String,
        private val answers: List<String>,
    ) : PropertySource<List<String>>("changing", answers) {
        var reads: Int = 0
            private set

        override fun getProperty(name: String): String? {
            if (name != requestedName) return null
            val value = answers.getOrNull(reads) ?: "extra read"
            reads++
            return value
        }
    }

    private class LookupRecorder : PropertySource<Unit>("lookups", Unit) {
        val names = mutableListOf<String>()

        override fun getProperty(name: String): Any? {
            names += name
            return null
        }
    }

    private class CountingEnvironment(
        variables: Map<String, Any>,
    ) : SystemEnvironmentPropertySource(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables) {
        var nameLists: Int = 0
            private set
        var reads: Int = 0
            private set
        var containsChecks: Int = 0
            private set

        override fun getPropertyNames(): Array<String> {
            nameLists++
            return super.getPropertyNames()
        }

        override fun getProperty(name: String): Any? {
            reads++
            return super.getProperty(name)
        }

        override fun containsProperty(name: String): Boolean {
            containsChecks++
            return super.containsProperty(name)
        }
    }
}
