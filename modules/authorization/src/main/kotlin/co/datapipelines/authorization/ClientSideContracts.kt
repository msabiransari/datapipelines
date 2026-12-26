package co.datapipelines.authorization

import java.util.UUID

/** Why OAuth work of one side may or may not proceed on this deployment. */
sealed interface ClientSideVerdict {
    data object Open : ClientSideVerdict

    /** The side is closed, or no activation receipt admits it. */
    data class Closed(
        val reason: String,
    ) : ClientSideVerdict

    /** The presented epoch is no longer the current one. */
    data class Stale(
        val reason: String,
    ) : ClientSideVerdict

    data class Unavailable(
        val reason: String,
    ) : ClientSideVerdict
}

/**
 * Recovery's gate on OAuth work (#1239 §A.4; client-administration §5). #1327 supplies the implementation; until then it
 * refuses. The answer holds only for the operation that asked: the caller asks under its fence, up to its commit or
 * disclosure, and never reuses an earlier answer, its own or another server's.
 */
fun interface ClientSideAccess {
    fun requireOpen(
        installation: UUID,
        side: RegistrySide,
        scope: String,
        epoch: Long,
    ): ClientSideVerdict

    companion object {
        const val NOT_INSTALLED = "client_side_access_not_installed"

        /** The default: no side is open. */
        val REFUSING = ClientSideAccess { _, _, _, _ -> ClientSideVerdict.Unavailable(NOT_INSTALLED) }
    }
}

/** The kinds of ordinary work Recovery can hold back separately. */
enum class SideWorkClass(
    val wire: String,
) {
    READ("read"),
    WRITE("write"),
    MAINTENANCE("maintenance"),
}

/**
 * Recovery's gate on ordinary work of one side. #1239 only freezes the contract: no ordinary System route asks it before
 * #1327 installs the implementation on every replica.
 */
fun interface OrdinarySideAccess {
    fun requireCurrent(
        side: RegistrySide,
        scope: String,
        workClass: SideWorkClass,
    ): ClientSideVerdict

    companion object {
        /** The default: ordinary clearance is never assumed. */
        val REFUSING = OrdinarySideAccess { _, _, _ -> ClientSideVerdict.Unavailable("ordinary_side_access_not_installed") }
    }
}

/** The deployment and authorization epoch one OAuth operation claims to run under. */
data class SideClearance(
    val installation: UUID,
    val scope: String,
    val epoch: Long,
) {
    init {
        require(scope.isNotBlank() && epoch >= 1L) { "A clearance names a scope at a positive epoch" }
    }
}

/**
 * The trusted local source of the deployment's verified UUID and the side's current authorization epoch. Its value never
 * comes from a request, the write-recovery installation row, the Business installation state or a result cache; none of
 * those identifies the enrolled deployment. Null means the deployment cannot prove either.
 */
fun interface SideClearanceSource {
    fun current(side: RegistrySide): SideClearance?

    companion object {
        val ABSENT = SideClearanceSource { null }
    }
}

/**
 * The live owner generation of a side's registrations on primary (#1333 for System, #1296 for Business). Null means it
 * cannot be read or the owner has none; a captured epoch is then never treated as current.
 */
fun interface OwnerEpochReader {
    fun currentEpoch(
        side: RegistrySide,
        ownerId: UUID,
    ): Long?

    companion object {
        val ABSENT = OwnerEpochReader { _, _ -> null }
    }
}
