package co.datapipelines.application.transition

import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.VerifiedTransitionContext

internal enum class RecordingDecision { ALLOWED, REFUSED, UNAVAILABLE }

/**
 * What must hold at the moment a transition is recorded (#1239 §A.2, step 3). It is asked once, inside the recording
 * transaction and on its connection, after the command and its fences are locked and before anything is stored; it joins that
 * transaction and opens none. A repeated command answers what was recorded and asks nothing again.
 */
internal fun interface RecordingCondition {
    fun decide(): RecordingDecision
}

/** The transition service with an entry for the one caller inside this module whose authority to begin can end meanwhile. */
internal interface ConditionalTransitions : TransitionService {
    /** [begin] with a [condition]. When it does not hold, nothing is recorded and no fence moves. */
    fun beginIf(
        command: TransitionCommand,
        verifiedContext: VerifiedTransitionContext,
        condition: RecordingCondition,
    ): TransitionOutcome
}
