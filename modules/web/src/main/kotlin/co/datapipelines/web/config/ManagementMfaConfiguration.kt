package co.datapipelines.web.config

import co.datapipelines.auth.ManagementMfaMode
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/** Hands the running application the one startup decision of [ManagementMfaDecision] (#1417). */
@Configuration
class ManagementMfaConfiguration {
    @Bean
    fun managementMfaMode(environment: Environment): ManagementMfaMode =
        if (ManagementMfaDecision.from(environment).required) ManagementMfaMode.REQUIRED else ManagementMfaMode.NOT_REQUIRED
}
