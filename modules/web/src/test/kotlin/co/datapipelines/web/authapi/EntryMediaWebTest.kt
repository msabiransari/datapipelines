package co.datapipelines.web.authapi

import co.datapipelines.application.registry.AuthRegistryFacade
import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.ClientEntryBindCommand
import co.datapipelines.application.registry.ClientEntryEndCommand
import co.datapipelines.application.registry.ClientEntryView
import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.EntryPage
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.CsrfInvalidException
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.web.api.ApiExceptionHandler
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.UUID

/**
 * The entry media variant of the two existing registry item routes (#1338), through Spring's converters, the same-origin
 * guard and the API error handler. Each refusal names its reason and reaches no service; each accepted command reaches
 * the service with exactly the posted values; a request without the entry type keeps the legacy contract.
 */
class EntryMediaWebTest {
    private val mapper = ObjectMapper()
    private val sameOriginGuard = SameOriginGuard(AuthProperties(baseUrl = ORIGIN), ClientAddressResolver(emptyList()))
    private val systemService = mockk<SystemAuthProviderService>()
    private val businessService = mockk<BusinessAuthRegistryService>()
    private val system = mvc(SystemAuthProvidersController(systemService, sameOriginGuard, mapper))
    private val business = mvc(object : AbstractBusinessAuthRegistryController(businessService, sameOriginGuard, mapper) {})

    @BeforeEach
    fun signIn() {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(ADMIN, null, emptyList())
    }

    @AfterEach
    fun signOut() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `System GET with the entry type lists approvals and keeps the legacy view otherwise`() {
        every { systemService.listEntryApprovals(ADMIN, PROVIDER, "c1") } returns
            RegistryCommandOutcome.Applied(EntryPage(listOf(APPROVAL), "c2"))
        system
            .perform(get("$PROVIDERS/$PROVIDER").accept(EntryHttp.MEDIA_TYPE).param("cursor", "c1"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(EntryHttp.MEDIA_TYPE))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.data.next_cursor").value("c2"))
            .andExpect(jsonPath("$.data.items[0].approval_id").value(APPROVAL.approvalId.toString()))
            .andExpect(jsonPath("$.data.items[0].origin").value(APPROVAL.origin))
            .andExpect(jsonPath("$.data.items[0].provider_revision").value(APPROVAL.providerRevision))
        verify(exactly = 1) { systemService.listEntryApprovals(ADMIN, PROVIDER, "c1") }

        // Without the entry type the same route answers the legacy provider view.
        every { systemService.getProvider(ADMIN, PROVIDER) } returns
            RegistryCommandOutcome.Rejected(404, CODE_SYSTEM, "provider_not_found", "x")
        system.perform(get("$PROVIDERS/$PROVIDER").accept(MediaType.APPLICATION_JSON)).andExpect(status().isNotFound)
        verify(exactly = 1) { systemService.getProvider(ADMIN, PROVIDER) }
        confirmVerified(systemService)
    }

    @Test
    fun `an entry GET takes cursor as its only parameter`() {
        listOf(
            system to "$PROVIDERS/$PROVIDER",
            business to "$CLIENTS/$CLIENT",
        ).forEach { (mvc, path) ->
            listOf(
                get(path).accept(EntryHttp.MEDIA_TYPE).param("limit", "5"),
                get(path).accept(EntryHttp.MEDIA_TYPE).param("cursor", "a").param("cursor", "b"),
            ).forEach { request ->
                refused(mvc, request.requestAttr(BUSINESS_ATTR, CALLER), "invalid_parameter")
            }
        }
    }

    @Test
    fun `System approve and withdraw reach the service with exactly the posted values`() {
        val approve = slot<EntryApproveCommand>()
        every { systemService.approveEntry(ADMIN, PROVIDER, capture(approve)) } returns RegistryCommandOutcome.Applied(APPROVAL)
        entryPut(system, "$PROVIDERS/$PROVIDER", APPROVE_BODY)
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(EntryHttp.MEDIA_TYPE))
            .andExpect(jsonPath("$.data.approval_id").value(APPROVAL.approvalId.toString()))
        approve.captured shouldBe
            EntryApproveCommand(
                3,
                "business",
                "browser",
                "https://app.example",
                "https://app.example/cb",
                KEY,
                approve.captured.correlationId,
            )

        val withdraw = slot<EntryWithdrawCommand>()
        every { systemService.withdrawEntry(ADMIN, PROVIDER, capture(withdraw)) } returns RegistryCommandOutcome.Applied(APPROVAL)
        entryPut(system, "$PROVIDERS/$PROVIDER", withdrawBody(APPROVAL.approvalId)).andExpect(status().isOk)
        withdraw.captured shouldBe EntryWithdrawCommand(3, APPROVAL.approvalId, 1, "retired", KEY, withdraw.captured.correlationId)
    }

    @Test
    fun `Business bind and end reach the service with exactly the posted values`() {
        val bind = slot<ClientEntryBindCommand>()
        every { businessService.bindClientEntry(CALLER, CLIENT, capture(bind)) } returns RegistryCommandOutcome.Applied(ENTRY)
        entryPut(business, "$CLIENTS/$CLIENT", bindBody())
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(EntryHttp.MEDIA_TYPE))
            .andExpect(jsonPath("$.data.entry_id").value(ENTRY.entryId.toString()))
            .andExpect(jsonPath("$.data.app_key").value(ENTRY.appKey.toString()))
        bind.captured shouldBe
            ClientEntryBindCommand(4, APPROVAL.approvalId, 1, BINDING, "https://api.example/app", null, null, null, KEY)

        val end = slot<ClientEntryEndCommand>()
        every { businessService.endClientEntry(CALLER, CLIENT, capture(end)) } returns RegistryCommandOutcome.Applied(ENTRY)
        entryPut(business, "$CLIENTS/$CLIENT", endBody()).andExpect(status().isOk)
        end.captured shouldBe ClientEntryEndCommand(4, ENTRY.entryId, 2, "moved", KEY)

        every { businessService.listClientEntries(CALLER, CLIENT, null) } returns
            RegistryCommandOutcome.Applied(EntryPage(listOf(ENTRY), null))
        business
            .perform(get("$CLIENTS/$CLIENT").accept(EntryHttp.MEDIA_TYPE).requestAttr(BUSINESS_ATTR, CALLER))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.items[0].fixed_tenant_id").doesNotExist())
            .andExpect(jsonPath("$.data.next_cursor").doesNotExist())
    }

    @Test
    fun `an entry PUT refuses a wrong Accept, a missing or non-UUID key, and mixed, missing or extra fields`() {
        val routes = listOf(system to "$PROVIDERS/$PROVIDER" to APPROVE_BODY, business to "$CLIENTS/$CLIENT" to bindBody())
        routes.forEach { (route, valid) ->
            val (mvc, path) = route
            withClue(path) {
                refused(mvc, entry(put(path), valid).accept(MediaType.APPLICATION_JSON), "entry_media_required")
                refused(mvc, entry(put(path), valid), "idempotency_key_required", key = null)
                refused(mvc, entry(put(path), valid), "idempotency_key_required", key = "not-a-uuid")
                val tree = mapper.readTree(valid) as ObjectNode
                listOf(
                    tree.deepCopy().put("display_name", "legacy field beside an entry action"),
                    tree.deepCopy().apply { remove(fieldNames().asSequence().first { it != "action" }) },
                    tree.deepCopy().put("action", "delete"),
                    tree.deepCopy().apply { remove("action") },
                ).forEach { body -> refused(mvc, entry(put(path), body.toString()), "invalid_entry_command") }
            }
        }
        val mistyped =
            listOf(
                APPROVE_BODY.replace("\"expected_provider_revision\":3", "\"expected_provider_revision\":0"),
                APPROVE_BODY.replace("\"expected_provider_revision\":3", "\"expected_provider_revision\":\"3\""),
                withdrawBody(APPROVAL.approvalId).replace(APPROVAL.approvalId.toString(), APPROVAL.approvalId.toString().uppercase() + "x"),
            )
        mistyped.forEach { body -> refused(system, entry(put("$PROVIDERS/$PROVIDER"), body), "invalid_entry_command") }
        refused(business, entry(put("$CLIENTS/$CLIENT"), bindBody(tenant = "\"not-a-uuid\"")), "invalid_entry_command")
    }

    /** The bodies are literal text: a tree or a client library would already have dropped the repeated field. */
    @Test
    fun `an entry PUT that repeats a field is refused, however the name is written, and the same body without it is accepted`() {
        every { systemService.withdrawEntry(ADMIN, PROVIDER, any()) } returns RegistryCommandOutcome.Applied(APPROVAL)
        every { businessService.endClientEntry(CALLER, CLIENT, any()) } returns RegistryCommandOutcome.Applied(ENTRY)
        val withdraw = withdrawBody(APPROVAL.approvalId)
        listOf(
            Triple(system, "$PROVIDERS/$PROVIDER", withdraw to "\"reason\":\"retired\""),
            Triple(business, "$CLIENTS/$CLIENT", endBody() to "\"reason\":\"moved\""),
        ).forEach { (mvc, path, body) ->
            val (single, reason) = body
            listOf(
                single.replace(reason, "\"reason\":\"first\",$reason"),
                single.replace(reason, "$reason,$reason"),
                single.replace(reason, "\"re\\u0061son\":\"first\",$reason"),
                single.replace("{\"action\"", "{\"action\":\"delete\",\"action\""),
                // The repeated name sits inside the value of the last one, which on its own is only a mistyped field.
                single.replace(reason, "\"reason\":{\"a\":1,\"a\":2},$reason"),
            ).forEach { repeated -> withClue(repeated) { refused(mvc, entry(put(path), repeated), "invalid_entry_command") } }
        }
        confirmVerified(systemService, businessService)

        entryPut(system, "$PROVIDERS/$PROVIDER", withdraw).andExpect(status().isOk)
        entryPut(business, "$CLIENTS/$CLIENT", endBody()).andExpect(status().isOk)
        verify(exactly = 1) { systemService.withdrawEntry(ADMIN, PROVIDER, any()) }
        verify(exactly = 1) { businessService.endClientEntry(CALLER, CLIENT, any()) }
        confirmVerified(systemService, businessService)
    }

    @Test
    fun `a registry PUT without the entry type keeps its contract for a repeated field`() {
        val update = slot<ProviderUpdateCommand>()
        every { systemService.updateProvider(ADMIN, PROVIDER, capture(update)) } returns
            RegistryCommandOutcome.Rejected(404, CODE_SYSTEM, "provider_not_found", "x")
        val change = slot<ClientUpdateCmd>()
        every { businessService.updateClient(CALLER, CLIENT, capture(change)) } returns
            RegistryCommandOutcome.Rejected(404, CODE_SYSTEM, "client_not_found", "x")
        val body = """{"expected_revision":3,"display_name":"first","display_name":"last"}"""

        legacyPut(system, "$PROVIDERS/$PROVIDER", body).andExpect(status().isNotFound)
        legacyPut(business, "$CLIENTS/$CLIENT", body).andExpect(status().isNotFound)
        (update.captured.expectedRevision to update.captured.displayName) shouldBe (3L to "last")
        (change.captured.expectedRevision to change.captured.displayName) shouldBe (3L to "last")
    }

    @Test
    fun `an entry PUT keeps the request limits - a body past the depth cap is malformed, one at the cap is only not a command`() {
        fun deep(depth: Int) = """{"action":"end","reason":${"[".repeat(depth - 1)}0${"]".repeat(depth - 1)}}"""
        listOf(system to "$PROVIDERS/$PROVIDER", business to "$CLIENTS/$CLIENT").forEach { (mvc, path) ->
            withClue(path) {
                refused(mvc, entry(put(path), deep(RequestLimits.MAX_NESTING_DEPTH + 1)), "malformed_json")
                refused(mvc, entry(put(path), deep(RequestLimits.MAX_NESTING_DEPTH)), "invalid_entry_command")
                refused(mvc, entry(put(path), "null"), "invalid_entry_command")
                refused(mvc, entry(put(path), """{"action":"end","action":"""), "malformed_json")
            }
        }
    }

    @Test
    fun `an Accept that gives the entry type quality 0 selects the legacy view, and any other quality the entry view`() {
        every { systemService.getProvider(ADMIN, PROVIDER) } returns
            RegistryCommandOutcome.Rejected(404, CODE_SYSTEM, "provider_not_found", "x")
        every { businessService.getClient(CALLER, CLIENT) } returns
            RegistryCommandOutcome.Rejected(404, CODE_SYSTEM, "client_not_found", "x")
        every { systemService.listEntryApprovals(ADMIN, PROVIDER, null) } returns
            RegistryCommandOutcome.Applied(EntryPage(listOf(APPROVAL), null))
        every { businessService.listClientEntries(CALLER, CLIENT, null) } returns
            RegistryCommandOutcome.Applied(EntryPage(listOf(ENTRY), null))
        val type = EntryHttp.MEDIA_TYPE_VALUE
        val routes = listOf(system to "$PROVIDERS/$PROVIDER", business to "$CLIENTS/$CLIENT")

        routes.forEach { (mvc, path) ->
            fun answered(vararg accept: String) =
                mvc.perform(get(path).header(HttpHeaders.ACCEPT, *accept).requestAttr(BUSINESS_ATTR, CALLER))
            listOf("application/json, $type;q=0", "$type;q=0.0, application/json", "$type; q=0.000").forEach { accept ->
                withClue("$path $accept") {
                    answered(accept)
                        .andExpect(status().isNotFound)
                        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                }
            }
            withClue("$path as two headers") { answered("application/json", "$type;q=0").andExpect(status().isNotFound) }
            listOf("application/json, $type", "application/json, $type;q=0.001").forEach { accept ->
                withClue("$path $accept") {
                    answered(accept).andExpect(status().isOk).andExpect(content().contentTypeCompatibleWith(EntryHttp.MEDIA_TYPE))
                }
            }
        }
        verify(exactly = LEGACY_READS) { systemService.getProvider(ADMIN, PROVIDER) }
        verify(exactly = LEGACY_READS) { businessService.getClient(CALLER, CLIENT) }
        verify(exactly = 2) { systemService.listEntryApprovals(ADMIN, PROVIDER, null) }
        verify(exactly = 2) { businessService.listClientEntries(CALLER, CLIENT, null) }
        clearMocks(systemService, businessService)

        listOf(system to "$PROVIDERS/$PROVIDER" to APPROVE_BODY, business to "$CLIENTS/$CLIENT" to endBody()).forEach { (route, body) ->
            val (mvc, path) = route
            val request =
                put(path)
                    .header(HttpHeaders.ORIGIN, ORIGIN)
                    .header(HttpHeaders.ACCEPT, "$type;q=0")
                    .contentType(EntryHttp.MEDIA_TYPE)
                    .content(body)
            withClue(path) { refused(mvc, request, "entry_media_required") }
        }
    }

    private fun legacyPut(
        mvc: MockMvc,
        path: String,
        body: String,
    ): ResultActions =
        mvc.perform(
            put(path)
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .requestAttr(BUSINESS_ATTR, CALLER),
        )

    @Test
    fun `a cross-site entry PUT is refused before the body is read`() {
        listOf(system to "$PROVIDERS/$PROVIDER" to APPROVE_BODY, business to "$CLIENTS/$CLIENT" to endBody()).forEach { (route, body) ->
            val (mvc, path) = route
            mvc
                .perform(
                    put(path)
                        .header(HttpHeaders.ORIGIN, "https://evil.example")
                        .header(IDEMPOTENCY, KEY)
                        .accept(EntryHttp.MEDIA_TYPE)
                        .contentType(EntryHttp.MEDIA_TYPE)
                        .content(body)
                        .requestAttr(BUSINESS_ATTR, CALLER),
                ).andExpect { (it.resolvedException is CsrfInvalidException) shouldBe true }
        }
        confirmVerified(systemService, businessService)
    }

    /** #1338: the origin and the return of an entry come from the body alone; no header the client can write moves them. */
    @Test
    fun `false forwarded headers and a false Host change neither the outcome nor the values of the four entry commands`() {
        val approve = mutableListOf<EntryApproveCommand>()
        val withdraw = mutableListOf<EntryWithdrawCommand>()
        val bind = mutableListOf<ClientEntryBindCommand>()
        val end = mutableListOf<ClientEntryEndCommand>()
        every { systemService.approveEntry(ADMIN, PROVIDER, capture(approve)) } returns RegistryCommandOutcome.Applied(APPROVAL)
        every { systemService.withdrawEntry(ADMIN, PROVIDER, capture(withdraw)) } returns RegistryCommandOutcome.Applied(APPROVAL)
        every { businessService.bindClientEntry(CALLER, CLIENT, capture(bind)) } returns RegistryCommandOutcome.Applied(ENTRY)
        every { businessService.endClientEntry(CALLER, CLIENT, capture(end)) } returns RegistryCommandOutcome.Applied(ENTRY)

        fourCommands().forEach { (mvc, path, body) ->
            val honest = answer(mvc, entry(put(path), body))
            honest.first shouldBe HTTP_OK
            withClue("forwarded: $body") { answer(mvc, spoofed(entry(put(path), body))) shouldBe honest }
            withClue("Host: $body") { answer(mvc, falseHost(entry(put(path), body))) shouldBe honest }
        }

        approve.map { it.origin to it.redirect } shouldBe List(SENT) { "https://app.example" to "https://app.example/cb" }
        withdraw.map { it.copy(correlationId = withdraw.first().correlationId) }.distinct() shouldBe listOf(withdraw.first())
        withdraw.first().approvalId shouldBe APPROVAL.approvalId
        bind shouldBe List(SENT) { bind.first() }
        bind.first() shouldBe ClientEntryBindCommand(4, APPROVAL.approvalId, 1, BINDING, "https://api.example/app", null, null, null, KEY)
        end shouldBe List(SENT) { ClientEntryEndCommand(4, ENTRY.entryId, 2, "moved", KEY) }
        withdraw.size shouldBe SENT
    }

    @Test
    fun `an Origin that matches only the forwarded host is refused with no service call`() {
        fourCommands().forEach { (mvc, path, body) ->
            val request = spoofed(entry(put(path), body, origin = SPOOFED_ORIGIN)).header(IDEMPOTENCY, KEY)
            withClue(body) {
                mvc
                    .perform(request.requestAttr(BUSINESS_ATTR, CALLER))
                    .andExpect { (it.resolvedException as CsrfInvalidException).message.orEmpty().contains(SPOOFED_HOST) shouldBe false }
                    .andExpect(status().isForbidden)
            }
        }
        confirmVerified(systemService, businessService)
    }

    private fun fourCommands(): List<Triple<MockMvc, String, String>> =
        listOf(
            Triple(system, "$PROVIDERS/$PROVIDER", APPROVE_BODY),
            Triple(system, "$PROVIDERS/$PROVIDER", withdrawBody(APPROVAL.approvalId)),
            Triple(business, "$CLIENTS/$CLIENT", bindBody()),
            Triple(business, "$CLIENTS/$CLIENT", endBody()),
        )

    /** Status and body of one answered entry command, without the correlation id each request is given anew. */
    private fun answer(
        mvc: MockMvc,
        request: MockHttpServletRequestBuilder,
    ): Pair<Int, String> =
        mvc
            .perform(request.header(IDEMPOTENCY, KEY).requestAttr(BUSINESS_ATTR, CALLER))
            .andReturn()
            .response
            .let { it.status to (mapper.readTree(it.contentAsString) as ObjectNode).without<ObjectNode>("correlation_id").toString() }

    private fun spoofed(request: MockHttpServletRequestBuilder): MockHttpServletRequestBuilder =
        request
            .header("X-Forwarded-Host", SPOOFED_HOST)
            .header("X-Forwarded-Proto", "https")
            .header("Forwarded", "for=203.0.113.7;host=$SPOOFED_HOST;proto=https")

    private fun falseHost(request: MockHttpServletRequestBuilder): MockHttpServletRequestBuilder =
        request.header(HttpHeaders.HOST, SPOOFED_HOST).with { it.apply { serverName = SPOOFED_HOST } }

    @AfterEach
    fun forget() {
        clearMocks(systemService, businessService)
    }

    private fun refused(
        mvc: MockMvc,
        request: MockHttpServletRequestBuilder,
        reason: String,
        key: String? = KEY,
    ) {
        key?.let { request.header(IDEMPOTENCY, it) }
        mvc
            .perform(request.requestAttr(BUSINESS_ATTR, CALLER))
            .andExpect(status().isBadRequest)
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error.details.reason").value(reason))
        confirmVerified(systemService, businessService)
    }

    private fun entryPut(
        mvc: MockMvc,
        path: String,
        body: String,
    ): ResultActions = mvc.perform(entry(put(path), body).header(IDEMPOTENCY, KEY).requestAttr(BUSINESS_ATTR, CALLER))

    private fun entry(
        request: MockHttpServletRequestBuilder,
        body: String,
        origin: String = ORIGIN,
    ): MockHttpServletRequestBuilder =
        request
            .header(HttpHeaders.ORIGIN, origin)
            .accept(EntryHttp.MEDIA_TYPE)
            .contentType(EntryHttp.MEDIA_TYPE)
            .content(body)

    private fun mvc(controller: Any): MockMvc =
        MockMvcBuilders
            .standaloneSetup(controller)
            .setMessageConverters(MappingJackson2HttpMessageConverter(RequestLimits.requestMapper(ObjectMapper())))
            .setControllerAdvice(ApiExceptionHandler())
            .build()

    private companion object {
        const val ORIGIN = "https://dp.example.com"
        const val SPOOFED_HOST = "evil.example"
        const val SPOOFED_ORIGIN = "https://$SPOOFED_HOST"
        const val HTTP_OK = 200

        /** Each item GET is read four times with an Accept that refuses the entry type. */
        const val LEGACY_READS = 4

        /** Each command is sent three times: plainly, with false forwarded headers, and with a false Host. */
        const val SENT = 3
        const val PROVIDERS = "/api/system/v1/admin/auth/providers"
        const val CLIENTS = "/api/business/v1/admin/auth/clients"
        const val IDEMPOTENCY = "Idempotency-Key"
        const val CODE_SYSTEM = "auth.provider.invalid_input"
        const val BUSINESS_ATTR = BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR
        val KEY = UUID.randomUUID().toString()
        val PROVIDER: UUID = UUID.randomUUID()
        val CLIENT: UUID = UUID.randomUUID()
        val BINDING: UUID = UUID.randomUUID()
        val ADMIN =
            AuthenticatedPrincipal(
                userId = UUID.randomUUID(),
                email = "admin@example.test",
                displayName = "Admin",
                authMethod = AuthMethod.OIDC,
                superAdmin = true,
                mfaEpoch = 1,
            )
        val CALLER =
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
        val APPROVAL =
            EntryApprovalView(UUID.randomUUID(), "business", "browser", "https://app.example", "https://app.example/cb", 3, 1, "ACTIVE")
        val ENTRY =
            ClientEntryView(
                UUID.randomUUID(),
                2,
                "ACTIVE",
                CLIENT,
                4,
                APPROVAL.approvalId,
                1,
                BINDING,
                CLIENT,
                "https://api.example/app",
                null,
            )
        const val APPROVE_BODY =
            """{"action":"approve","expected_provider_revision":3,"side":"business","kind":"browser",""" +
                """"origin":"https://app.example","redirect":"https://app.example/cb"}"""

        fun withdrawBody(approval: UUID) =
            """{"action":"withdraw","expected_provider_revision":3,"approval_id":"$approval",""" +
                """"expected_approval_revision":1,"reason":"retired"}"""

        fun bindBody(tenant: String = "null") =
            """{"action":"bind","expected_client_revision":4,"approval_id":"${APPROVAL.approvalId}","expected_approval_revision":1,""" +
                """"provider_binding_id":"$BINDING","audience":"https://api.example/app","fixed_tenant_id":$tenant,""" +
                """"sibling_entry_id":null,"expected_sibling_revision":null}"""

        fun endBody() =
            """{"action":"end","expected_client_revision":4,"entry_id":"${ENTRY.entryId}","expected_entry_revision":2,"reason":"moved"}"""
    }
}
