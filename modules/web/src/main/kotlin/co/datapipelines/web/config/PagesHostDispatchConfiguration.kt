package co.datapipelines.web.config

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.LivePreviewCommand
import co.datapipelines.application.pages.PagesDeliveryService
import co.datapipelines.application.pages.PagesExecutionAdmission
import co.datapipelines.application.pages.PagesReadCoordinator
import co.datapipelines.auth.SecurityHeaders
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.OriginVerificationPort
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesBuildDigest
import co.datapipelines.pages.PagesHostClass
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.RefusingLivePreviewAuthorizationPort
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.web.ui.PagesHtmxRuntime
import co.datapipelines.web.ui.pages.PagesMixedHandlers
import jakarta.servlet.DispatcherType
import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.tomcat.TomcatConnectorCustomizer
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.server.servlet.context.ServletWebServerInitializedEvent
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.ApplicationListener
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter
import org.springframework.security.web.util.matcher.RequestMatcher
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Mixed-routing host dispatch, 4 ordered SecurityFilterChains, shared Redis admission, dedicated
 * preview handoff Redis store, and 32 KB Tomcat header limit (#1353 A1/A2/A3).
 *
 * Loaded ONLY when `DP_PAGES_INGRESS_FILE` (property `dp.pages.ingress-file`) is configured on an
 * enrolled mixed deployment. On stock deployments none of these beans, filters, or chains exist,
 * preserving stock entry inventory and connector behavior byte-for-byte.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["DP_PAGES_INGRESS_FILE"])
@Suppress("LongParameterList", "TooManyFunctions")
class PagesHostDispatchConfiguration {
    private val instanceId: UUID = UUID.randomUUID()

    @Bean
    fun pagesIngressConfig(environment: Environment): PagesIngressConfig {
        val path = Path.of(requireNotNull(environment.getProperty(INGRESS_FILE_ENV)))
        return PagesIngressCodec.decode(Files.readAllBytes(path))
    }

    @Bean
    fun pagesOriginVerificationPort(ingress: PagesIngressConfig): OriginVerificationPort = IngressOriginVerificationPort({ ingress })

    @Bean
    fun pagesPresentationFingerprint(): PagesPresentationFingerprint {
        val digest = PagesBuildDigest.loadFromClasspathOrNull() ?: FALLBACK_TEST_DIGEST
        return PagesPresentationFingerprint(digest)
    }

    @Bean
    @Primary
    fun redisPagesExecutionAdmission(
        redis: StringRedisTemplate,
        ingress: PagesIngressConfig,
        properties: PagesProperties,
    ): RedisPagesExecutionAdmission =
        RedisPagesExecutionAdmission(
            redis = redis,
            installationId = ingress.installationId,
            clientReadsPerMinute = properties.clientReadsPerMinute,
            siteReadsPerMinute = properties.siteReadsPerMinute,
            siteConcurrency = properties.siteConcurrency,
            installationConcurrency = properties.installationConcurrency,
            maxDeadlineMs = properties.deadlineMs,
        )

    @Bean
    fun previewHandoffPort(
        ingress: PagesIngressConfig,
        environment: Environment,
    ): PreviewHandoffPort? {
        val pwFile = environment.getProperty(HANDOFF_PASSWORD_FILE_ENV)?.takeIf { it.isNotBlank() } ?: return null
        val recFile = environment.getProperty(PREVIEW_RECOVERY_FILE_ENV)?.takeIf { it.isNotBlank() } ?: return null
        val host = environment.getProperty("datapipelines.redis.host") ?: "localhost"
        val port = environment.getProperty("datapipelines.redis.port")?.toIntOrNull() ?: DEFAULT_REDIS_PORT
        return RedisPreviewHandoffStore(
            installationId = ingress.installationId,
            redisHost = host,
            redisPort = port,
            handoffPasswordFile = Path.of(pwFile),
            recoveryFile = Path.of(recFile),
        )
    }

    @Bean
    fun pagesProbePort(handoff: ObjectProvider<PreviewHandoffPort>): PagesProbePort =
        object : PagesProbePort {
            override fun isReady(): Boolean = handoff.ifAvailable?.isHealthy() ?: true
        }

    @Bean
    fun pagesDeliveryService(
        jdbc: NamedParameterJdbcTemplate,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        coordinator: PagesReadCoordinator,
        fingerprint: PagesPresentationFingerprint,
        properties: PagesProperties,
        org: OrgContext,
        editorialRecords: ObjectProvider<EditorialRecordService>,
    ): PagesDeliveryService {
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        return PagesDeliveryService(
            jdbc = jdbc.jdbcOperations,
            compilation = compilation,
            compatibility = compatibility,
            coordinator = coordinator,
            renderer = Pages.renderer(),
            presentation = presentation,
            fingerprint = fingerprint,
            runtimeAsset = PagesHtmxRuntime().runtime(),
            maxResponseBytes = properties.maxResponseBytes,
            readLimits = properties.readLimits(),
            editorialRecords = editorialRecords.ifAvailable,
        )
    }

    @Bean
    fun livePreviewCommand(
        jdbc: NamedParameterJdbcTemplate,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        ingress: PagesIngressConfig,
        org: OrgContext,
        guard: AuthoringGuard,
        handoff: ObjectProvider<PreviewHandoffPort>,
        previewAuth: ObjectProvider<LivePreviewAuthorizationPort>,
    ): LivePreviewCommand {
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        return LivePreviewCommand(
            jdbc = jdbc.jdbcOperations,
            compilation = compilation,
            compatibility = compatibility,
            presentation = presentation,
            authoringEnabled = guard.developmentPosture,
            installationId = ingress.installationId,
            previewOrigin = ingress.previewOrigin,
            handoffPort = handoff.ifAvailable,
            authPort = previewAuth.ifAvailable ?: RefusingLivePreviewAuthorizationPort,
        )
    }

    @Bean
    fun pagesMixedHandlers(
        delivery: PagesDeliveryService,
        ingress: PagesIngressConfig,
        properties: PagesProperties,
        org: OrgContext,
        handoff: ObjectProvider<PreviewHandoffPort>,
        previewAuth: ObjectProvider<LivePreviewAuthorizationPort>,
        admission: ObjectProvider<RedisPagesExecutionAdmission>,
    ): PagesMixedHandlers {
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        return PagesMixedHandlers(
            delivery = delivery,
            presentation = presentation,
            runtimeAsset = PagesHtmxRuntime().runtime(),
            previewOrigin = ingress.previewOrigin,
            platformOrigin = ingress.platformOrigin,
            sitemapLimits = properties.sitemapLimits(),
            handoffPort = handoff.ifAvailable,
            previewAuth = previewAuth.ifAvailable ?: RefusingLivePreviewAuthorizationPort,
            admission = admission.ifAvailable,
        )
    }

    @Bean
    fun pagesStartupRecordListener(
        ingress: PagesIngressConfig,
        properties: PagesProperties,
        listenerMatcher: PagesListenerMatcher,
        environment: Environment,
    ): ApplicationListener<ServletWebServerInitializedEvent> =
        ApplicationListener { event ->
            if (event.applicationContext.serverNamespace != null) return@ApplicationListener
            val configured = properties.parsedIngressListeners().ifEmpty { ingress.listeners }
            val podIp = environment.getProperty(PagesListenerMatcher.POD_IP_ENV)
            val boundPort = event.webServer.port
            val startedAtMs = System.currentTimeMillis()
            PagesStartupRecordWriter.writeIfConfigured(
                targetPath = environment.getProperty(STARTUP_LOG_FILE_ENV),
                instanceId = instanceId,
                startedAtMs = startedAtMs,
                ingress = ingress,
                configuredListeners = configured,
                resolvedListeners = listenerMatcher.resolvedListeners,
                podIp = podIp,
                boundPort = boundPort,
                properties = properties,
            )
            logStartupSummary(ingress, configured, listenerMatcher.resolvedListeners, podIp, boundPort, properties)
        }

    @Bean
    fun pagesMixedConnectorCustomizer(): WebServerFactoryCustomizer<TomcatServletWebServerFactory> =
        WebServerFactoryCustomizer { factory ->
            factory.addConnectorCustomizers(
                TomcatConnectorCustomizer { connector ->
                    connector.setProperty("maxHttpRequestHeaderSize", MIXED_MAX_HEADER_BYTES.toString())
                },
            )
        }

    @Bean
    fun pagesListenerMatcher(
        ingress: PagesIngressConfig,
        properties: PagesProperties,
        environment: Environment,
    ): PagesListenerMatcher {
        val configured = properties.parsedIngressListeners().ifEmpty { ingress.listeners }
        return PagesListenerMatcher.from(configured, environment.getProperty(PagesListenerMatcher.POD_IP_ENV))
    }

    @Bean
    fun pagesHostClassifierFilter(
        ingress: PagesIngressConfig,
        handlers: PagesMixedHandlers,
        listenerMatcher: PagesListenerMatcher,
    ): FilterRegistrationBean<Filter> =
        FilterRegistrationBean<Filter>(PagesHostClassifierFilter(ingress, handlers, listenerMatcher, instanceId)).apply {
            order = Ordered.HIGHEST_PRECEDENCE
            setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ERROR)
        }

    @Bean
    @Order(ORDER_PROBE)
    fun pagesProbeSecurityFilterChain(http: HttpSecurity): SecurityFilterChain =
        http
            .securityMatcher(hostClassMatcher(PagesHostClass.PROBE))
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { auth ->
                auth.requestMatchers("/health", "/ready", "/info").permitAll()
                auth.anyRequest().denyAll()
            }.build()

    @Bean
    @Order(ORDER_CUSTOMER)
    fun pagesCustomerSecurityFilterChain(
        http: HttpSecurity,
        ingress: PagesIngressConfig,
        handlers: PagesMixedHandlers,
    ): SecurityFilterChain =
        http
            .securityMatcher(hostClassMatcher(PagesHostClass.CUSTOMER))
            .csrf { it.disable() }
            .headers { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { it.anyRequest().permitAll() }
            .addFilterBefore(
                Filter { req, res, _ ->
                    val httpReq = req as HttpServletRequest
                    val httpRes = res as HttpServletResponse
                    val authority = httpReq.getAttribute(ATTR_AUTHORITY) as? String
                    val entry = authority?.let(ingress.customerByAuthority::get)
                    if (entry == null) {
                        httpRes.status = HttpServletResponse.SC_NOT_FOUND
                    } else {
                        handlers.handleCustomer(entry, httpReq, httpRes)
                    }
                },
                AnonymousAuthenticationFilter::class.java,
            ).build()

    @Bean
    @Order(ORDER_PREVIEW)
    fun pagesPreviewSecurityFilterChain(
        http: HttpSecurity,
        handlers: PagesMixedHandlers,
    ): SecurityFilterChain =
        http
            .securityMatcher(hostClassMatcher(PagesHostClass.PREVIEW))
            .csrf { it.disable() }
            .headers { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { it.anyRequest().permitAll() }
            .addFilterBefore(
                Filter { req, res, _ ->
                    handlers.handlePreview(req as HttpServletRequest, res as HttpServletResponse)
                },
                AnonymousAuthenticationFilter::class.java,
            ).build()

    private fun hostClassMatcher(target: PagesHostClass): RequestMatcher =
        RequestMatcher { request -> request.getAttribute(ATTR_HOST_CLASS) == target }

    @Suppress("LongParameterList")
    private fun logStartupSummary(
        ingress: PagesIngressConfig,
        configuredListeners: List<co.datapipelines.pages.IngressListener>,
        resolvedListeners: List<co.datapipelines.pages.IngressListener>,
        podIp: String?,
        boundPort: Int,
        properties: PagesProperties,
    ) {
        log.info(
            "event=pages.delivery.startup instance_id={} installation_id={} ingress_generation={} ingress_digest={} " +
                "platform_origin={} preview_origin={} customer_origins={} pod_ip={} bound_port={} " +
                "listeners={} resolved_listeners={} max_components={} max_bindings={} max_rows={} " +
                "max_design_bytes={} max_source_bytes={} max_projected_bytes={} max_response_bytes={} " +
                "deadline_ms={} parallel_bindings={} client_reads_per_minute={} site_reads_per_minute={} " +
                "site_concurrency={} installation_concurrency={} sitemap_max_urls={} sitemap_max_bytes={} " +
                "sitemap_deadline_ms={}",
            instanceId,
            ingress.installationId,
            ingress.generation,
            ingress.digest,
            ingress.platformOrigin.url,
            ingress.previewOrigin.url,
            ingress.customerOrigins.size,
            podIp.orEmpty(),
            boundPort,
            PagesStartupRecordWriter.formatListenersForLog(configuredListeners),
            PagesStartupRecordWriter.formatListenersForLog(resolvedListeners),
            properties.maxComponents,
            properties.maxBindings,
            properties.maxRows,
            properties.maxDesignBytes,
            properties.maxSourceBytes,
            properties.maxProjectedBytes,
            properties.maxResponseBytes,
            properties.deadlineMs,
            properties.parallelBindings,
            properties.clientReadsPerMinute,
            properties.siteReadsPerMinute,
            properties.siteConcurrency,
            properties.installationConcurrency,
            properties.sitemapMaxUrls,
            properties.sitemapMaxBytes,
            properties.sitemapDeadlineMs,
        )
    }

    companion object {
        const val INGRESS_FILE_ENV = "DP_PAGES_INGRESS_FILE"
        const val STARTUP_LOG_FILE_ENV = "DP_PAGES_STARTUP_LOG_FILE"
        const val HANDOFF_PASSWORD_FILE_ENV = "DP_PAGES_HANDOFF_PASSWORD_FILE"
        const val PREVIEW_RECOVERY_FILE_ENV = "DP_PAGES_PREVIEW_RECOVERY_FILE"
        const val ATTR_HOST_CLASS = "co.datapipelines.pages.hostClass"
        const val ATTR_AUTHORITY = "co.datapipelines.pages.authority"
        const val MAX_REQUEST_TARGET_BYTES = 8_192
        const val MIXED_MAX_HEADER_BYTES = 32_768
        private const val DEFAULT_REDIS_PORT = 6379
        private const val ORDER_PROBE = 1
        private const val ORDER_CUSTOMER = 2
        private const val ORDER_PREVIEW = 3
        private val FALLBACK_TEST_DIGEST = "0".repeat(64)
        private val log = LoggerFactory.getLogger(PagesHostDispatchConfiguration::class.java)
    }
}

/**
 * Mixed-mode request & error classifier registered ahead of Spring Security (#1353 A1).
 *
 * - Enforces the 8192-byte encoded request target cap (`414 URI Too Long`) before parsing on all external hosts.
 * - Classifies every request into [PagesHostClass] (`PROBE`, `CUSTOMER`, `PREVIEW`, `PLATFORM`, `UNKNOWN`).
 * - Terminates `UNKNOWN` hosts with 404 before Spring Security or MVC.
 * - Marks platform live-preview form routes with `SecurityHeaders.markLivePreviewForm` so CSP widens `form-action`
 *   to `'self' <previewOrigin>` on that form alone.
 * - Handles internal `ERROR` dispatches for customer and preview hosts with packaged localized fault HTML.
 */
class PagesHostClassifierFilter(
    private val ingress: PagesIngressConfig,
    private val handlers: PagesMixedHandlers,
    private val listenerMatcher: PagesListenerMatcher = PagesListenerMatcher.from(ingress.listeners, null),
    private val instanceId: UUID = UUID.randomUUID(),
) : Filter {
    @Suppress("ReturnCount")
    override fun doFilter(
        request: ServletRequest,
        response: ServletResponse,
        chain: FilterChain,
    ) {
        val http = request as HttpServletRequest
        val reply = response as HttpServletResponse
        if (http.dispatcherType == DispatcherType.ERROR) {
            val hostClass = http.getAttribute(PagesHostDispatchConfiguration.ATTR_HOST_CLASS) as? PagesHostClass
            if (hostClass == PagesHostClass.CUSTOMER || hostClass == PagesHostClass.PREVIEW) {
                handlers.writeInternalFault(reply, isPreview = hostClass == PagesHostClass.PREVIEW, correlationId = UUID.randomUUID())
                return
            }
            chain.doFilter(request, response)
            return
        }

        val targetBytes = encodedTargetLength(http)
        if (targetBytes > PagesHostDispatchConfiguration.MAX_REQUEST_TARGET_BYTES) {
            reply.status = HTTP_URI_TOO_LONG
            reply.setHeader("Cache-Control", "no-store")
            reply.setHeader("X-Content-Type-Options", "nosniff")
            reply.setContentLength(0)
            reply.flushBuffer()
            return
        }

        val (hostClass, authority) = classify(http)
        if (hostClass == PagesHostClass.PROBE) reply.setHeader("X-DP-Pages-Instance-Id", instanceId.toString())
        http.setAttribute(PagesHostDispatchConfiguration.ATTR_HOST_CLASS, hostClass)
        authority?.let { http.setAttribute(PagesHostDispatchConfiguration.ATTR_AUTHORITY, it) }

        if (hostClass == PagesHostClass.UNKNOWN) {
            reply.status = HttpServletResponse.SC_NOT_FOUND
            reply.setHeader("Cache-Control", "no-store")
            reply.setHeader("X-Content-Type-Options", "nosniff")
            reply.setHeader("X-Robots-Tag", "noindex")
            reply.setContentLength(0)
            reply.flushBuffer()
            return
        }
        if (hostClass == PagesHostClass.PLATFORM && isLivePreviewFormPath(http)) {
            SecurityHeaders.markLivePreviewForm(http, ingress.previewOrigin.url)
        }
        chain.doFilter(request, response)
    }

    @Suppress("ReturnCount")
    private fun classify(request: HttpServletRequest): Pair<PagesHostClass, String?> {
        val hostHeader = request.getHeader("Host")
        when (listenerMatcher.classifyProbe(request, hostHeader)) {
            PagesListenerMatcher.ProbeDecision.ADMIT_PROBE -> return PagesHostClass.PROBE to null
            PagesListenerMatcher.ProbeDecision.REFUSE_PROBE -> return PagesHostClass.UNKNOWN to null
            PagesListenerMatcher.ProbeDecision.NOT_PROBE -> Unit
        }
        if (!listenerMatcher.isTrustedExternalPeer(request.remoteAddr)) {
            return PagesHostClass.UNKNOWN to null
        }
        return ingress.classifyHostHeader(hostHeader)
    }

    private fun encodedTargetLength(request: HttpServletRequest): Int {
        val uri = request.requestURI.orEmpty()
        val query = request.queryString
        val raw = if (query == null) uri else "$uri?$query"
        return raw.toByteArray(Charsets.UTF_8).size
    }

    private fun isLivePreviewFormPath(request: HttpServletRequest): Boolean {
        val path = request.requestURI.orEmpty()
        return path.startsWith("/pages-admin/") && path.contains("/pages/")
    }

    private companion object {
        const val HTTP_URI_TOO_LONG = 414
    }
}
