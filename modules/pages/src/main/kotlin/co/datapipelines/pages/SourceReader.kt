package co.datapipelines.pages

/** Why a source is described or read. Saved samples never reach a reader. */
enum class ReadPurpose {
    DESIGN_VALIDATION,
    SITE_READ,
    PREVIEW,
    PROBE,
}

/** The node that supplies a pipeline's result, which decides where its column facts come from (#328). */
enum class CallerKind {
    SQL,
    SCRIPT,
}

/** A declared pipeline parameter. */
data class PipelineParameter(
    val name: String,
    val type: PagesType,
    val nullable: Boolean,
)

/** A result column fact. [nullable] null is unknown (a JDBC column may not say). */
data class ColumnFact(
    val name: String,
    val type: PagesType,
    val nullable: Boolean?,
)

/** The exact pipeline to describe: workspace, purpose, source incarnation and release pins. */
data class DescribeRequest(
    val workspaceId: String,
    val purpose: ReadPurpose,
    val sourceIncarnation: String?,
    val pipeline: DesignPin,
    val transitivePins: List<DesignPin>,
)

/** Why a describe refused its pins or records. */
enum class DescribeRejection {
    UNRESOLVED_PIN,
    MALFORMED_RECORD,
    AMBIGUOUS_COLUMN,
    ABSENT_CALLER,
}

/** What [SourceReader.describe] returned. */
sealed interface DescribeOutcome {
    /**
     * The pipeline's caller kind, declared parameters, the parameters with positive graph-use evidence (an explicit
     * context read or a resolved SQL bind) and its column facts: the SCRIPT declaration, the recorded SQL caller
     * output, or null when a SQL record is absent and the checks defer to execution.
     */
    data class Described(
        val callerKind: CallerKind,
        val parameters: List<PipelineParameter>,
        val evidence: Set<String>,
        val columns: List<ColumnFact>?,
    ) : DescribeOutcome

    /** Unresolved pins, malformed records, an ambiguous column or an absent caller. */
    data class Rejected(
        val reason: DescribeRejection,
        val message: String,
    ) : DescribeOutcome

    /** The provider could not answer: no facts. */
    data object ProviderUnavailable : DescribeOutcome
}

/** Lets the reader stop work when the request ends. */
fun interface ReadCancellation {
    fun cancelled(): Boolean

    companion object {
        val NEVER: ReadCancellation = ReadCancellation { false }
    }
}

/**
 * One bounded live read: verified purpose, transitive pins and approved sources, typed binds, the projection (field
 * ID to result column), order columns, offset, row bound including lookahead, remaining monotonic deadline,
 * cancellation and the binding's raw and the request's remaining projected byte budgets.
 */
data class ReadRequest(
    val workspaceId: String,
    val purpose: ReadPurpose,
    val pins: List<DesignPin>,
    val approvedSources: List<String>,
    val binds: Map<String, PagesValue?>,
    val projection: Map<String, String>,
    val order: List<String>,
    val offset: Long,
    val rowBound: Int,
    val deadlineNanos: Long,
    val cancellation: ReadCancellation,
    val sourceByteBudget: Long,
    val projectedByteBudget: Long,
)

/** A scoped, bounded stream of public projected rows. Closing it closes nested work and cursors. */
interface ProjectedRows : AutoCloseable {
    /** The next row, field ID to value, or null at the end. */
    fun next(): Map<String, PagesValue?>?
}

/** The typed reason on the permanent failure arm. */
enum class PermanentReason {
    /** An ordinary binding defect, including the binding's raw-byte excess. */
    BINDING_DEFECT,

    /** Confirmed authority loss: a stale source incarnation, or no current certification for the exact one. */
    AUTHORITY_LOST,
}

/** The typed reason on the temporary failure arm. */
enum class TemporaryReason {
    /** A failure local to the binding. */
    BINDING_LOCAL,

    /** The certification register is absent or unreadable: authority cannot be verified. */
    AUTHORITY_UNAVAILABLE,
}

/** What [SourceReader.read] returned: rows with their schema, or one of three failure arms. */
sealed interface ReadOutcome {
    /** The actual result schema, present even on zero rows, and the bounded row stream. */
    class Rows(
        val schema: List<ColumnFact>,
        val rows: ProjectedRows,
    ) : ReadOutcome

    data class Permanent(
        val reason: PermanentReason,
        val diagnostic: String,
    ) : ReadOutcome

    data class Temporary(
        val reason: TemporaryReason,
        val diagnostic: String,
    ) : ReadOutcome

    /** The request's combined projected bytes crossed max-projected-bytes. */
    data class ProjectedBytesExceeded(
        val diagnostic: String,
    ) : ReadOutcome
}

/** Describes and reads pipeline sources. P6 supplies the Application implementation. */
interface SourceReader {
    fun describe(request: DescribeRequest): DescribeOutcome

    fun read(request: ReadRequest): ReadOutcome
}

/** What a live read failure does to the response. */
sealed interface LiveReadDecision {
    /** Render the rows. */
    data object Render : LiveReadDecision

    /** Render the localized unavailable block in place of the optional binding. */
    data object UnavailableBlock : LiveReadDecision

    /**
     * Refuse the whole response with [status] and [code]. [discardBuffered] drops what was rendered; [opaque]
     * hides every detail from the visitor.
     */
    data class Refuse(
        val status: Int,
        val code: String,
        val discardBuffered: Boolean,
        val opaque: Boolean,
    ) : LiveReadDecision
}

/**
 * The live-read decision table of behavior record §7: authority loss and unverifiable authority refuse the whole
 * response before the optional-binding fallback applies; a binding-local failure of an optional binding shows its
 * unavailable block.
 */
object LiveReadPolicy {
    fun decide(
        outcome: ReadOutcome,
        required: Boolean,
    ): LiveReadDecision =
        when (outcome) {
            is ReadOutcome.Rows -> {
                LiveReadDecision.Render
            }

            is ReadOutcome.Permanent -> {
                when (outcome.reason) {
                    PermanentReason.AUTHORITY_LOST -> {
                        whole(PagesErrorCodes.PAGE_NOT_FOUND, opaque = true)
                    }

                    PermanentReason.BINDING_DEFECT -> {
                        if (required) whole(PagesErrorCodes.PAGE_BINDING_INVALID) else LiveReadDecision.UnavailableBlock
                    }
                }
            }

            is ReadOutcome.Temporary -> {
                when (outcome.reason) {
                    TemporaryReason.AUTHORITY_UNAVAILABLE -> {
                        whole(PagesErrorCodes.PAGE_UNAVAILABLE)
                    }

                    TemporaryReason.BINDING_LOCAL -> {
                        if (required) whole(PagesErrorCodes.PAGE_UNAVAILABLE) else LiveReadDecision.UnavailableBlock
                    }
                }
            }

            is ReadOutcome.ProjectedBytesExceeded -> {
                whole(PagesErrorCodes.PAGE_LIMIT_EXCEEDED)
            }
        }

    private fun whole(
        code: String,
        opaque: Boolean = false,
    ) = LiveReadDecision.Refuse(PagesErrorCodes.status(code), code, discardBuffered = true, opaque = opaque)
}
