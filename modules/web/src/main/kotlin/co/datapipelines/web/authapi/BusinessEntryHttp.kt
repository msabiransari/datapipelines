package co.datapipelines.web.authapi

import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.ClientEntryBindCommand
import co.datapipelines.application.registry.ClientEntryEndCommand
import co.datapipelines.application.registry.ClientEntryView
import co.datapipelines.application.registry.EntryPage
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import com.fasterxml.jackson.databind.JsonNode
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import java.util.UUID

/**
 * The entry variant of the Business client item route (#1338): `GET` lists the client's entry bindings and `PUT` binds or
 * ends one. The controller has already checked `clients.manage`, the verified Business caller and same origin.
 */
internal class BusinessEntryHttp(
    private val service: BusinessAuthRegistryService,
) {
    fun list(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        val cursor = request.getParameterValues(CURSOR)
        if (request.parameterMap.keys.any { it != CURSOR } || (cursor != null && cursor.size != 1)) {
            return EntryHttp.invalid(CODE, "invalid_parameter", "The only parameter is cursor")
        }
        return EntryHttp.respond(service.listClientEntries(caller, clientId, cursor?.single()), ::serialize)
    }

    fun command(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        body: RegistryItemBody,
        idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        EntryHttp.commandHeaderRefusal(request, idempotencyKey, CODE)?.let { return it }
        return when (EntryHttp.actionOf(body, FIELDS)) {
            BIND -> bindOf(body.tree, idempotencyKey)?.let { EntryHttp.respond(service.bindClientEntry(caller, clientId, it), ::serialize) }
            END -> endOf(body.tree, idempotencyKey)?.let { EntryHttp.respond(service.endClientEntry(caller, clientId, it), ::serialize) }
            else -> null
        } ?: EntryHttp.invalid(CODE, "invalid_entry_command", "Invalid, missing or unknown fields for this entry action")
    }

    private fun bindOf(
        body: JsonNode,
        idempotencyKey: String?,
    ): ClientEntryBindCommand? {
        val clientRevision = EntryHttp.revision(body, "expected_client_revision")
        val approvalId = EntryHttp.uuid(body, "approval_id")
        val approvalRevision = EntryHttp.revision(body, "expected_approval_revision")
        val bindingId = EntryHttp.uuid(body, "provider_binding_id")
        val audience = EntryHttp.text(body, "audience")
        val tenant = EntryHttp.nullableUuid(body, "fixed_tenant_id") as? EntryHttp.Field.Value
        val sibling = EntryHttp.nullableUuid(body, "sibling_entry_id") as? EntryHttp.Field.Value
        val siblingRevision = EntryHttp.nullableRevision(body, "expected_sibling_revision") as? EntryHttp.Field.Value
        val missing =
            listOf(clientRevision, approvalId, approvalRevision, bindingId, audience, tenant, sibling, siblingRevision).any { it == null }
        return if (missing) {
            null
        } else {
            ClientEntryBindCommand(
                expectedClientRevision = requireNotNull(clientRevision),
                approvalId = requireNotNull(approvalId),
                expectedApprovalRevision = requireNotNull(approvalRevision),
                providerBindingId = requireNotNull(bindingId),
                audience = requireNotNull(audience),
                fixedTenantId = tenant?.value,
                siblingEntryId = sibling?.value,
                expectedSiblingRevision = siblingRevision?.value,
                idempotencyKey = idempotencyKey,
            )
        }
    }

    private fun endOf(
        body: JsonNode,
        idempotencyKey: String?,
    ): ClientEntryEndCommand? {
        val clientRevision = EntryHttp.revision(body, "expected_client_revision")
        val entryId = EntryHttp.uuid(body, "entry_id")
        val entryRevision = EntryHttp.revision(body, "expected_entry_revision")
        val reason = EntryHttp.text(body, "reason")
        return if (listOf(clientRevision, entryId, entryRevision, reason).any { it == null }) {
            null
        } else {
            ClientEntryEndCommand(
                requireNotNull(clientRevision),
                requireNotNull(entryId),
                requireNotNull(entryRevision),
                requireNotNull(reason),
                idempotencyKey,
            )
        }
    }

    private fun serialize(value: Any?): Any? =
        when (value) {
            is ClientEntryView -> EntryHttp.entryRow(value)
            is EntryPage<*> -> EntryHttp.pageOf(value) { EntryHttp.entryRow(it as ClientEntryView) }
            else -> value
        }

    private companion object {
        const val CODE = BusinessRequestAuthorizer.CODE_INVALID_INPUT
        const val CURSOR = "cursor"
        const val BIND = "bind"
        const val END = "end"

        /** The exact fields of each entry action besides `action` (#1338). */
        val FIELDS =
            mapOf(
                BIND to
                    setOf(
                        "expected_client_revision",
                        "approval_id",
                        "expected_approval_revision",
                        "provider_binding_id",
                        "audience",
                        "fixed_tenant_id",
                        "sibling_entry_id",
                        "expected_sibling_revision",
                    ),
                END to setOf("expected_client_revision", "entry_id", "expected_entry_revision", "reason"),
            )
    }
}
