package com.example.dashboardrelay

import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.web.server.WebFilter

/**
 * The example application: the relay and nothing else. In a host application the relay is one [WebFilter] among the
 * host's own handlers; the beans below are what a host copies, with its own [CallerResolver] and [DashboardAccess].
 */
@SpringBootApplication
@EnableConfigurationProperties(RelayProperties::class)
class RelayApplication {
    /** The checked settings. A missing or invalid setting ends the start here (R6). */
    @Bean
    fun relaySettings(properties: RelayProperties): RelaySettings = properties.settings

    /** Who is calling: the example's placeholder. Replace it with your application's own sign-in. */
    @Bean
    fun callerResolver(settings: RelaySettings): CallerResolver = ExampleHeaderCallerResolver(settings.signIn)

    /** Which dashboards a caller may open: the example's placeholder. Replace it with your own rule. */
    @Bean
    fun dashboardAccess(settings: RelaySettings): DashboardAccess = AllowListDashboardAccess(settings.allowedDashboards)

    @Bean
    fun upstreamClient(settings: RelaySettings): UpstreamClient = UpstreamClient(settings)

    @Bean
    fun requestLog(): RequestLog = RequestLog()

    @Bean
    fun relayFilter(
        settings: RelaySettings,
        callers: CallerResolver,
        access: DashboardAccess,
        upstream: UpstreamClient,
        log: RequestLog,
        // The observation seam: no bean in the application, so nothing is observed. The example's own tests add one.
        taps: ObjectProvider<RelayTaps>,
    ): RelayFilter = RelayFilter(settings, callers, access, upstream, log, taps.getIfAvailable { RelayTaps.NONE })

    @Bean
    fun relayExceptionHandler(settings: RelaySettings): RelayExceptionHandler = RelayExceptionHandler(settings)
}

/** A start that fails on a setting reports one line naming the setting, never its value (R6). */
class RelaySettingFailureAnalyzer : AbstractFailureAnalyzer<RelaySettingException>() {
    override fun analyze(
        rootFailure: Throwable,
        cause: RelaySettingException,
    ): FailureAnalysis = FailureAnalysis(cause.message, "Set ${cause.setting} as the README's settings table says.", cause)
}

fun main(args: Array<String>) {
    runApplication<RelayApplication>(*args)
}
