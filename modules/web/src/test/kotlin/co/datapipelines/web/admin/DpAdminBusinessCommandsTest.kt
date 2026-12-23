package co.datapipelines.web.admin

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.business.BusinessOperatorFacade
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessMetadataConfiguration
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.MetadataTargetPolicy
import co.datapipelines.datasources.MetadataTargetReason
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.config.AuthorityTransitionAutoConfiguration
import co.datapipelines.web.config.BusinessWebConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/** Unit proofs for Business `dp-admin` subcommand parsing, secret redaction, and conditional web wiring (#1292). */
class DpAdminBusinessCommandsTest {
    @Test
    fun `parses valid bootstrap, recover, and confirm flags and rejects proof tokens on argv`() {
        val target = UUID.randomUUID()
        val boot =
            DpAdminBusinessCommands.parse(
                "business-bootstrap",
                listOf("--target", target.toString(), "--operator", "op-1", "--evidence", "ev-1", "--reason", "init", "--revision", "1"),
            )
        boot.shouldNotBeNull()

        val rec =
            DpAdminBusinessCommands.parse(
                "business-recover",
                listOf(
                    "--target",
                    target.toString(),
                    "--operator",
                    "op-1",
                    "--reviewer",
                    "rev-2",
                    "--evidence",
                    "ev-2",
                    "--reason",
                    "lost",
                    "--revision",
                    "2",
                ),
            )
        rec.shouldNotBeNull()

        val confirm =
            DpAdminBusinessCommands.parse(
                "business-confirm",
                listOf("--target", target.toString(), "--revision", "1"),
            )
        confirm.shouldNotBeNull()

        // Never accept proof or token in argv, or zero/non-positive revision.
        DpAdminBusinessCommands
            .parse(
                "business-confirm",
                listOf("--target", target.toString(), "--revision", "1", "--proof", "secret-proof"),
            ).shouldBeNull()
        DpAdminBusinessCommands
            .parse("business-confirm", listOf("--target", target.toString(), "--revision", "0"))
            .shouldBeNull()
        DpAdminBusinessCommands.parse("business-bootstrap", listOf("--target", "not-a-uuid")).shouldBeNull()
        DpAdminBusinessCommands.parse("unknown", emptyList()).shouldBeNull()

        val outcome = DpAdminBusinessCommands.BusinessOutcome(0, "SUPER_SECRET_TOKEN")
        outcome.toString() shouldNotContain "SUPER_SECRET_TOKEN"
        outcome.toString() shouldContain "[REDACTED]"
    }

    @Test
    fun `dp-admin returns exit 2 on invalid business arguments and prints usage lines`() {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code =
            DpAdminMain.execute(
                arrayOf("business-confirm", "--proof", "leaked-arg"),
                PrintStream(out, true, StandardCharsets.UTF_8),
                PrintStream(err, true, StandardCharsets.UTF_8),
            )
        code shouldBe 2
        out.toString(StandardCharsets.UTF_8) shouldBe ""
        val stderr = err.toString(StandardCharsets.UTF_8)
        stderr shouldContain "business-bootstrap"
        stderr shouldContain "business-recover"
        stderr shouldContain "business-confirm"
        stderr shouldNotContain "leaked-arg"
    }

    @Test
    fun `the façades exist exactly while Business metadata is switched on`() {
        val runner =
            ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AuthorityTransitionAutoConfiguration::class.java))
                .withBean(WriteAdmissionRepository::class.java, { mockk(relaxed = true) })
                .withBean(SharedLoginDirectoryPort::class.java, { mockk(relaxed = true) })
                .withBean(AuthProviderRepository::class.java, { mockk(relaxed = true) })
                .withBean(WriteAdmissionDigests::class.java, { WriteAdmissionDigests(ByteArray(32) { 1 }) })
                .withBean(JdbcTemplate::class.java, { mockk<JdbcTemplate>(relaxed = true) })
                .withBean("metadataTransactionManager", PlatformTransactionManager::class.java, { mockk(relaxed = true) })
                .withUserConfiguration(BusinessMetadataConfiguration::class.java, BusinessWebConfiguration::class.java)

        runner.run { ctx ->
            ctx.getBeansOfType(BusinessMetadataRuntime::class.java).size shouldBe 0
            ctx.beanDefinitionNames.filter { it.contains("business", ignoreCase = true) }.shouldBeEmpty()
        }
        runner.withPropertyValues("datapipelines.business.enabled=true").run { ctx ->
            ctx.getBeansOfType(BusinessOperatorFacade::class.java).size shouldBe 1
            ctx.getBean(BusinessMetadataRuntime::class.java).isActive shouldBe true
        }
    }

    @Test
    fun `MetadataTargetPolicy refuses datasources targeting business_auth on metadata DB or using metadata logins`() {
        val policy =
            MetadataTargetPolicy.of(
                metadataUrl = "jdbc:postgresql://meta.internal:5432/datapipelines",
                logins = setOf("dp_runtime", "dp_migrator"),
            )
        val bySchema =
            Datasource(
                name = "probe_biz_schema",
                displayName = "Probe Business Schema",
                dialect = Dialect.POSTGRES,
                jdbcUrl = "jdbc:postgresql://meta.internal:5432/datapipelines?currentSchema=business_auth",
                username = "external_user",
            )
        policy.refusalFor(bySchema) shouldBe MetadataTargetReason.TARGET

        val byLogin =
            Datasource(
                name = "probe_biz_login",
                displayName = "Probe Business Login",
                dialect = Dialect.POSTGRES,
                jdbcUrl = "jdbc:postgresql://other.internal:5432/other_db?currentSchema=business_auth",
                username = "dp_runtime",
            )
        policy.refusalFor(byLogin) shouldBe MetadataTargetReason.LOGIN
    }
}
