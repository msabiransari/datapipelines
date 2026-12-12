package co.datapipelines.web.parameters

import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.parameters.ParameterSetJson
import co.datapipelines.parameters.ParameterSetReader
import co.datapipelines.parameters.ParameterSetValidationException
import co.datapipelines.parameters.ParametersConfig
import co.datapipelines.parameters.SelectorProbe
import co.datapipelines.parameters.SelectorProbeOutcome
import co.datapipelines.pipeline.DatasourceFacts
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidationException
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.util.UUID

/**
 * The receive validation's batch template view (#302, C36) over REAL §4 steps: a template-backed
 * set whose pin rides the batch must validate from the PAYLOAD — the stored registry holds nothing
 * here, so a valid answer proves the payload-backed engine rendered step 5's selector — and a pin
 * neither the batch brings nor the receiver holds refuses the §8.3 code. The probe is scripted:
 * its execution (step 6) is pin-independent and must run against the TARGET workspace as an
 * argument, OUTSIDE any transaction.
 */
class ParameterSetReceiveValidationTest {
    private val repository = mockk<TemplateRepository>()
    private val renderer = mockk<TemplateDryRenderer>()
    private val statuses = mockk<TemplateVersionStatuses>()
    private val probe = mockk<SelectorProbe>()

    private val workspaceId = UUID.randomUUID()

    private val engines = WorkspaceTemplateEngines(repository, 16, 5_000, 64L * 1024 * 1024)
    private val validation = validationFor(OrgContext.DEFAULTS)

    private fun validationFor(org: OrgContext) =
        ParameterSetReceiveValidation(
            engines,
            renderer,
            statuses,
            { name, _ ->
                when (name) {
                    DATASOURCE -> DatasourceFacts(Dialect.H2)
                    PG_DATASOURCE -> DatasourceFacts(Dialect.POSTGRES)
                    else -> null
                }
            },
            probe,
            ParametersConfig(),
            TemplateValidator(
                scriptEngines =
                    mapOf(co.datapipelines.scripting.ScriptLanguage.JSONATA to co.datapipelines.scripting.JsonataEngine()),
                libraryResolver = LibraryResolver { engines.registryFor(it) },
            ),
            org,
        )

    init {
        // The receiver's registry is EMPTY: every valid answer below rides the batch payloads.
        every { repository.lookupVersion(any(), any(), any()) } returns null
        every { repository.existsId(any(), any()) } returns false
    }

    @Test
    fun `a pin the batch brings renders from the payload and probes the receiver's datasource - nothing stored`() {
        val rendered = slot<String>()
        val probedWorkspace = slot<UUID>()
        every { probe.probe(capture(probedWorkspace), DATASOURCE, capture(rendered), any(), any()) } returns
            SELECT_PROBED

        val validated =
            validation.validate(
                workspaceId,
                listOf(templatePayload(SELECT_BODY)),
                listOf(entry(DOCUMENT)),
            )

        val single = validated.single()
        assertAll(
            { validated.size shouldBe 1 },
            { single.bound.name shouldBe SET_NAME },
            { single.canonical.parameters.size shouldBe 2 },
            {
                val state = single.canonical.parameters[1].source
                state?.template?.id shouldBe TEMPLATE_ID
            },
            // Step 5 rendered the PAYLOAD through the engine; step 6 ran it on the TARGET
            // workspace's own datasource — the workspace as an argument, never the principal.
            { probedWorkspace.captured shouldBe workspaceId },
            { rendered.captured shouldBe SELECT_BODY },
        )
        verify { renderer wasNot Called }
        verify { statuses wasNot Called }
    }

    /**
     * #1245 — a selector may bind the org keys of the RECEIVER (P30): accepted where this deployment defines the key, and
     * refused before any probe where it does not. The overlay's validator used to judge every receiver by the shipped keys.
     */
    @Test
    fun `a selector binding an org key is judged by the receiver's own org tier`() {
        val body = SELECT_BODY.replace(" ORDER BY", " AND currency = :org_currency_code AND locale = :org_locale ORDER BY")
        val binds = slot<Map<String, Any?>>()
        every { probe.probe(any(), DATASOURCE, any(), capture(binds), any()) } returns SELECT_PROBED
        val configured = OrgContext.of("Dollar", "$", "01-01", "monday", "Asia/Dubai", locale = "ar-AE", currencyCode = "AED")

        val accepted = validationFor(configured).validate(workspaceId, listOf(templatePayload(body)), listOf(entry(DOCUMENT)))

        accepted.single().bound.name shouldBe SET_NAME
        binds.captured["org_currency_code"] shouldBe "AED"
        binds.captured["org_locale"] shouldBe "ar-AE"

        val refusal =
            shouldThrow<ParameterSetValidationException> {
                validation.validate(workspaceId, listOf(templatePayload(body)), listOf(entry(DOCUMENT)))
            }
        val failure = refusal.result.failures.single()
        failure.message shouldContain "org_currency_code"
        failure.code shouldBe ParameterErrorCodes.BIND_UNDECLARED
        verify(exactly = 1) { probe.probe(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a pin neither the batch brings nor the receiver holds refuses import missing_template`() {
        // The overlay delegates the not-found verdict to the receiver's own renderer — its
        // registry is empty, so the pin is TemplateNotFound and the §8.3 lens maps the code.
        every { renderer.lookup(workspaceId, TemplateRef(TEMPLATE_ID, 1)) } returns TemplateLookup.TemplateNotFound

        val refusal =
            shouldThrow<ParameterSetValidationException> {
                validation.validate(workspaceId, emptyList(), listOf(entry(DOCUMENT)))
            }

        val failure = refusal.result.failures.single()
        assertAll(
            { refusal.code shouldBe ParameterErrorCodes.IMPORT_MISSING_TEMPLATE },
            { failure.code shouldBe ParameterErrorCodes.IMPORT_MISSING_TEMPLATE },
        )
        verify { probe wasNot Called }
    }

    @Test
    fun `a payload that interpolates a parent refuses - the payload is scanned, not trusted`() {
        val refusal =
            shouldThrow<ParameterSetValidationException> {
                validation.validate(
                    workspaceId,
                    listOf(templatePayload(INTERPOLATING_BODY, POSTGRES)),
                    listOf(entry(PG_DOCUMENT)),
                )
            }

        val interpolated = refusal.result.failures.single()
        interpolated.code shouldBe "template.validation.parameter_interpolated"
    }

    /**
     * #1135 r3 F2 — the atomic receive judges the selector's whole pinned closure, the batch's own library versions
     * included: a library payload that tests `end_user_id` in a conditional, and separately one that interpolates it, is
     * `parameter_interpolated` before any probe — the reviewed tip scanned the selector's own body only, and both saved.
     *
     * #1135 r4 F2 — the same for the structural forms the r3 scanner missed: a switch on the name, a condition over an
     * alias of it, a macro parameter defaulted from it, and a list driven by it. On a69a5e30c each passed the batch.
     */
    @Test
    fun `a batch library that tests or interpolates end_user_id refuses the selector that imports it - before any probe`() {
        mapOf(
            "conditional" to "<#macro where><#if end_user_id??>1 = 1<#else>1 = 1</#if></#macro>",
            "interpolation" to "<#macro where>'\${end_user_id}' = '\${end_user_id}'</#macro>",
            "switch" to "<#macro where><#switch end_user_id!\"\"><#case \"x\">1 = 1<#break><#default>1 = 1</#switch></#macro>",
            "alias" to "<#macro where><#assign who = end_user_id!\"\"><#if who?has_content>1 = 1<#else>1 = 1</#if></#macro>",
            "macro default" to "<#macro where who=end_user_id!\"\"><#if who?has_content>1 = 1<#else>1 = 1</#if></#macro>",
            "list driver" to "<#macro where><#list (end_user_id!\"\")?split(\",\") as p>1 = 1<#sep> OR </#list></#macro>",
        ).forEach { (use, library) ->
            val refusal =
                shouldThrow<ParameterSetValidationException> {
                    validation.validate(
                        workspaceId,
                        listOf(libraryPayload(library, POSTGRES), importingPayload(POSTGRES)),
                        listOf(entry(PG_DOCUMENT)),
                    )
                }
            withClue(use) {
                refusal.result.failures.map { it.code } shouldBe listOf("template.validation.parameter_interpolated")
                refusal.result.failures
                    .single()
                    .details["parameter"] shouldBe "end_user_id"
            }
        }
        verify { probe wasNot Called }
    }

    @Test
    fun `a payload with a forbidden construct refuses before the overlay renders it - the import's scan runs first (302 pass F1)`() {
        // The renderer and the probe are STRICT mocks: a render before the refusal throws, which is
        // exactly what today's order did (the pass measured the <#ftl> header's parse-time burn).
        val refusal =
            shouldThrow<TemplateValidationException> {
                validation.validate(
                    workspaceId,
                    listOf(templatePayload("SELECT \${\"1\"?eval} AS n")),
                    listOf(entry(DOCUMENT)),
                )
            }
        refusal.result.failures
            .single()
            .code shouldBe "template.validation.dangerous_construct"
        verify { renderer wasNot Called }
        verify { probe wasNot Called }
    }

    @Test
    fun `a payload over the body cap refuses without being parsed - the cap keeps it away from the parser (302 pass F1)`() {
        val refusal =
            shouldThrow<TemplateValidationException> {
                validation.validate(
                    workspaceId,
                    listOf(templatePayload("SELECT 1 AS n -- " + "x".repeat(262_144))),
                    listOf(entry(DOCUMENT)),
                )
            }
        refusal.result.failures
            .single()
            .details["max_body_chars"] shouldBe 262_144
        verify { renderer wasNot Called }
    }

    @Test
    fun `a pin the receiver already holds validates through the production ports - the delegation arm`() {
        every { renderer.lookup(workspaceId, TemplateRef(TEMPLATE_ID, 1)) } returns TemplateLookup.Found(Dialect.POSTGRES)
        every { renderer.interpolatedParameters(workspaceId, TemplateRef(TEMPLATE_ID, 1), any(), any()) } returns emptyList()
        every { renderer.boundParameters(workspaceId, TemplateRef(TEMPLATE_ID, 1)) } returns emptyList()
        every { statuses.statusOf(workspaceId, TEMPLATE_ID, 1) } returns
            co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
        // Step 5's render for a STORED pin goes through the production probe (SelectorRunner's
        // render via the workspace engines) — the delegation arm under test.
        every { probe.render(workspaceId, TemplateRef(TEMPLATE_ID, 1), any()) } returns
            co.datapipelines.parameters
                .SelectorRender
                .Rendered(SELECT_BODY)
        val rendered = slot<String>()
        every { probe.probe(any(), PG_DATASOURCE, capture(rendered), any(), any()) } returns SELECT_PROBED

        val validated =
            validation.validate(
                workspaceId,
                // The batch brings NO templates — the pin resolves on the receiver's registry.
                emptyList(),
                listOf(entry(PG_DOCUMENT)),
            )

        assertAll(
            { validated.size shouldBe 1 },
            { rendered.captured shouldBe SELECT_BODY },
        )
    }

    /**
     * #1135 r5 F3 — the atomic receive checks the ARRIVING overlay: a selector on H2 whose batch library only binds
     * `:end_user_id` (the legal reader form on PostgreSQL) is refused `end_user_unsupported` before any probe; the batch's
     * own library is read, not the receiver's. A non-reader overlay on the same H2 datasource passes (the first case above).
     */
    @Test
    fun `an H2 selector whose batch library binds end_user_id is refused end_user_unsupported before any probe`() {
        val refusal =
            shouldThrow<ParameterSetValidationException> {
                validation.validate(
                    workspaceId,
                    listOf(libraryPayload("<#macro where>parent = :end_user_id</#macro>"), importingPayload()),
                    listOf(entry(DOCUMENT)),
                )
            }
        val refused = refusal.result.failures.single()
        assertAll(
            { refused.code shouldBe ParameterErrorCodes.END_USER_UNSUPPORTED },
            { refused.path shouldBe "parameters[1].source.datasource" },
            { refused.details["reason"] shouldBe "reads_end_user" },
        )
        verify { probe wasNot Called }
    }

    /**
     * #1135 r5 F3 — the overlay's default UNDECIDED is never read as clean: a receiver-held pin whose closure cannot be
     * read (here, the receiver's registry holds no body for it) on an H2 datasource is refused `undecided`, before any probe.
     */
    @Test
    fun `an H2 pin whose closure cannot be read is refused undecided - the overlay's default is never clean`() {
        every { renderer.lookup(workspaceId, TemplateRef(TEMPLATE_ID, 1)) } returns TemplateLookup.Found(Dialect.H2)
        every { renderer.interpolatedParameters(workspaceId, TemplateRef(TEMPLATE_ID, 1), any(), any()) } returns emptyList()
        every { renderer.boundParameters(workspaceId, TemplateRef(TEMPLATE_ID, 1)) } returns emptyList()
        every { statuses.statusOf(workspaceId, TEMPLATE_ID, 1) } returns co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
        val refusal =
            shouldThrow<ParameterSetValidationException> { validation.validate(workspaceId, emptyList(), listOf(entry(DOCUMENT))) }
        refusal.result.failures.map { it.code to it.details["reason"] } shouldBe
            listOf(ParameterErrorCodes.END_USER_UNSUPPORTED to "undecided")
        verify { probe wasNot Called }
    }

    private companion object {
        const val SET_NAME = "acme/sales/region_filters"
        const val TEMPLATE_ID = "acme/sales/states_of_country.sql"
        const val DATASOURCE = "transfer-e2e"

        /** #1135 r5 F3: a PostgreSQL datasource, for the cases that judge a rule other than the H2 one. */
        const val PG_DATASOURCE = "transfer-pg"
        const val H2 = "H2"
        const val POSTGRES = "POSTGRES"

        /** The rendered selector — no Freemarker left, an ORDER BY, `:country` bound as a bind. */
        const val SELECT_BODY =
            "SELECT state_code AS \"value\", state_name AS \"display_value\", FALSE AS \"is_default\"" +
                " FROM dim_state WHERE country_code IN (:country) ORDER BY state_name"
        const val INTERPOLATING_BODY =
            "SELECT state_code AS \"value\", state_name AS \"display_value\", FALSE AS \"is_default\"" +
                " FROM dim_state WHERE country = '\${country}' ORDER BY state_name"

        val SELECT_PROBED =
            SelectorProbeOutcome.Probed(
                listOf(
                    ColumnSchema("value", LogicalType.STRING),
                    ColumnSchema("display_value", LogicalType.STRING),
                    ColumnSchema("is_default", LogicalType.BOOLEAN),
                ),
                listOf(listOf("NY", "New York", false), listOf("CA", "California", false)),
            )

        const val LIBRARY_ID = "promo/lib/where.sql"

        /** #1135 r3 F2: a library the selector payload imports, brought by the same batch. */
        fun libraryPayload(
            body: String,
            dialect: String = H2,
        ) = JsonNodeFactory.instance
            .objectNode()
            .put("id", LIBRARY_ID)
            .put("version", 1)
            .put("type", "sql")
            .put("dialect", dialect)
            .put("display_name", "where")
            .put("description", "a library")
            .put("is_library", true)
            .put("body", body)

        /** #1135 r3 F2: the pinned selector, importing [LIBRARY_ID] and calling its macro. */
        fun importingPayload(dialect: String = H2) =
            templatePayload(
                "SELECT 'NY' AS value, 'New York' AS display_value, FALSE AS is_default WHERE <@w.where/> ORDER BY 1",
                dialect,
            ).also {
                it
                    .putArray("imports")
                    .addObject()
                    .put("id", LIBRARY_ID)
                    .put("version", 1)
                    .put("alias", "w")
            }

        /** The batch's §21.4 template entry, exactly the fields the overlay reads. */
        fun templatePayload(
            body: String,
            dialect: String = H2,
        ) = JsonNodeFactory.instance
            .objectNode()
            .put("id", TEMPLATE_ID)
            .put("version", 1)
            .put("type", "sql")
            .put("dialect", dialect)
            .put("display_name", "states")
            .put("description", "the pinned selector")
            .put("body", body)

        val DOCUMENT =
            """
            {
              "name": "$SET_NAME",
              "display_name": "Region filters",
              "description": "promotion receive",
              "parameters": [
                {
                  "name": "country", "label": "Country", "type": "STRING", "kind": "SELECT",
                  "cardinality": "MULTI", "required": true,
                  "source": {"constants": [{"value": "US", "display_value": "United States"}]}
                },
                {
                  "name": "state", "label": "State", "type": "STRING", "kind": "SELECT", "required": true,
                  "source": {"template": {"id": "$TEMPLATE_ID", "version": 1}, "datasource": "$DATASOURCE"},
                  "depends_on": ["country"]
                }
              ]
            }
            """.trimIndent()

        /** [DOCUMENT] with its template picker on [PG_DATASOURCE]. */
        val PG_DOCUMENT = DOCUMENT.replace("\"datasource\": \"$DATASOURCE\"", "\"datasource\": \"$PG_DATASOURCE\"")

        fun entry(document: String) =
            ParameterSetPromotion
                .Bound(
                    UUID.randomUUID(),
                    SET_NAME,
                    1,
                    "b3a6e0dad1f5b9f0e2a1c9d8e7f6a5b4c3d2e1f0a9b8c7d6e5f4a3b2c1d0e9f8a",
                    null,
                    ParameterSetReader().readOrThrow(ParameterSetJson.mapper.readTree(document)).body,
                )
    }
}
