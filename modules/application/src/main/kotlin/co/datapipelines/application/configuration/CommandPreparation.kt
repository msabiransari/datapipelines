package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.GENERATION_CHANGED
import co.datapipelines.application.configuration.ConfigurationReason.INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_STATE
import co.datapipelines.application.configuration.ConfigurationReason.MALFORMED_PROPOSAL
import co.datapipelines.application.configuration.ConfigurationReason.MISSING_SINGLETON
import co.datapipelines.application.configuration.ConfigurationReason.NOT_INITIALIZED
import co.datapipelines.application.configuration.ConfigurationReason.READER_FLOOR_INCOMPATIBLE
import co.datapipelines.application.configuration.ConfigurationReason.REVISION_REGRESSED
import co.datapipelines.application.configuration.ConfigurationReason.STALE
import java.time.Instant
import java.util.UUID

/** A completed head this build may work on, or why it may not. */
internal sealed interface CommandHead {
    class Usable(
        val revision: ConfigurationRevision,
    ) : CommandHead

    class Refused(
        val problem: ConfigurationOutcome.Refused,
    ) : CommandHead
}

/** Which build may use a stored release history. */
internal enum class HistoryUse {
    /** Every step this build and the installation both hold agrees, so one of them is only ahead. */
    READ,

    /** The two histories are equal. */
    WRITE,
}

/** What the commands ask of one state. It reads no port and writes nothing, so a caller may ask it under the lock or not. */
internal class CommandPreparation(
    private val catalog: SettingsCatalog,
    private val preparation: ConfigurationPreparation,
    private val readerVersion: Int,
    private val now: () -> Instant,
    private val newGeneration: () -> UUID,
    private val published: () -> ConfigurationSnapshot?,
) {
    private val candidates = ConfigurationCandidate(now)

    /** The identity this process last applied. Read it before the state, or a newer commit looks like a head that went back. */
    fun applied(): ConfigurationHead? = published()?.target?.id

    /** A catalog that is not this build's own admits no change. Startup installs what is pending before anything is saved. */
    fun canWrite(installed: SettingsCatalog): Boolean = compareHistories(installed, catalog) == HistoryRelation.Equal

    /** Why a process that already applied [prior] cannot go on with [head]. */
    fun headProblem(
        head: ConfigurationRevision,
        prior: ConfigurationHead?,
    ): ConfigurationReason? =
        when {
            head.minimumReaderVersion > readerVersion -> READER_FLOOR_INCOMPATIBLE
            prior != null && head.id.generation != prior.generation -> GENERATION_CHANGED
            prior != null && head.id.revision < prior.revision -> REVISION_REGRESSED
            else -> null
        }

    fun head(
        state: ConfigurationState?,
        prior: ConfigurationHead?,
        use: HistoryUse,
    ): CommandHead {
        val head = state?.completedHead()
        val reason =
            when {
                state == null -> MISSING_SINGLETON
                head == null -> if (state.isUninitialized()) NOT_INITIALIZED else INVALID_STATE
                else -> headProblem(head, prior) ?: INCOMPATIBLE.takeUnless { admits(head.installedCatalog, use) }
            }
        return if (head == null || reason != null) {
            CommandHead.Refused(ConfigurationOutcome.Refused(reason ?: INVALID_STATE))
        } else {
            CommandHead.Usable(head)
        }
    }

    private fun admits(
        installed: SettingsCatalog,
        use: HistoryUse,
    ): Boolean =
        when (use) {
            HistoryUse.WRITE -> {
                canWrite(installed)
            }

            HistoryUse.READ -> {
                val relation = compareHistories(installed, catalog)
                relation !is HistoryRelation.Incoherent && relation != HistoryRelation.Mixed
            }
        }

    /** Why a save or a rotation finds no whole set of targets in [head]. */
    fun wholeProblem(head: ConfigurationRevision): ConfigurationOutcome.Refused? = preparation.storedProblem(head)

    /** A preview or save on a whole [head]. */
    fun change(
        head: ConfigurationRevision,
        edits: List<ConfigurationEdit>,
        readRevision: (ConfigurationHead) -> ConfigurationRevision?,
    ): ConfigurationOutcome = prepared(candidates.evaluate(head, edits, readRevision))

    /**
     * Repairs targets that are missing, mistyped, out of range or in conflict with each other. Everything else about the head
     * must be whole. The edits apply to the stored fields as they are, and only the complete result has to pass the checks.
     */
    fun repair(
        state: ConfigurationState?,
        base: ConfigurationHead,
        edits: List<ConfigurationEdit>,
        prior: ConfigurationHead?,
    ): ConfigurationOutcome {
        val head =
            when (val found = head(state, prior, HistoryUse.WRITE)) {
                is CommandHead.Refused -> return found.problem
                is CommandHead.Usable -> found.revision
            }
        val problem =
            when {
                head.id != base -> ConfigurationOutcome.Refused(STALE)
                edits.any { it is ConfigurationEdit.Restore } -> ConfigurationOutcome.Refused(MALFORMED_PROPOSAL)
                else -> preparation.baselineProblem(head)
            }
        return problem ?: prepared(candidates.evaluate(head, edits, { null }, ConfigurationCandidate.REPAIRABLE))
    }

    /** Carries an approved [head] into a new generation. Nothing but the identity and the time changes. */
    fun rotation(head: ConfigurationRevision): ConfigurationOutcome {
        preparation.storedProblem(head)?.let { return it }
        val target =
            ConfigurationRevision(
                ConfigurationHead(newGeneration(), FIRST_REVISION),
                now(),
                head.installedCatalog,
                head.values,
                head.origins,
                head.minimumReaderVersion,
            )
        return prepared(ConfigurationOutcome.Preview(target))
    }

    /** Why the targets of the current [head] cannot be given out as one approved set. */
    fun targetProblem(head: ConfigurationRevision): ConfigurationOutcome.Refused? =
        revisionProblem(head) ?: preparation.validate(head.installedCatalog, head.values, head.origins)

    /** Why [revision] cannot be shown under the definitions it installed itself. It covers keys this build does not know. */
    fun revisionProblem(revision: ConfigurationRevision): ConfigurationOutcome.Refused? = preparation.shownProblem(revision)

    /** Whether the stored target of [key] fits its definition, so that a diff may show it. */
    fun isRepresentable(
        head: ConfigurationRevision,
        definition: SettingDefinition,
    ): Boolean {
        val values = head.values
        return definition.key in values &&
            preparation.fieldProblem(definition, values[definition.key], head.origins[definition.key]) == null
    }

    private fun prepared(candidate: ConfigurationOutcome): ConfigurationOutcome {
        if (candidate !is ConfigurationOutcome.Preview) return candidate
        val target = candidate.target
        return when (val result = preparation.prepare(target.installedCatalog, target.values, target.origins, published())) {
            is Preparation.Refused -> result.failure
            is Preparation.Ready -> ConfigurationOutcome.Prepared(ConfigurationSnapshot(target, result.bindings, result.unsupported))
        }
    }

    private companion object {
        const val FIRST_REVISION = 1L
    }
}
