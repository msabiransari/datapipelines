package co.datapipelines.web.config

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.auth.JwtService
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/**
 * Write-admission infrastructure wiring (#1285 §A.2–§A.3).
 *
 * In System-only mode no live write-authority adapter exists and no permissive fallback is registered,
 * so this configuration wires only the derived-key digest factory, repository, settlement verifier,
 * and inactive [WriteAdmissionRuntimeFactory] — never a usable `WriteAdmissionStore` bean.
 */
@Configuration
class WriteAdmissionConfiguration {
    @Bean
    fun writeAdmissionDigests(jwtService: JwtService): WriteAdmissionDigests =
        WriteAdmissionDigests(jwtService.deriveSubkey(WriteAdmissionDigests.SUBKEY_LABEL))

    @Bean
    fun writeAdmissionRepository(jdbc: NamedParameterJdbcTemplate): WriteAdmissionRepository = WriteAdmissionRepository(jdbc)

    @Bean
    fun writerSettlementVerifier(): WriterSettlementVerifier = WriterSettlementVerifier()

    @Bean
    fun writeAdmissionRuntimeFactory(
        jdbc: NamedParameterJdbcTemplate,
        digests: WriteAdmissionDigests,
        repository: WriteAdmissionRepository,
        verifier: WriterSettlementVerifier,
    ): WriteAdmissionRuntimeFactory =
        WriteAdmissionRuntimeFactory(
            jdbc = jdbc,
            digests = digests,
            repository = repository,
            verifier = verifier,
        )
}
