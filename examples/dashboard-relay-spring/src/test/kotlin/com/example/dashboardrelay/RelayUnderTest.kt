package com.example.dashboardrelay

import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.ReactorResourceFactory

/**
 * The relay, started in the test's own JVM on a free loopback port, pointed at [upstream]. The settings are the ones
 * the tests share (sign-in by header, every dashboard, client files on, short timers) unless [settings] changes them;
 * they are given by their property names, on the command line, so they win over `application.yml`.
 */
class RelayUnderTest(
    upstream: String,
    settings: Map<String, String> = emptyMap(),
    taps: RelayTaps? = null,
    extraSources: List<Class<*>> = emptyList(),
) : AutoCloseable {
    private val context: ConfigurableApplicationContext
    val port: Int

    init {
        val all = DEFAULTS + ("relay.dp-base-url" to upstream) + settings
        val builder =
            SpringApplicationBuilder(RelayApplication::class.java, OwnReactorResources::class.java, *extraSources.toTypedArray())
                .initializers({ ctx -> if (taps != null) ctx.beanFactory.registerSingleton("relayTaps", taps) })
        context = builder.run(*all.map { (key, value) -> "--$key=$value" }.toTypedArray())
        port = requireNotNull((context as WebServerApplicationContext).webServer) { "the relay has no web server" }.port
    }

    fun <T : Any> bean(type: Class<T>): T = context.getBean(type)

    fun beansOf(type: Class<*>): Map<String, Any> = context.getBeansOfType(type).mapValues { it.value as Any }

    override fun close() {
        context.close()
    }

    /**
     * Event loops of this context's own. Spring Boot's default shares Reactor Netty's global loops and disposes them
     * when a context stops, which would stop every other relay the test JVM is running. One application per process,
     * as the example runs, never meets this.
     */
    @Configuration(proxyBeanMethods = false)
    class OwnReactorResources {
        @Bean
        fun reactorResourceFactory(): ReactorResourceFactory = ReactorResourceFactory().apply { isUseGlobalResources = false }
    }

    companion object {
        const val UUID_A = "11111111-1111-4111-8111-111111111111"
        const val UUID_B = "22222222-2222-4222-8222-222222222222"
        const val REFRESH = "33333333-3333-4333-8333-333333333333"
        /** A marker no answer, log or error may ever carry (D9). Not in the real key's form, on purpose. */
        const val KEY = "relay-test-key-7f3a9c"

        fun config(id: String = UUID_A) = "/api/v1/dashboards/$id/runtime/config"

        fun parameters(id: String = UUID_A) = "/api/v1/dashboards/$id/runtime/parameters"

        fun visualizations(id: String = UUID_A) = "/api/v1/dashboards/$id/runtime/visualizations"

        fun abort(id: String = UUID_A) = "/api/v1/dashboards/$id/runtime/refreshes/$REFRESH/abort"

        val DEFAULTS =
            mapOf(
                "server.address" to "127.0.0.1",
                "server.port" to "0",
                "relay.dashboard-key" to KEY,
                "relay.sign-in" to "header",
                "relay.allowed-dashboards" to "*",
                "relay.client-files" to "on",
                "relay.connect-ms" to "1000",
                "relay.headers-ms" to "1000",
                "relay.answer-ms" to "1500",
                "relay.silence-ms" to "1000",
            )
    }
}
