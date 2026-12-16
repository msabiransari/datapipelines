package co.datapipelines.executor

import java.util.UUID

/** The two kinds of stored caller result (#1288), and the value `execution_result_references.kind` holds for each. */
enum class ResultReferenceKind {
    /** Content one execution owns: `dp:result:<execution id>`. */
    EXECUTION_SPECIFIC,

    /** One immutable fill several executions may be bound to: `dp:cache:{<digest>}:<fill id>`. */
    REUSABLE,
}

/** A version 1 identity digest: exactly 64 lowercase hexadecimal characters (SHA-256). */
@JvmInline
value class ResultDigest(
    val hex: String,
) {
    init {
        require(hex.length == HEX_LENGTH && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
            "not a result digest: expected $HEX_LENGTH lowercase hexadecimal characters"
        }
    }

    override fun toString(): String = hex

    companion object {
        const val HEX_LENGTH = 64
    }
}

/**
 * Where one caller result's content lives (#1288): the only thing a [ResultStore] reads, writes or deletes by.
 *
 * Two variants, never convertible into each other. An execution id says where that execution's OWN content would be
 * ([ExecutionSpecific]); it can never name shared content, because a [Reusable] fill is found only through the binding
 * stored with the execution ([ExecutionResultReferences]). Code that holds nothing but an execution id therefore
 * cannot read, or delete, another execution's bytes.
 *
 * A reference is server-side only: no route, tool argument or header carries a locator, and [parse] exists for what
 * the server itself persisted.
 */
sealed interface ResultReference {
    /** The base key; the store appends its own suffixes. Logged and persisted by the server, never sent to a client. */
    val locator: String

    val kind: ResultReferenceKind

    /**
     * The id the workspace's capacity charge is filed under: the execution's own, or the fill's. A fill outlives the
     * run that produced it, so its charge never names that run.
     */
    val contentId: UUID

    /** The content of exactly one execution. Mutations, diagnostics, drafts, probes and every run by default. */
    data class ExecutionSpecific(
        val executionId: UUID,
    ) : ResultReference {
        override val locator: String get() = "$EXECUTION_PREFIX$executionId"
        override val kind: ResultReferenceKind get() = ResultReferenceKind.EXECUTION_SPECIFIC
        override val contentId: UUID get() = executionId
    }

    /** One immutable fill. The braces are the Redis hash tag, so a fill and its slot's pointer share one cluster slot. */
    data class Reusable(
        val digest: ResultDigest,
        val fillId: UUID,
    ) : ResultReference {
        override val locator: String get() = "${slotKey(digest)}:$fillId"
        override val kind: ResultReferenceKind get() = ResultReferenceKind.REUSABLE
        override val contentId: UUID get() = fillId
    }

    companion object {
        const val EXECUTION_PREFIX = "dp:result:"
        const val REUSABLE_PREFIX = "dp:cache:"
        private const val POINTER_SUFFIX = "current"
        private const val LEASE_SUFFIX = "lease"

        private fun slotKey(digest: ResultDigest) = "$REUSABLE_PREFIX{${digest.hex}}"

        /** The pointer naming a slot's current fill. A pointer is not a reference: nothing is ever bound to it. */
        fun currentPointer(digest: ResultDigest): String = "${slotKey(digest)}:$POINTER_SUFFIX"

        /** The mirrored lease of the slot's producer (#1289). */
        fun leaseKey(digest: ResultDigest): String = "${slotKey(digest)}:$LEASE_SUFFIX"

        /**
         * Reads a persisted [locator] back, whole: an unknown prefix, a missing brace, upper-case or short hex, a
         * non-canonical UUID, the slot's pointer and any trailing text are all refused.
         *
         * @throws IllegalArgumentException when [locator] is not exactly one of the two forms.
         */
        fun parse(locator: String): ResultReference =
            requireNotNull(parseExecutionSpecific(locator) ?: parseReusable(locator)) { "not a result locator" }

        private fun parseExecutionSpecific(locator: String): ResultReference? =
            locator
                .takeIf { it.startsWith(EXECUTION_PREFIX) }
                ?.let { canonicalUuid(it.substring(EXECUTION_PREFIX.length)) }
                ?.let(::ExecutionSpecific)

        private fun parseReusable(locator: String): ResultReference? =
            REUSABLE_LOCATOR.matchEntire(locator)?.let { match ->
                val (digest, fill) = match.destructured
                canonicalUuid(fill)?.let { Reusable(ResultDigest(digest), it) }
            }

        private fun canonicalUuid(text: String): UUID? = runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text }

        private val REUSABLE_LOCATOR = Regex("dp:cache:\\{([0-9a-f]{64})}:([0-9a-f-]{36})")
    }
}
