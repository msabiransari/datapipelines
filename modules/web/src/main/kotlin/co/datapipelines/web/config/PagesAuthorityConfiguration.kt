package co.datapipelines.web.config

import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.RefusingPolicyPort
import co.datapipelines.pages.RefusingProtectedSelectionPort
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The stock DP Pages authority of P1–P8 (#1347, implementation record line 364): both ports are the Pages-owned
 * refusing implementations, so a normal boot grants no exposure, protected activation or visitor execution. A
 * private preparation reports an unresolved requirement, a direct protected or uncertain selection is refused with
 * 409 before any write, and an in-process `RequiredReaderUnavailable` observation gives 503. P9 replaces these two
 * beans with the real policy and locked-selection providers, keeping the port declarations source-compatible.
 * Permissive bindings live in test sources only.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PagesProperties::class)
class PagesAuthorityConfiguration {
    @Bean
    fun policyPort(): PolicyPort = RefusingPolicyPort()

    @Bean
    fun protectedSelectionPort(): ProtectedSelectionPort = RefusingProtectedSelectionPort()
}
