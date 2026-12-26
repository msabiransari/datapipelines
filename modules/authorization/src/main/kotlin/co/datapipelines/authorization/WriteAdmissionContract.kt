package co.datapipelines.authorization

import java.math.BigDecimal
import java.time.Instant
import java.util.Arrays
import java.util.HexFormat
import java.util.UUID

/** 32-byte digest value with unsigned byte ordering and constant-time equality. */
class Digest32 private constructor(
    private val raw: ByteArray,
) : Comparable<Digest32> {
    /** Returns a defensive copy of the 32 digest bytes. */
    fun bytes(): ByteArray = raw.copyOf()

    /** Lowercase hexadecimal representation (64 hex chars). */
    fun hex(): String = HexFormat.of().formatHex(raw)

    override fun compareTo(other: Digest32): Int = Arrays.compareUnsigned(raw, other.raw)

    override fun equals(other: Any?): Boolean = this === other || (other is Digest32 && raw.contentEquals(other.raw))

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = "Digest32(${hex().take(PREVIEW_HEX_CHARS)}...)"

    companion object {
        const val BYTE_LENGTH = 32
        private const val PREVIEW_HEX_CHARS = 12

        fun of(bytes: ByteArray): Digest32 {
            require(bytes.size == BYTE_LENGTH) { "Digest32 requires exactly $BYTE_LENGTH bytes, got ${bytes.size}" }
            return Digest32(bytes.copyOf())
        }

        fun fromHex(hex: String): Digest32 {
            require(hex.length == BYTE_LENGTH * 2) { "Digest32 hex requires ${BYTE_LENGTH * 2} characters" }
            return Digest32(HexFormat.of().parseHex(hex))
        }
    }
}

/** Admission lifecycle states persisted in `write_admissions.state`. */
enum class WriteAdmissionState(
    val wire: String,
) {
    ADMITTED("admitted"),
    COMMITTED("committed"),
    REFUSED("refused"),
    CANCELLED("cancelled"),
    ;

    val isTerminal: Boolean get() = this != ADMITTED

    companion object {
        private val BY_WIRE = entries.associateBy(WriteAdmissionState::wire)

        fun fromWire(value: String): WriteAdmissionState = requireNotNull(BY_WIRE[value]) { "Unsupported write admission state: $value" }
    }
}

/** Admitted caller kinds for protected writes (F01 enum minus anonymous and scheduler). */
enum class WriteCallerKind(
    val wire: String,
) {
    HUMAN("human"),
    DELEGATED("delegated"),
    SERVICE("service"),
    AUTOMATION("automation"),
    PROMOTION_PEER("promotion_peer"),
    MAINTENANCE("maintenance"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(WriteCallerKind::wire)
        val REJECTED_CALLERS = setOf("anonymous", "scheduler")

        fun fromWire(value: String): WriteCallerKind {
            require(value !in REJECTED_CALLERS) { "Caller kind '$value' cannot authorize a write admission" }
            return requireNotNull(BY_WIRE[value]) { "Unsupported write caller kind: $value" }
        }
    }
}

/** Subject kind persisted in `write_admissions.subject_kind`. */
enum class WriteSubjectKind(
    val wire: String,
) {
    HUMAN("human"),
    SERVICE("service"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(WriteSubjectKind::wire)

        fun fromWire(value: String): WriteSubjectKind = requireNotNull(BY_WIRE[value]) { "Unsupported write subject kind: $value" }
    }
}

/** F01 channel enum persisted in `write_admissions.channel`. */
enum class WriteChannel(
    val wire: String,
) {
    SCREEN("screen"),
    REST("rest"),
    MCP("mcp"),
    AGENT("agent"),
    JOB("job"),
    PEER("peer"),
    INTERNAL("internal"),
    PROTOCOL("protocol"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(WriteChannel::wire)

        fun fromWire(value: String): WriteChannel = requireNotNull(BY_WIRE[value]) { "Unsupported write channel: $value" }
    }
}

/** F01 scope enum without `none`, persisted in `write_admissions.scope`. */
enum class WriteScopeKind(
    val wire: String,
) {
    SYSTEM("system"),
    WORKSPACE("workspace"),
    BUSINESS("business"),
    TENANT("tenant"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(WriteScopeKind::wire)

        fun fromWire(value: String): WriteScopeKind {
            require(value != "none") { "Scope 'none' is not permitted for write admission" }
            return requireNotNull(BY_WIRE[value]) { "Unsupported write scope: $value" }
        }
    }
}

/** Stable fence dimensions keyed on the trusted side across revision changes. */
enum class FenceDimension(
    val wire: String,
) {
    CLIENT("client"),
    PRINCIPAL("principal"),
    ACTOR("actor"),
    SESSION("session"),
    GRANT("grant"),
    OPERATION_BINDING("operation_binding"),
    DELEGATION("delegation"),
    UPSTREAM_AUTHORITY("upstream_authority"),

    /** One System approval of an exact origin and return (#1338): every lineage that entered through it. */
    ENTRY_APPROVAL("entry_approval"),
}

/** Trusted stable target for deriving a domain-separated HMAC fence key. */
data class FenceTarget(
    val authorityNamespace: String,
    val dimension: FenceDimension,
    val stableIds: List<String>,
) {
    init {
        require(authorityNamespace.isNotBlank()) { "authorityNamespace must not be blank" }
        require(stableIds.isNotEmpty()) { "stableIds must not be empty" }
        require(stableIds.all { it.isNotBlank() }) { "stableIds must not contain blank elements" }
    }
}

/** Persisted row of `write_fences`. */
data class WriteFence(
    val fenceKey: Digest32,
    val epoch: Long,
    val closed: Boolean,
    val transitionId: UUID?,
) {
    init {
        require(epoch >= 1L) { "epoch must be >= 1" }
        require((closed && transitionId != null) || (!closed && transitionId == null)) {
            "transitionId must be present iff fence is closed"
        }
    }
}

/** Typed canonical value tree for deterministic command digesting (no duplicate object keys). */
sealed interface CanonicalValue {
    data object Null : CanonicalValue

    data class Bool(
        val value: Boolean,
    ) : CanonicalValue

    data class Integer(
        val value: Long,
    ) : CanonicalValue

    data class Decimal(
        val value: BigDecimal,
    ) : CanonicalValue {
        /** Canonical plain decimal form so equal numeric decimals hash identically. */
        fun canonicalText(): String {
            val stripped = value.stripTrailingZeros()
            return if (stripped.compareTo(BigDecimal.ZERO) == 0) "0" else stripped.toPlainString()
        }
    }

    data class Text(
        val value: String,
    ) : CanonicalValue

    class Bytes(
        bytes: ByteArray,
    ) : CanonicalValue {
        private val raw: ByteArray = bytes.copyOf()

        fun copyBytes(): ByteArray = raw.copyOf()

        override fun equals(other: Any?): Boolean = this === other || (other is Bytes && raw.contentEquals(other.raw))

        override fun hashCode(): Int = raw.contentHashCode()
    }

    data class Timestamp(
        val value: Instant,
    ) : CanonicalValue

    data class Array(
        val elements: List<CanonicalValue>,
    ) : CanonicalValue

    data class Obj(
        val entries: Map<String, CanonicalValue>,
    ) : CanonicalValue {
        companion object {
            val EMPTY = Obj(emptyMap())

            /** Builds an object while rejecting duplicate keys explicitly. */
            fun of(vararg pairs: Pair<String, CanonicalValue>): Obj {
                val map = LinkedHashMap<String, CanonicalValue>(pairs.size)
                for ((key, value) in pairs) {
                    require(key !in map) { "Duplicate canonical object key: $key" }
                    map[key] = value
                }
                return Obj(map)
            }
        }
    }
}

/** Verified live authority and version pins bound at write admission. */
data class WriteAuthorityContext(
    val callerKind: WriteCallerKind,
    val callerId: String,
    val clientId: String,
    val subjectId: String,
    val subjectKind: WriteSubjectKind,
    val acting: Boolean,
    val actorId: String?,
    val channel: WriteChannel,
    val audience: String,
    val scope: WriteScopeKind,
    val tenantId: String?,
    val workspaceId: String?,
    val resourceWorkspaceId: String,
    val datasourceId: String,
    val operationId: String,
    val version: Int,
    val resourceId: String,
    val resourceVersion: Int,
    val policyId: String,
    val policyVersion: Int,
    val roleId: String,
    val action: String,
    val grantRevision: Long,
    val sid: UUID?,
    val sessionRevision: Long?,
    val contextRevision: Long?,
    /**
     * The OAuth grant this context was built from (#1239 §A.4); null for every other caller and on a context read back from
     * its row. It is excluded from the command identity, so an equivalent fresh credential replays the same command.
     */
    val oauthGrant: OauthGrantReference? = null,
) {
    init {
        validateRequiredFields()
        validateScope()
        validateSubjectAndSession()
        validateActing()
        validateCallerBinding()
    }

    private fun validateRequiredFields() {
        require(callerId.isNotBlank() && clientId.isNotBlank() && subjectId.isNotBlank()) { "Identity fields must not be blank" }
        require(audience.isNotBlank() && resourceWorkspaceId.isNotBlank() && datasourceId.isNotBlank()) {
            "Target binding fields must not be blank"
        }
        require(
            operationId.isNotBlank() && resourceId.isNotBlank() && policyId.isNotBlank() &&
                roleId.isNotBlank() && action.isNotBlank(),
        ) { "Operation and policy pin fields must not be blank" }
        require(version >= 1 && resourceVersion >= 1 && policyVersion >= 1 && grantRevision >= 1L) {
            "Versions and grant revision must be positive"
        }
    }

    private fun validateScope() {
        when (scope) {
            WriteScopeKind.TENANT -> {
                require(!tenantId.isNullOrBlank() && workspaceId == null) { "Tenant scope requires tenantId and forbids workspaceId" }
            }

            WriteScopeKind.WORKSPACE -> {
                require(!workspaceId.isNullOrBlank() && tenantId == null) { "Workspace scope requires workspaceId and forbids tenantId" }
            }

            WriteScopeKind.BUSINESS, WriteScopeKind.SYSTEM -> {
                require(tenantId == null && workspaceId == null) { "${scope.wire} scope forbids tenantId and workspaceId" }
            }
        }
    }

    private fun validateSubjectAndSession() {
        when (subjectKind) {
            WriteSubjectKind.HUMAN -> {
                require(sid != null && sessionRevision != null && contextRevision != null) {
                    "Human subjects require sid, sessionRevision, and contextRevision"
                }
                require(sessionRevision >= 1L && contextRevision >= 1L) {
                    "Session and context revisions must be positive"
                }
            }

            WriteSubjectKind.SERVICE -> {
                require(sid == null && sessionRevision == null && contextRevision == null) {
                    "Service subjects must not carry sid, sessionRevision, or contextRevision"
                }
            }
        }
    }

    private fun validateActing() {
        val validActing =
            if (acting) {
                !actorId.isNullOrBlank() && actorId != subjectId &&
                    subjectKind == WriteSubjectKind.HUMAN &&
                    callerKind in ACTING_CALLER_KINDS
            } else {
                actorId == null
            }
        require(validActing) { "Invalid acting authority combination" }
    }

    private fun validateCallerBinding() {
        when (callerKind) {
            WriteCallerKind.HUMAN -> {
                require(subjectKind == WriteSubjectKind.HUMAN) { "Human caller requires human subject" }
                val expectedCaller = if (acting) actorId else subjectId
                require(callerId == expectedCaller) { "Human callerId must match actorId when acting or subjectId otherwise" }
            }

            WriteCallerKind.DELEGATED -> {
                require(subjectKind == WriteSubjectKind.HUMAN) { "Delegated caller requires human subject" }
                require(callerId != subjectId && callerId != actorId) {
                    "Delegated caller must authenticate separately from human subject and actor"
                }
            }

            WriteCallerKind.SERVICE,
            WriteCallerKind.AUTOMATION,
            WriteCallerKind.PROMOTION_PEER,
            WriteCallerKind.MAINTENANCE,
            -> {
                require(subjectKind == WriteSubjectKind.SERVICE && callerId == subjectId && !acting) {
                    "Non-human caller requires matching service subject and cannot act"
                }
            }
        }
    }

    private companion object {
        val ACTING_CALLER_KINDS = setOf(WriteCallerKind.HUMAN, WriteCallerKind.DELEGATED)
    }
}

/** Input command for admitting one authorized write. */
data class WriteAdmissionCommand(
    val authority: WriteAuthorityContext,
    val retryKey: String,
    val method: String,
    val concreteTarget: String,
    val inputs: CanonicalValue.Obj = CanonicalValue.Obj.EMPTY,
    val payload: CanonicalValue? = null,
    val deadline: Instant,
    val fenceTargets: Set<FenceTarget>,
) {
    init {
        require(retryKey.isNotBlank() && retryKey.length <= MAX_RETRY_KEY_LENGTH) { "retryKey must be 1..$MAX_RETRY_KEY_LENGTH chars" }
        require(method.isNotBlank()) { "method must not be blank" }
        require(concreteTarget.isNotBlank()) { "concreteTarget must not be blank" }
        require(fenceTargets.isNotEmpty()) { "fenceTargets must not be empty" }
    }

    companion object {
        const val MAX_RETRY_KEY_LENGTH = 256
    }
}

/** Immutable admission row plus its locked fence epochs at admission. */
data class WriteAdmissionRecord(
    val decisionId: UUID,
    val commandId: Digest32,
    val commandDigest: Digest32,
    val admittedAt: Instant,
    val deadlineAt: Instant,
    val state: WriteAdmissionState,
    val receiptRef: UUID?,
    val settledAt: Instant?,
    val authority: WriteAuthorityContext,
    val fenceEpochs: Map<Digest32, Long>,
) {
    init {
        require(deadlineAt.isAfter(admittedAt)) { "deadlineAt must be after admittedAt" }
        when (state) {
            WriteAdmissionState.ADMITTED -> {
                require(receiptRef == null && settledAt == null) { "Admitted row must omit receiptRef and settledAt" }
            }

            WriteAdmissionState.COMMITTED, WriteAdmissionState.REFUSED -> {
                require(receiptRef != null && settledAt != null) { "Committed or refused row requires receiptRef and settledAt" }
            }

            WriteAdmissionState.CANCELLED -> {
                require(receiptRef == null && settledAt != null) { "Cancelled row requires null receiptRef and non-null settledAt" }
            }
        }
    }
}

/** Typed result of attempting write admission. */
sealed interface WriteAdmissionOutcome {
    data class Admitted(
        val record: WriteAdmissionRecord,
        val replayed: Boolean,
    ) : WriteAdmissionOutcome

    data class Conflict(
        val code: String = "application.conflict",
        val reason: String,
    ) : WriteAdmissionOutcome

    data class Denied(
        val code: String = "application.not_allowed",
        val reason: String,
    ) : WriteAdmissionOutcome

    data class Unavailable(
        val code: String = "application.unavailable",
        val reason: String,
    ) : WriteAdmissionOutcome

    data class InvalidInput(
        val code: String = "application.invalid_input",
        val reason: String,
    ) : WriteAdmissionOutcome
}

/** Typed result of closing a set of authority fences. */
sealed interface WriteCloseOutcome {
    data class Closed(
        val transitionId: UUID,
        val advancedEpochs: Map<Digest32, Long>,
        val unsettledDecisionIds: Set<UUID>,
    ) : WriteCloseOutcome

    data class Conflict(
        val code: String = "application.conflict",
        val reason: String,
    ) : WriteCloseOutcome

    data class Denied(
        val code: String = "application.not_allowed",
        val reason: String,
    ) : WriteCloseOutcome

    data class Unavailable(
        val code: String = "application.unavailable",
        val reason: String,
    ) : WriteCloseOutcome
}

/** Verdict from the transactional live-authority port. */
sealed interface LiveAuthorityVerdict {
    data class Current(
        val derivedFenceTargets: Set<FenceTarget>,
    ) : LiveAuthorityVerdict

    data class Stale(
        val reason: String,
    ) : LiveAuthorityVerdict

    data class Denied(
        val reason: String,
    ) : LiveAuthorityVerdict

    data class Unavailable(
        val reason: String,
    ) : LiveAuthorityVerdict
}

/**
 * Transactional live-authority port evaluated on the active metadata transaction's bound JDBC connection.
 * F02a ships no production implementation or permissive fallback.
 */
interface LiveWriteAuthority {
    /** Verifies live grant/session/context/actor state and re-derives the complete fence set under lock. */
    fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict

    /** Rechecks live access at dispatch, on retry, before irreversible steps, and before receipt disclosure. */
    fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict

    /** Optional transactional invalidation hook executed inside close before commit. */
    fun invalidateOnClose(
        transitionId: UUID,
        advancedEpochs: Map<Digest32, Long>,
    ) = Unit
}
