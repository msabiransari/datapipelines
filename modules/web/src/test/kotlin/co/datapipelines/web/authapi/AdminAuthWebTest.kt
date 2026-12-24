package co.datapipelines.web.authapi

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.registry.AuthRegistryFacade
import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.BusinessVisibleProviderSummary
import co.datapipelines.application.registry.ClientProfileView
import co.datapipelines.application.registry.ClientRegistryRuntime
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.application.registry.ProviderDetailView
import co.datapipelines.application.registry.ProviderListView
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.ReceiptResult
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryRequestDigester
import co.datapipelines.application.registry.ServiceProfileView
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthRegistryStateRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthException
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.business.BusinessServiceMappingRow
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.web.config.AuthorityTransitionAutoConfiguration
import co.datapipelines.web.config.BusinessAuthRegistryAutoConfiguration
import co.datapipelines.web.config.BusinessAuthWebAutoConfiguration
import co.datapipelines.web.config.BusinessWebConfiguration
import co.datapipelines.web.ui.AbstractBusinessAuthUiController
import co.datapipelines.web.ui.AdminAuthUiController
import co.datapipelines.web.ui.ShellRenderFixture
import co.datapipelines.web.ui.ThemeResolver
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.NullNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.ui.ExtendedModelMap
import java.time.Instant
import java.util.UUID

/**
 * Unit, render, and conditional-registration verification of the #1293 web controllers,
 * templates, and [BusinessAuthWebAutoConfiguration].
 */
class AdminAuthWebTest {
    private val mapper = ObjectMapper()
    private val sameOriginGuard =
        SameOriginGuard(
            AuthProperties(baseUrl = "https://dp.example.com"),
            ClientAddressResolver(emptyList()),
        )
    private val themeResolver = mockk<ThemeResolver> { every { resolve(any()) } returns "saas" }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `system providers controller enforces strict JSON, maps 200 201 202 and errors, and sets no-store`() {
        val service = mockk<SystemAuthProviderService>()
        val controller = SystemAuthProvidersController(service, sameOriginGuard, mapper)
        setSystemSuperAdmin()

        val id = UUID.randomUUID()
        val now = Instant.now()
        val view = sampleProviderView(id, now)
        every { service.listProviders(any(), 50, 0) } returns
            RegistryCommandOutcome.Applied(ProviderListView(1L, true, false, null, listOf(view)))
        every { service.getProvider(any(), id) } returns
            RegistryCommandOutcome.Applied(ProviderDetailView(1L, view, emptyList()))
        every { service.createProvider(any(), any()) } returns RegistryCommandOutcome.Applied(view, RegistryCommandOutcome.HTTP_CREATED)
        val transitionId = UUID.randomUUID()
        val proof = "proof-${UUID.randomUUID()}"
        every { service.updateProvider(any(), id, any()) } returnsMany
            listOf(
                RegistryCommandOutcome.Pending(transitionId, 2L, 5, "/api/system/v1/transitions/$transitionId", proof),
                RegistryCommandOutcome.Replayed(
                    state = "PENDING",
                    status = RegistryCommandOutcome.HTTP_ACCEPTED,
                    transitionId = transitionId,
                    result = ReceiptResult(id, "DISABLED", 2L),
                    pending = RegistryCommandOutcome.Pending(transitionId, 2L, 5, "/api/system/v1/transitions/$transitionId", null),
                ),
            )
        every { service.revokeProvider(any(), id, any()) } returns
            RegistryCommandOutcome.Rejected(409, "auth.provider.conflict", "revision_mismatch", "Stale")

        controller.list(50, 0).statusCode shouldBe HttpStatus.OK
        controller.get(id, MockHttpServletRequest("GET", "/api/system/v1/admin/auth/providers/$id")).statusCode shouldBe HttpStatus.OK

        val req =
            MockHttpServletRequest("POST", "/api/system/v1/admin/auth/providers").apply {
                scheme = "https"
                serverName = "dp.example.com"
                serverPort = 443
                addHeader("Origin", "https://dp.example.com")
            }
        // Unknown field rejected 400
        val unknownField = mapper.readTree("""{"registration_id":"ok","unknown_field":true}""")
        controller.create(unknownField, null, req).statusCode shouldBe HttpStatus.BAD_REQUEST

        val createBody = mapper.readTree("""{"registration_id":"okta","display_name":"Okta","client_id":"c1"}""")
        val created = controller.create(createBody, "k1", req)
        created.statusCode shouldBe HttpStatus.CREATED
        created.headers.cacheControl shouldContain "no-store"

        // R2-D5: 202, Retry-After, the five keys; the proof only in the first answer's header, never in a body.
        val disable = RegistryItemBody(mapper.readTree("""{"expected_revision":1,"state":"DISABLED"}"""), repeatsField = false)
        assertPendingUpdate(controller.update(id, disable, "k2", req), proof)
        val replay = controller.update(id, disable, "k2", req)
        replay.statusCode shouldBe HttpStatus.ACCEPTED
        replay.headers.getFirst(RegistryHttpAnswers.TRANSITION_PROOF_HEADER) shouldBe null
        mapper.writeValueAsString(replay.body) shouldContain "\"replayed\":true"
        val revokeBody = mapper.readTree("""{"expected_revision":1,"reason":"done"}""")
        controller.revoke(id, revokeBody, null, req).statusCode shouldBe HttpStatus.CONFLICT
        controller.revoke(id, null, null, req).statusCode shouldBe HttpStatus.BAD_REQUEST
        controller.revoke(id, NullNode.instance, null, req).statusCode shouldBe HttpStatus.BAD_REQUEST
    }

    @Test
    @Suppress("LongMethod")
    fun `business auth registry controller enforces strict JSON across all five collections`() {
        val service = mockk<BusinessAuthRegistryService>()
        val controller = object : AbstractBusinessAuthRegistryController(service, sameOriginGuard, mapper) {}
        val caller = sampleBusinessCaller()
        val req =
            MockHttpServletRequest("POST", "/api/business/v1/admin/auth/clients").apply {
                scheme = "https"
                serverName = "dp.example.com"
                serverPort = 443
                addHeader("Origin", "https://dp.example.com")
                setAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR, caller)
            }
        val id = UUID.randomUUID()
        val pb = BusinessProviderBindingRow(id, UUID.randomUUID(), UUID.randomUUID(), "aud", "Label", "ACTIVE", 1L, null)
        val client = BusinessClientRow(id, "spa", "browser", true, 1L, "SPA", "ACTIVE", "S256", "none", "https://spa.example", "aud", null)
        val profile = ClientProfileView(client, listOf("https://spa.example/cb"), listOf("aud"))
        val svcProfile =
            ServiceProfileView(BusinessServiceMappingRow(id, UUID.randomUUID(), "spa", true, "ACTIVE", UUID.randomUUID(), 1L), emptyList())
        val adm = BusinessClientAdmissionRow(id, id, UUID.randomUUID(), "aud", "ACTIVE", 1L)
        val tb = BusinessAdmissionScopeRow(id, id, "business", null, "ACTIVE", 1L, null)

        every { service.listProviderBindings(caller, 50, 0) } returns RegistryCommandOutcome.Applied(listOf(pb))
        every { service.getProviderBinding(caller, id) } returns RegistryCommandOutcome.Applied(pb)
        every { service.createProviderBinding(caller, any()) } returns
            RegistryCommandOutcome.Applied(pb, RegistryCommandOutcome.HTTP_CREATED)
        every { service.updateProviderBinding(caller, id, any()) } returns RegistryCommandOutcome.Applied(pb)
        every { service.revokeProviderBinding(caller, id, any()) } returns RegistryCommandOutcome.Applied(pb)

        every { service.listClients(caller, 50, 0) } returns RegistryCommandOutcome.Applied(listOf(profile))
        every { service.getClient(caller, id) } returns RegistryCommandOutcome.Applied(profile)
        every { service.createClient(caller, any()) } returns RegistryCommandOutcome.Applied(profile, RegistryCommandOutcome.HTTP_CREATED)
        every { service.updateClient(caller, id, any()) } returns RegistryCommandOutcome.Applied(profile)
        every { service.revokeClient(caller, id, any()) } returns RegistryCommandOutcome.Applied(profile)

        every { service.listServices(caller, 50, 0) } returns RegistryCommandOutcome.Applied(listOf(svcProfile))
        every { service.getService(caller, id) } returns RegistryCommandOutcome.Applied(svcProfile)
        every { service.createService(caller, any()) } returns
            RegistryCommandOutcome.Applied(svcProfile, RegistryCommandOutcome.HTTP_CREATED)
        every { service.updateService(caller, id, any()) } returns RegistryCommandOutcome.Applied(svcProfile)
        every { service.revokeService(caller, id, any()) } returns RegistryCommandOutcome.Applied(svcProfile)

        every { service.listAdmissions(caller, 50, 0) } returns RegistryCommandOutcome.Applied(listOf(adm))
        every { service.getAdmission(caller, id) } returns RegistryCommandOutcome.Applied(adm)
        every { service.createAdmission(caller, any()) } returns RegistryCommandOutcome.Applied(adm, RegistryCommandOutcome.HTTP_CREATED)
        every { service.updateAdmission(caller, id, any()) } returns RegistryCommandOutcome.Applied(adm)
        every { service.revokeAdmission(caller, id, any()) } returns RegistryCommandOutcome.Applied(adm)

        every { service.listTenantBindings(caller, null, 50, 0) } returns RegistryCommandOutcome.Applied(listOf(tb))
        every { service.getTenantBinding(caller, id) } returns RegistryCommandOutcome.Applied(tb)
        every { service.createTenantBinding(caller, any()) } returns RegistryCommandOutcome.Applied(tb, RegistryCommandOutcome.HTTP_CREATED)
        every { service.updateTenantBinding(caller, id, any()) } returns RegistryCommandOutcome.Applied(tb)
        every { service.revokeTenantBinding(caller, id, any()) } returns RegistryCommandOutcome.Applied(tb)

        val disableBody = mapper.readTree("""{"expected_revision":1,"state":"DISABLED"}""")
        val revokeBody = mapper.readTree("""{"expected_revision":1,"reason":"r"}""")

        controller.listProviderBindings(50, 0, req).statusCode shouldBe HttpStatus.OK
        controller.getProviderBinding(id, req).statusCode shouldBe HttpStatus.OK
        controller
            .createProviderBinding(
                mapper.readTree("""{"provider_id":"$id","client_id":"$id","audience":"aud","label":"L"}"""),
                null,
                req,
            ).statusCode shouldBe
            HttpStatus.CREATED
        controller.createProviderBinding(mapper.readTree("""{"extra":1}"""), null, req).statusCode shouldBe HttpStatus.BAD_REQUEST
        controller.updateProviderBinding(id, disableBody, null, req).statusCode shouldBe HttpStatus.OK
        controller.revokeProviderBinding(id, revokeBody, null, req).statusCode shouldBe HttpStatus.OK

        controller.listClients(50, 0, req).statusCode shouldBe HttpStatus.OK
        controller.getClient(id, req).statusCode shouldBe HttpStatus.OK
        controller
            .createClient(
                mapper.readTree("""{"code":"spa","display_name":"SPA","kind":"browser"}"""),
                null,
                req,
            ).statusCode shouldBe HttpStatus.CREATED
        controller.updateClient(id, RegistryItemBody(disableBody, repeatsField = false), null, req).statusCode shouldBe HttpStatus.OK
        controller.revokeClient(id, revokeBody, null, req).statusCode shouldBe HttpStatus.OK

        controller.listServices(50, 0, req).statusCode shouldBe HttpStatus.OK
        controller.getService(id, req).statusCode shouldBe HttpStatus.OK
        controller
            .createService(
                mapper.readTree("""{"client_id":"$id","service_principal_id":"$id"}"""),
                null,
                req,
            ).statusCode shouldBe HttpStatus.CREATED
        controller.updateService(id, mapper.readTree("""{"expected_revision":1}"""), null, req).statusCode shouldBe HttpStatus.OK
        controller.revokeService(id, revokeBody, null, req).statusCode shouldBe HttpStatus.OK

        controller.listAdmissions(50, 0, req).statusCode shouldBe HttpStatus.OK
        controller.getAdmission(id, req).statusCode shouldBe HttpStatus.OK
        controller
            .createAdmission(
                mapper.readTree("""{"client_id":"$id","principal_id":"$id","audience":"aud"}"""),
                null,
                req,
            ).statusCode shouldBe HttpStatus.CREATED
        controller
            .updateAdmission(
                id,
                mapper.readTree("""{"expected_revision":1,"status":"DISABLED"}"""),
                null,
                req,
            ).statusCode shouldBe HttpStatus.OK
        controller.revokeAdmission(id, revokeBody, null, req).statusCode shouldBe HttpStatus.OK

        controller.listTenantBindings(null, 50, 0, req).statusCode shouldBe HttpStatus.OK
        controller.getTenantBinding(id, req).statusCode shouldBe HttpStatus.OK
        controller
            .createTenantBinding(
                mapper.readTree("""{"admission_id":"$id","scope":"business"}"""),
                null,
                req,
            ).statusCode shouldBe HttpStatus.CREATED
        controller.updateTenantBinding(id, disableBody, null, req).statusCode shouldBe HttpStatus.OK
        controller.revokeTenantBinding(id, revokeBody, null, req).statusCode shouldBe HttpStatus.OK
    }

    @Test
    @Suppress("LongMethod")
    fun `shared admin auth UI separates System and Business models and renders templates without secrets`() {
        val systemService = mockk<SystemAuthProviderService>()
        val ui = AdminAuthUiController(themeResolver, systemService, AuthProperties(baseUrl = "https://dp.example.com"))
        val bizUi = object : AbstractBusinessAuthUiController(themeResolver, systemService) {}
        val now = Instant.now()
        val provider = sampleProviderView(UUID.randomUUID(), now)
        every { systemService.readStateSummary() } returns AuthRegistryStateRow(1, true, now, null, false, null, 2L, now)
        every { systemService.listProviders(any(), 100, 0) } returns
            RegistryCommandOutcome.Applied(ProviderListView(2L, true, false, null, listOf(provider)))
        every { systemService.listEligibleProvidersForBusinessView() } returns
            listOf(
                BusinessVisibleProviderSummary(
                    provider.id,
                    provider.registrationId,
                    provider.displayName,
                    provider.issuerUri!!,
                    "ACTIVE",
                    1L,
                ),
            )

        // System side
        setSystemSuperAdmin()
        val sysModel = ExtendedModelMap()
        ui.landing(sysModel, MockHttpServletRequest("GET", "/admin/auth")) shouldBe "admin/auth/index"
        sysModel["authSide"] shouldBe "system"
        ui.systemPolicy(ExtendedModelMap(), MockHttpServletRequest("GET", "/admin/auth/system")) shouldBe "admin/auth/system"
        val sysProvidersModel = ExtendedModelMap()
        ui.providers(sysProvidersModel, MockHttpServletRequest("GET", "/admin/auth/providers")) shouldBe "admin/auth/providers"
        sysProvidersModel["authSide"] shouldBe "system"

        // Render System providers template
        val engine = ShellRenderFixture.engine()
        val sysHtml =
            engine.process(
                "admin/auth/providers",
                ShellRenderFixture.context().apply {
                    ShellRenderFixture.fillLayoutChrome(this)
                    sysProvidersModel.forEach { (k, v) -> setVariable(k, v) }
                },
            )
        sysHtml shouldContain "data-testid=\"system-providers-table\""
        sysHtml shouldNotContain "business-eligible-providers-table"

        // Render System providers template WITHOUT canManageSystemProviders -> zero mutation controls!
        val deniedSysHtml =
            engine.process(
                "admin/auth/providers",
                ShellRenderFixture.context().apply {
                    ShellRenderFixture.fillLayoutChrome(this)
                    sysProvidersModel.forEach { (k, v) -> setVariable(k, v) }
                    setVariable("canManageSystemProviders", false)
                },
            )
        deniedSysHtml shouldNotContain "system-provider-create-form"
        deniedSysHtml shouldNotContain "data-verb=\"auth-provider-create\""

        // Business side on shared /admin/auth/providers — zero System secrets or create form!
        SecurityContextHolder.clearContext()
        val bizReq =
            MockHttpServletRequest("GET", "/admin/auth/providers").apply {
                setAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR, sampleBusinessCaller())
            }
        val bizProvidersModel = ExtendedModelMap()
        ui.providers(bizProvidersModel, bizReq) shouldBe "admin/auth/providers"
        bizProvidersModel["authSide"] shouldBe "business"
        val bizHtml =
            engine.process(
                "admin/auth/providers",
                ShellRenderFixture.context().apply {
                    ShellRenderFixture.fillLayoutChrome(this)
                    bizProvidersModel.forEach { (k, v) -> setVariable(k, v) }
                },
            )
        bizHtml shouldContain "data-testid=\"business-eligible-providers-table\""
        bizHtml shouldNotContain "system-provider-create-form"
        bizHtml shouldNotContain "sealed:provider"

        // Business caller lacking providers.configure is denied /admin/auth/providers
        val noProvReq =
            MockHttpServletRequest("GET", "/admin/auth/providers").apply {
                setAttribute(
                    BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR,
                    sampleBusinessCaller().copy(grantedPermissions = setOf(AuthRegistryFacade.CLIENTS_MANAGE_CODE)),
                )
            }
        shouldThrow<BusinessRequestAuthException> { ui.providers(ExtendedModelMap(), noProvReq) }.status shouldBe 403

        // Business UI page
        val bizPageModel = ExtendedModelMap()
        bizUi.businessRegistry(bizPageModel, bizReq) shouldBe "admin/auth/business"
        val bizPageHtml =
            engine.process(
                "admin/auth/business",
                ShellRenderFixture.context().apply {
                    ShellRenderFixture.fillLayoutChrome(this)
                    bizPageModel.forEach { (k, v) -> setVariable(k, v) }
                },
            )
        bizPageHtml shouldContain "data-testid=\"business-clients-section\""
    }

    @Test
    fun `business web auto-configuration registers handlers ONLY when business enabled AND caller port present`() {
        val baseRunner =
            WebApplicationContextRunner()
                .withConfiguration(
                    AutoConfigurations.of(
                        AuthorityTransitionAutoConfiguration::class.java,
                        BusinessAuthRegistryAutoConfiguration::class.java,
                        BusinessAuthWebAutoConfiguration::class.java,
                    ),
                ).withBean(AuthProviderRepository::class.java, { mockk(relaxed = true) })
                .withBean(SharedLoginDirectoryPort::class.java, { mockk(relaxed = true) })
                .withBean(WriteAdmissionRepository::class.java, { mockk(relaxed = true) })
                .withBean(WriteAdmissionDigests::class.java, { WriteAdmissionDigests(ByteArray(32) { 1 }) })
                .withBean(RegistryRequestDigester::class.java, { RegistryRequestDigester(ByteArray(32) { 2 }) })
                // As production: the Business metadata runtime the registry service takes its caller check from (R2-D7).
                .withUserConfiguration(BusinessWebConfiguration::class.java)
                .withBean(BusinessSetupService::class.java, { mockk(relaxed = true) })
                .withBean(BusinessCustomRoleRepository::class.java, { mockk(relaxed = true) })
                .withBean(BusinessDefinitionRepository::class.java, { mockk(relaxed = true) })
                .withBean(BusinessInstallationRepository::class.java, { mockk(relaxed = true) })
                .withBean(BusinessIdentityRepository::class.java, { mockk(relaxed = true) })
                .withBean(BusinessGrantRepository::class.java, { mockk(relaxed = true) })
                .withBean(BusinessProviderRegistryRepository::class.java, { mockk(relaxed = true) })
                // #1338: the entry reader AuthRegistryConfiguration installs in every mode.
                .withBean(EntryRegistryRuntime::class.java, { EntryRegistryRuntime.create(mockk(relaxed = true), null) })
                .withBean(AuthEntryRepository::class.java, { mockk(relaxed = true) })
                .withBean(BusinessEntryRepository::class.java, { mockk(relaxed = true) })
                .withBean(ProviderMetadataHttpClient::class.java, { mockk(relaxed = true) })
                .withBean(ObjectMapper::class.java, { mapper })
                .withBean("metadataTransactionManager", PlatformTransactionManager::class.java, { mockk(relaxed = true) })
                .withBean(ThemeResolver::class.java, { themeResolver })
                .withBean(SystemAuthProviderService::class.java, { mockk(relaxed = true) })
                .withBean(SameOriginGuard::class.java, { sameOriginGuard })

        // 1. Business OFF -> zero Business registry or HTTP beans
        baseRunner.run { ctx ->
            ctx.getBeansOfType(ClientRegistryRuntime::class.java).size shouldBe 0
            ctx.getBeansOfType(AbstractBusinessAuthUiController::class.java).size shouldBe 0
            ctx.getBeansOfType(AbstractBusinessAuthRegistryController::class.java).size shouldBe 0
        }

        // 2. Business ON without BusinessBrowserCallerPort -> ClientRegistry active, ZERO Business HTTP handlers!
        baseRunner.withPropertyValues("${BusinessProperties.ENABLED_KEY}=true").run { ctx ->
            ctx.getBeansOfType(ClientRegistryRuntime::class.java).size shouldBe 1
            ctx.getBeansOfType(AbstractBusinessAuthUiController::class.java).size shouldBe 0
            ctx.getBeansOfType(AbstractBusinessAuthRegistryController::class.java).size shouldBe 0
            ctx.getBeansOfType(BusinessRequestAuthorizer::class.java).size shouldBe 0
        }
    }

    @Test
    fun `W1 - the System register form carries the six OAuth 2_0 inputs, and no form renders without the permission`() {
        val granted = renderPage("admin/auth/providers", systemProvidersModel(canManage = true))
        val form = granted.getElementById("system-provider-create-form")
        requireNotNull(form) { "the register form is missing for a holder of auth.providers.manage" }
        // Unboosted and posted: a boosted GET would carry every field, the client secret included, in the URL.
        (form.attr("method") to form.attr("hx-boost")) shouldBe ("post" to "false")
        val oauth2 = form.select("[data-protocol-fields=oauth2]").single()
        OAUTH2_INPUTS.forEach { name -> oauth2.select("[name=$name]").size shouldBe 1 }
        oauth2.hasAttr("hidden") shouldBe true

        val denied = renderPage("admin/auth/providers", systemProvidersModel(canManage = false))
        denied.getElementById("system-provider-create-form") shouldBe null
        OAUTH2_INPUTS.forEach { name -> denied.select("[name=$name]").size shouldBe 0 }
    }

    @Test
    fun `W2 - each Business collection renders its create form with every required field only for its permission holder`() {
        var present = 0
        var absent = 0
        BUSINESS_FORMS.forEach { (flag, api, fields) ->
            val granted = renderPage("admin/auth/business", businessPageModel(flag))
            val forms = granted.select("form[data-business-api='$api']")
            forms.size shouldBe 1
            (forms.single().attr("method") to forms.single().attr("hx-boost")) shouldBe ("post" to "false")
            fields.forEach { name -> forms.single().select("[name=$name]").size shouldBe 1 }
            present++

            val denied = renderPage("admin/auth/business", businessPageModel(null))
            denied.select("form[data-business-api='$api']").size shouldBe 0
            absent++
        }
        (present to absent) shouldBe (BUSINESS_FORM_FLOOR to BUSINESS_FORM_FLOOR)
    }

    private fun renderPage(
        template: String,
        model: Map<String, Any?>,
    ): Document =
        Jsoup.parse(
            ShellRenderFixture.engine().process(
                template,
                ShellRenderFixture.context().apply {
                    ShellRenderFixture.fillLayoutChrome(this)
                    model.forEach { (k, v) -> setVariable(k, v) }
                },
            ),
        )

    private fun systemProvidersModel(canManage: Boolean): Map<String, Any?> =
        mapOf(
            "authSide" to "system",
            "canManageSystemProviders" to canManage,
            "configDriftDetected" to false,
            "providers" to emptyList<ProviderView>(),
        )

    /** The Business page with only [flag] granted (none when null). */
    private fun businessPageModel(flag: String?): Map<String, Any?> =
        BUSINESS_FORMS.associate { it.first to (it.first == flag) } + ("pageContextDigest" to "a".repeat(PAGE_DIGEST_HEX))

    private fun assertPendingUpdate(
        pending: ResponseEntity<Any>,
        proof: String,
    ) {
        pending.statusCode shouldBe HttpStatus.ACCEPTED
        pending.headers.getFirst("Retry-After") shouldBe "5"
        pending.headers.getFirst(RegistryHttpAnswers.TRANSITION_PROOF_HEADER) shouldBe proof
        pending.headers.cacheControl shouldContain "no-store"
        val pendingJson = mapper.writeValueAsString(pending.body)
        pendingJson shouldNotContain proof
        listOf("transition_id", "state", "expected_revision", "retry_after", "status_url").forEach { pendingJson shouldContain "\"$it\"" }
    }

    private fun setSystemSuperAdmin() {
        val principal =
            AuthenticatedPrincipal(
                userId = UUID.randomUUID(),
                email = "admin@example.com",
                displayName = "Admin",
                authMethod = AuthMethod.OIDC,
                superAdmin = true,
                mfaEpoch = 1,
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun sampleBusinessCaller() =
        BusinessBrowserPrincipal(
            subjectPrincipalId = UUID.randomUUID(),
            clientId = UUID.randomUUID(),
            audience = "https://api.example/business",
            sessionId = UUID.randomUUID(),
            scopeKind = "business",
            tenantId = null,
            contextRevision = 1L,
            sessionRevision = 1L,
            pageContextDigestHex = "a".repeat(64),
            correlationId = UUID.randomUUID(),
            grantedPermissions = AuthRegistryFacade.ALL_ADMIN_PERMISSION_CODES,
        )

    private fun sampleProviderView(
        id: UUID,
        now: Instant,
    ) = ProviderView(
        id = id,
        registrationId = "okta",
        protocol = "oidc",
        state = "ACTIVE",
        systemEnabled = true,
        displayName = "Okta",
        issuerUri = "https://idp.example",
        discoveryUri = "https://idp.example/.well-known/openid-configuration",
        jwksUri = "https://idp.example/jwks",
        authorizationUri = "https://idp.example/auth",
        tokenUri = "https://idp.example/token",
        userInfoUri = "https://idp.example/userinfo",
        userNameAttribute = "sub",
        emailsUri = null,
        scopes = listOf("openid", "email"),
        pictureHosts = emptyList(),
        trustEmailWithoutVerifiedClaim = false,
        approvedRedirects = listOf("https://dp.example.com/login/oauth2/code/okta"),
        approvedOrigins = listOf("https://idp.example"),
        callbackUri = "https://dp.example.com/login/oauth2/code/okta",
        clientId = "c1",
        credentialRef = "sealed:provider:$id:v1",
        credentialVersion = 1,
        encryptionKeyVersion = 1,
        ownerId = "admin",
        currentVersion = 1L,
        revision = 1L,
        metadataExpiresAt = now.plusSeconds(3600),
        revokedAt = null,
        createdAt = now,
        updatedAt = now,
    )

    private companion object {
        const val PAGE_DIGEST_HEX = 64
        const val BUSINESS_FORM_FLOOR = 5
        val OAUTH2_INPUTS = listOf("authorization_uri", "token_uri", "user_info_uri", "user_name_attribute", "scopes", "emails_uri")
        const val API = "/api/business/v1/admin/auth"

        /** Each collection: its model flag, its `POST` path, and the fields that `POST` requires (the controller's bodies). */
        val BUSINESS_FORMS =
            listOf(
                Triple("canConfigureProviders", "$API/provider-bindings", listOf("provider_id", "client_id", "audience", "label")),
                Triple(
                    "canManageClients",
                    "$API/clients",
                    listOf("code", "display_name", "kind", "browser_origin", "redirects", "audiences"),
                ),
                Triple(
                    "canManageServices",
                    "$API/services",
                    listOf("client_id", "service_principal_id", "kid", "key_source", "owner_principal_id", "valid_from", "valid_until"),
                ),
                Triple("canManagePrincipals", "$API/admissions", listOf("client_id", "principal_id", "audience")),
                Triple("canManageTenants", "$API/tenant-bindings", listOf("admission_id", "scope", "tenant_id")),
            )
    }
}
