package co.datapipelines.web.config

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean

/**
 * The one transition façade (#1293 round 2, R2-D3), in production's inactive form: no transition service is registered,
 * so every registry or Business command that ends an authority, and every restore of a closed fence, is refused with
 * `transition_runtime_unavailable` and changes nothing. A later lane, or a test configuration, declares the active form
 * through this same bean; the registry services and the Business metadata runtime take it from here.
 */
@AutoConfiguration
class AuthorityTransitionAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(AuthorityTransitionRuntime::class)
    fun authorityTransitionRuntime(
        repository: WriteAdmissionRepository,
        digests: WriteAdmissionDigests,
    ): AuthorityTransitionRuntime = AuthorityTransitionRuntime.inactive(repository, digests)
}
