package co.datapipelines.application.registry

import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.ResolvedTargetScope
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/** What a registry command does inside `begin`'s transaction once the fence locks are held. */
internal interface LockedRegistryWork {
    /** Verifies the caller and the row on locked rows and writes the change; false leaves everything as it was. */
    fun writeUnderLocks(): Boolean

    /** Called just before the commit, when the transition that closed the fence is recorded: stores receipt and audit. */
    fun record()
}

/** One registry command on its way through `TransitionService.begin`, and how far it came. */
internal class PendingRegistryCommand(
    val closure: ClosureScope.Authority,
    val scope: ResolvedTargetScope,
    val targetRef: String,
    val work: LockedRegistryWork,
) {
    /** The command's own transaction committed, and with it the stored change and the closed fence. */
    var committed: Boolean = false
}

/**
 * Puts a registry command's stored change inside the transaction that closes its fence (#1293 round 2, R2-D2), the way
 * `#1292`'s `BusinessReductionJoin` does for a Business reduction. The registry's target resolver finds the command here,
 * on the calling thread; an authority closed without such a command is not the registry's to verify.
 */
internal class RegistryCommandJoin {
    private val current = ThreadLocal<PendingRegistryCommand>()

    fun <T> during(
        pending: PendingRegistryCommand,
        block: () -> T,
    ): T {
        check(current.get() == null) { "A registry command is already in progress on this thread" }
        current.set(pending)
        return try {
            block()
        } finally {
            current.remove()
        }
    }

    /** The registry command that asked for exactly this closure; null when none did. */
    fun pendingFor(authority: ClosureScope.Authority): PendingRegistryCommand? = current.get()?.takeIf { it.closure == authority }

    fun isBusy(): Boolean = current.get() != null

    /** Runs the command's locked work; true registers the receipt and audit for the commit. */
    fun writeLocked(pending: PendingRegistryCommand): Boolean {
        if (!pending.work.writeUnderLocks()) return false
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun beforeCommit(readOnly: Boolean) {
                    pending.work.record()
                }

                override fun afterCommit() {
                    pending.committed = true
                }
            },
        )
        return true
    }
}
