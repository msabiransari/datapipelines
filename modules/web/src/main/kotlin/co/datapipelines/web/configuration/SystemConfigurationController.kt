package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAnswer
import co.datapipelines.application.configuration.ConfigurationCaller
import co.datapipelines.application.configuration.ConfigurationCommands
import co.datapipelines.application.configuration.ConfigurationRequest
import co.datapipelines.application.configuration.ConfigurationStatus
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.web.api.CorrelationId
import co.datapipelines.web.api.currentPrincipal
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.io.InputStream
import java.util.UUID

/**
 * The administration of the installation's managed settings (#1365, record §4): six operations of the command service and
 * the status of the fleet, under `/api/system/v1/admin/configuration`. Each route declares [Permission.CONFIGURATION_MANAGE]
 * (a live System super admin with current MFA, interactive session only, no workspace needed), and the service asks the same
 * person's live authority again inside its own transaction before it says anything about the installation. A save decides
 * that authority under the configuration lock, so a demotion committed while it waited refuses it. Both mutations require
 * the session's CSRF token and a same-origin request. Every answer is `no-store`.
 */
@RestController
@RequestMapping(SystemConfigurationController.BASE)
class SystemConfigurationController(
    private val commands: ServerConfigurationCommands,
    private val access: ConfigurationSessionAccess,
    private val status: ConfigurationStatus,
    private val sameOriginGuard: SameOriginGuard,
) {
    @GetMapping("/catalog")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun catalog(): ResponseEntity<Any> = call(tagged = true) { service, request -> service.catalog(request) }

    @GetMapping("/values")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun values(): ResponseEntity<Any> = call(tagged = true) { service, request -> service.values(request) }

    /** The status reader reads the fleet in a transaction of its own, so the caller is authorized before it, once. */
    @GetMapping("/status")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun status(): ResponseEntity<Any> {
        access.refusalNow(currentPrincipal())?.let { return ConfigurationHttpAnswers.denied(it) }
        return try {
            ConfigurationHttpAnswers.status(status.read())
        } catch (
            // A storage failure may quote a stored value, so it reaches the operator's log and never the answer.
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            ConfigurationStorageLog.statusFailed(failure)
            ConfigurationHttpAnswers.unavailable()
        }
    }

    @PostMapping("/preview")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun preview(request: HttpServletRequest): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val ifMatch = ifMatch(request)
        val proposal = proposal(request.inputStream)
        return call(tagged = false) { service, caller -> service.preview(caller, ifMatch, proposal) }
    }

    @PutMapping("/values")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun save(request: HttpServletRequest): ResponseEntity<Any> {
        sameOriginGuard.requireSameOrigin(request)
        val ifMatch = ifMatch(request)
        val operation = single(request.getHeaders(IDEMPOTENCY_KEY).toList())
        val proposal = proposal(request.inputStream)
        return call(tagged = true) { service, caller -> service.save(caller, ifMatch, operation, proposal) }
    }

    @GetMapping("/history")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun history(request: HttpServletRequest): ResponseEntity<Any> {
        val limit = request.getParameterValues(LIMIT)?.toList()
        val cursor = request.getParameterValues(CURSOR)?.toList()
        // A limit that is not one whole number, and a repeated cursor, are refused as the service refuses them.
        val size = limit?.let { single(it)?.toIntOrNull() ?: INVALID_LIMIT }
        val from = cursor?.let { single(it) ?: INVALID_CURSOR }
        return call(tagged = false) { service, caller -> service.history(caller, size, from) }
    }

    /** A revision that is not a positive decimal number names no revision of any generation: 404, after authority. */
    @GetMapping("/history/{revision}")
    @RequiredScope(Permission.CONFIGURATION_MANAGE)
    fun historyDetail(
        @PathVariable revision: String,
    ): ResponseEntity<Any> {
        val number = revision.takeIf(REVISION::matches)?.toLongOrNull() ?: NO_REVISION
        return call(tagged = true) { service, caller -> service.historyDetail(caller, number) }
    }

    private fun call(
        tagged: Boolean,
        operation: (ConfigurationCommands, ConfigurationRequest) -> ConfigurationAnswer,
    ): ResponseEntity<Any> {
        val principal = currentPrincipal()
        val decided = access.of(principal)
        val request = ConfigurationRequest(ConfigurationCaller.Session(principal.userId), correlation())
        val result = operation(commands.over(decided.access), request)
        return ConfigurationHttpAnswers.answer(result, { decided.denial }, tagged)
    }

    /** The request's own correlation ID, which its failure row and its answer share. */
    private fun correlation(): UUID = CorrelationId.currentUuid() ?: UUID.randomUUID()

    private fun ifMatch(request: HttpServletRequest): List<String> = request.getHeaders(IF_MATCH).toList()

    private fun single(values: List<String>): String? = values.singleOrNull()

    /**
     * At most [MAX_PROPOSAL_BYTES] bytes, counted as they arrive whatever the declared length or encoding of the transfer. A
     * longer body is never materialized: it is given to the service as no proposal, which refuses it as malformed.
     */
    private fun proposal(input: InputStream): ByteArray {
        val bytes = input.readNBytes(MAX_PROPOSAL_BYTES + 1)
        return if (bytes.size > MAX_PROPOSAL_BYTES) ByteArray(0) else bytes
    }

    companion object {
        const val BASE = "/api/system/v1/admin/configuration"

        /** 64 KiB, whitespace included (#1365 A2). */
        const val MAX_PROPOSAL_BYTES = 64 * 1024

        private const val IF_MATCH = "If-Match"
        private const val IDEMPOTENCY_KEY = "Idempotency-Key"
        private const val LIMIT = "limit"
        private const val CURSOR = "cursor"
        private const val INVALID_LIMIT = 0
        private const val INVALID_CURSOR = "!"
        private const val NO_REVISION = 0L
        private val REVISION = Regex("[1-9][0-9]{0,18}")
    }
}
