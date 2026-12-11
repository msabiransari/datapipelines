package co.datapipelines.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.SharedPostgres
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.web.config.OrgConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import kotlin.io.path.writeText

/**
 * #804 R2 — the DuckDB staging admission refused at a REAL application start with the lake DISABLED, by the
 * validator's catalogued §7 report and by nothing else. [StagingAdmissionStartupTest] pins the report's content
 * against a bare environment; this boots `DatapipelinesApplication` against the module's shared containers, where
 * `DomainConfiguration.stagingFactory` binds the same keys and constructs `DuckDbStagingProperties` — whose own
 * `require` refuses a sub-1-MiB memory limit, and whose binder refuses a factor past `Int.MAX_VALUE`. Whichever
 * bean runs first decides what the operator reads; the validator must win.
 *
 * "Refused by the report" is pinned three ways, so a boot that fails for another reason (Postgres, Redis, a bind,
 * an unrelated key) is red: the ROOT of the failure chain is the [IllegalStateException] thrown by
 * [ConfigValidator.validateOnStartup] whose message starts [REFUSED]; the report names each case's offending
 * properties; and no [IllegalArgumentException] or bind failure appears anywhere in the chain.
 *
 * The fourth case is the adversary the order guard exists for: a bean registered AHEAD of every other one that
 * pulls `stagingFactory` (as any of the web beans that inject a `StagingFactory` may). Registration order alone
 * would let the staging bean win there; the explicit link ([ConfigValidatorPrecedence]) must not.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StagingAdmissionBootTest {
    @Test
    fun `804 R2 - a staging memory limit below DuckDB's floor refuses a lake-less boot through the catalogued report`() {
        val report = refusal(STAGING_MEMORY_LIMIT to "512KB")
        report shouldContain "$STAGING_MEMORY_LIMIT (524288B) must be at least 1 MiB"
    }

    @Test
    fun `804 R2 - scratch below one reservation refuses a lake-less boot through the catalogued report, naming the bound`() {
        val report =
            refusal(
                STAGING_MEMORY_LIMIT to "1GB",
                STAGING_EXPANSION_FACTOR to "3",
                SCRATCH_BYTES to "2GB",
            )
        report shouldContain "$SCRATCH_BYTES (2147483648B) must be at least $STAGING_MEMORY_LIMIT × $STAGING_EXPANSION_FACTOR"
        report shouldContain "(1073741824B × 3 — one DuckDB staging reservation"
    }

    @Test
    fun `804 R2 - a factor past Int MAX_VALUE refuses a lake-less boot through the catalogued report, not the binder`() {
        val report = refusal(STAGING_EXPANSION_FACTOR to "2147483648")
        report shouldContain "$STAGING_EXPANSION_FACTOR must be a positive whole number no greater than 2147483647"
    }

    @Test
    fun `804 R2 - a bean registered first that pulls the staging factory still meets the catalogued report first`() {
        val report = refusal(STAGING_MEMORY_LIMIT to "512KB", initializers = listOf(EarlyStagingConsumer()))
        report shouldContain "$STAGING_MEMORY_LIMIT (524288B) must be at least 1 MiB"
    }

    @Test
    fun `an early org context consumer gets the aggregate report for bad locale currency and zone`() {
        val probe = OrgSettingsLogProbe()
        val report =
            try {
                refusal(
                    "datapipelines.org.locale" to "en-GB",
                    "datapipelines.org.currency.code" to "XAU",
                    "datapipelines.org.timezone" to "Mars/Olympus",
                    expectedKeys =
                        listOf(
                            "datapipelines.org.locale",
                            "datapipelines.org.currency.code",
                            "datapipelines.org.timezone",
                        ),
                    initializers = listOf(EarlyOrgConsumer(), probe),
                )
            } finally {
                probe.detach()
            }
        report shouldContain "en-US | ar-AE"
        probe.settingsLines().shouldBeEmpty()
    }

    @Test
    fun `the installation boots with direct organization YAML`(
        @TempDir directory: Path,
    ) {
        val yaml = directory.resolve("organization.yml")
        yaml.writeText(
            """
            datapipelines:
              org:
                locale: AR-ae
                timezone: Asia/Dubai
                currency:
                  code: AED
            """.trimIndent(),
        )
        val probe = OrgSettingsLogProbe()
        val args = baseArgs() + listOf("--datapipelines.lake.enabled=false", "--spring.config.additional-location=${yaml.toUri()}")
        try {
            SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .initializers(probe)
                .run(*args.toTypedArray())
                .use { context ->
                    val values = orgValues(context)
                    values["org_locale"] shouldBe "ar-AE"
                    values["org_timezone"] shouldBe "Asia/Dubai"
                    values["org_currency_code"] shouldBe "AED"
                    values["org_currency_name"] shouldBe "Dollar"
                    values["org_currency_symbol"] shouldBe "$"
                    context.environment.getProperty("datapipelines.org.locale") shouldBe "AR-ae"
                }
        } finally {
            probe.detach()
        }
        probe.settingsLines() shouldBe listOf("Organization settings: locale=ar-AE, timezone=Asia/Dubai, currency code=AED.")
    }

    @Test
    fun `the installation boots with defaults and logs unconfigured currency once`() {
        val probe = OrgSettingsLogProbe()
        val args = baseArgs() + "--datapipelines.lake.enabled=false"
        try {
            SpringApplicationBuilder(DatapipelinesApplication::class.java)
                .initializers(probe)
                .run(*args.toTypedArray())
                .use { context ->
                    val values = orgValues(context)
                    values["org_locale"] shouldBe "en-US"
                    values["org_timezone"] shouldBe "UTC"
                    values.containsKey("org_currency_code") shouldBe false
                }
        } finally {
            probe.detach()
        }
        probe.settingsLines() shouldBe listOf("Organization settings: locale=en-US, timezone=UTC, currency code=unconfigured.")
    }

    @Suppress("UNCHECKED_CAST")
    private fun orgValues(context: ConfigurableApplicationContext): Map<String, Any?> {
        val bean = context.getBean(ConfigValidatorPrecedence.ORG_CONTEXT)
        return bean.javaClass.getMethod("getValues").invoke(bean) as Map<String, Any?>
    }

    /**
     * Boots with [overrides] and the lake off; returns the report's text once the failure is proven to be the
     * validator's catalogued refusal and nothing else (see the class KDoc).
     */
    private fun refusal(
        vararg overrides: Pair<String, String>,
        expectedKeys: List<String> = listOf(overrides.last().first),
        initializers: List<ApplicationContextInitializer<ConfigurableApplicationContext>> = emptyList(),
    ): String {
        val args = baseArgs() + "--datapipelines.lake.enabled=false" + overrides.map { (key, value) -> "--$key=$value" }
        val failure =
            runCatching {
                SpringApplicationBuilder(DatapipelinesApplication::class.java)
                    .apply { if (initializers.isNotEmpty()) initializers(*initializers.toTypedArray()) }
                    .run(*args.toTypedArray())
                    .close()
            }.exceptionOrNull() ?: error("the application started with ${overrides.toList()}; the §7 report never refused it")

        val chain = generateSequence(failure) { it.cause }.toList()
        val root = chain.last()
        check(root is IllegalStateException && root.message.orEmpty().startsWith(REFUSED)) {
            "the boot failed, but its root cause is not the §7 report: $root"
        }
        check(root.stackTrace.first().let { it.className == ConfigValidator::class.java.name && it.methodName == "validateOnStartup" }) {
            "the report's prefix, thrown outside ConfigValidator.validateOnStartup: ${root.stackTrace.first()}"
        }
        chain.filterIsInstance<IllegalArgumentException>() shouldBe emptyList()
        chain.filter { it.javaClass.name.startsWith("org.springframework.boot.context.properties.bind.") } shouldBe emptyList()

        val report = root.message.orEmpty()
        val lines = report.lines().drop(1)
        lines.size shouldBe expectedKeys.size
        expectedKeys.forEach { key -> lines.count { key in it } shouldBe 1 }
        return report
    }

    private fun baseArgs(): List<String> =
        listOf(
            "--server.port=0",
            "--management.server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--datapipelines.redis.host=${SharedRedis.host}",
            "--datapipelines.redis.port=${SharedRedis.port}",
            "--datapipelines.redis.password=${SharedRedis.PASSWORD}",
            "--datapipelines.jwt.secret=$SECRET",
            "--datapipelines.db.encryption-key=$SECRET",
            "--datapipelines.auth.local.enabled=true",
        )

    /**
     * Registers, before the application's own sources are loaded, a singleton that `dependsOn` the staging factory —
     * so it is the first bean the factory instantiates, and it pulls `stagingFactory` ahead of everything the
     * component scan registers, `configValidator` included.
     */
    private class EarlyStagingConsumer : ApplicationContextInitializer<ConfigurableApplicationContext> {
        override fun initialize(applicationContext: ConfigurableApplicationContext) {
            val definition = RootBeanDefinition(Any::class.java).apply { setDependsOn(ConfigValidatorPrecedence.STAGING_FACTORY) }
            (applicationContext as GenericApplicationContext).registerBeanDefinition("earlyStagingConsumer", definition)
        }
    }

    private class EarlyOrgConsumer : ApplicationContextInitializer<ConfigurableApplicationContext> {
        override fun initialize(applicationContext: ConfigurableApplicationContext) {
            val definition = RootBeanDefinition(Any::class.java).apply { setDependsOn(ConfigValidatorPrecedence.ORG_CONTEXT) }
            (applicationContext as GenericApplicationContext).registerBeanDefinition("earlyOrgConsumer", definition)
        }
    }

    /** Captures [OrgConfiguration]'s startup settings line after Spring settles Logback. */
    private class OrgSettingsLogProbe : ApplicationContextInitializer<ConfigurableApplicationContext> {
        private val appender = SnapshotListAppender()
        private val logger = LoggerFactory.getLogger(OrgConfiguration::class.java) as Logger

        override fun initialize(applicationContext: ConfigurableApplicationContext) {
            logger.addAppender(appender)
            appender.start()
        }

        fun settingsLines(): List<String> =
            appender
                .events()
                .filter { it.level == Level.INFO }
                .map { it.formattedMessage }
                .filter { it.startsWith("Organization settings:") }

        fun detach() {
            logger.detachAppender(appender)
        }
    }

    private companion object {
        const val REFUSED = "Invalid configuration — startup refused"
        const val STAGING_MEMORY_LIMIT = LakeRules.STAGING_MEMORY_LIMIT
        const val STAGING_EXPANSION_FACTOR = LakeRules.STAGING_EXPANSION_FACTOR
        const val SCRATCH_BYTES = LakeRules.SCRATCH_BYTES

        private val SECRET = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

        /** The module's shared containers — started on first touch, migrated by the first context's Flyway. */
        private val postgres get() = SharedPostgres.postgres
    }
}
