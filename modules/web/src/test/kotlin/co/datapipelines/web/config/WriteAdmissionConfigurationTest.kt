package co.datapipelines.web.config

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldHaveLength
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.Base64
import java.util.function.Supplier

class WriteAdmissionConfigurationTest {
    @Test
    fun `System-only wiring registers inactive factory and no usable WriteAdmissionStore bean`() {
        val secret = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 11).toByte() })
        val jwtService = JwtService(JwtProperties(secret), AuthProperties())
        val jdbc = mockk<NamedParameterJdbcTemplate>(relaxed = true)

        AnnotationConfigApplicationContext().use { ctx ->
            ctx.registerBean(JwtService::class.java, Supplier { jwtService })
            ctx.registerBean(NamedParameterJdbcTemplate::class.java, Supplier { jdbc })
            ctx.register(WriteAdmissionConfiguration::class.java)
            ctx.refresh()

            val factory = ctx.getBean(WriteAdmissionRuntimeFactory::class.java)
            factory.isAdmissionActive().shouldBeFalse()
            factory.keyPinHex() shouldHaveLength 64

            ctx.getBean(WriteAdmissionDigests::class.java).keyPinHex() shouldBe factory.keyPinHex()
            ctx.getBean(WriteAdmissionRepository::class.java)
            ctx.getBean(WriterSettlementVerifier::class.java)

            val storeBeans =
                ctx.beanDefinitionNames.filter { name ->
                    ctx.getType(name)?.name?.endsWith("WriteAdmissionStore") == true
                }
            storeBeans shouldBe emptyList()
        }
    }
}
