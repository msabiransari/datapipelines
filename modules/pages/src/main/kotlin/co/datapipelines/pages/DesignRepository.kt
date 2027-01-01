package co.datapipelines.pages

import java.util.UUID

/** A design address always includes the authenticated workspace, even for a globally unique object ID. */
data class DesignAddress(
    val workspaceId: UUID,
    val kind: DesignKind,
    val id: UUID,
)

/** Identity and selection read from the same snapshot as a version. */
data class DesignHead(
    val address: DesignAddress,
    val name: String,
    val revision: Long,
    val currentVersion: Int?,
)

/** The private lifecycle of a version. Discard retains the immutable release for restore. */
enum class DesignStatus { DRAFT, RELEASED, DISCARDED }

/** A materialized version. The digest covers the canonical body, including any saved sample. */
class DesignVersion(
    val head: DesignHead,
    val version: Int,
    val status: DesignStatus,
    val schemaFormat: Int,
    val digest: String,
    canonical: ByteArray,
    pins: List<DesignPin>,
    requirements: List<FieldRequirement>,
) {
    private val bytes = canonical.copyOf()
    val canonical: ByteArray get() = bytes.copyOf()
    val pins: List<DesignPin> = java.util.List.copyOf(pins)
    val requirements: List<FieldRequirement> = java.util.List.copyOf(requirements)
}

/** The two preconditions of an addressed lifecycle command, including an unchanged selection. */
data class ExpectedDesign(
    val version: Int,
    val digest: String,
    val revision: Long,
)

/** The metadata repository participates in the caller's transaction. Staged bodies never enter ordinary reads. */
interface DesignRepository {
    fun find(
        address: DesignAddress,
        version: Int,
    ): DesignVersion?

    /** Lock the permanent identity before checking either the draft hash or the expected revision. */
    fun lock(address: DesignAddress): DesignHead?

    /** An absent expected digest creates a draft only when there is none. */
    fun saveDraft(
        address: DesignAddress,
        candidate: CompileResult.Compiled,
        expectedDigest: String?,
        actor: UUID,
    ): DesignHead

    /** Compare both preconditions before changing status or a pointer, including on a retry. */
    fun transition(
        address: DesignAddress,
        expected: ExpectedDesign,
        operation: DesignTransition,
        actor: UUID,
    ): DesignHead
}

/** Operations that address one version under the design writer lock. */
enum class DesignTransition { RELEASE, SWITCH, DISCARD, RESTORE, PURGE }
