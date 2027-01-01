package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.SecurityHeaders
import jakarta.servlet.Filter
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.csrf.CsrfFilter
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy
import org.springframework.security.web.header.writers.StaticHeadersWriter

/**
 * What every chain of the issuer has in common (#1239 Security): no session, no saved request, no anonymous caller and no
 * handler behind its endpoint filters. The framework adds the application's own cross-origin filter to every chain when it
 * finds one; each issuer row states its own readers instead. [door] stands before all of them and gives every refusal its form.
 */
internal fun HttpSecurity.protocolChain(door: Filter): HttpSecurity =
    this
        .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
        .requestCache { it.disable() }
        .logout { it.disable() }
        .cors { it.disable() }
        .headers { headers ->
            headers.referrerPolicy { it.policy(ReferrerPolicy.NO_REFERRER) }
            headers.permissionsPolicyHeader { it.policy(SecurityHeaders.PERMISSIONS_POLICY) }
            headers.httpStrictTransportSecurity { it.disable() }
            headers.addHeaderWriter(StaticHeadersWriter(SecurityHeaders.CSP_HEADER, OauthHttpConfiguration.PROTOCOL_CSP))
        }.authorizeHttpRequests { it.anyRequest().denyAll() }
        .addFilterBefore(door, CsrfFilter::class.java)
