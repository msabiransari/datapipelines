package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import java.time.Instant
import java.util.UUID

/** Scoped capabilities enforced by [RecordService] without importing auth types. */
enum class EditorialCapability {
    READ,
    EDIT,
    PUBLISH,
}

/**
 * Trusted identity and scoped capabilities translated at the Application boundary (B §8, P5 Roles).
 * [channelActorRevision] is `"session"` for human sessions and `"consent:<id>:<rev>"` or
 * `"service:<id>:<rev>"` for delegated callers.
 */
data class ScopedActor(
    val workspaceId: UUID,
    val siteId: UUID,
    val recordType: String,
    val stableActor: String,
    val channelActorRevision: String,
    val capabilities: Set<EditorialCapability>,
    val interactiveHuman: Boolean,
) {
    init {
        require(SiteNames.valid(recordType)) { "Record type must be a lowercase slug of 1 to 63 characters" }
        require(stableActor.isNotBlank()) { "Stable actor must not be blank" }
        require(channelActorRevision.isNotBlank()) { "Channel actor revision must not be blank" }
    }

    fun holds(capability: EditorialCapability): Boolean = capability in capabilities
}

/** Operator record list filter (B §4, P5 A3). */
enum class RecordListFilter {
    ALL,
    WORKING,
    PUBLISHED,
    ARCHIVED,
}

/** Exact released shape identity pinned on mappings, grants and immutable record revisions. */
data class RecordShapePin(
    val shapeId: UUID,
    val shapeVersion: Int,
    val shapeName: String,
    val digest: String,
) {
    init {
        require(shapeVersion > 0) { "Shape version must be positive" }
        require(shapeName.isNotBlank()) { "Shape name must not be blank" }
    }
}

/** Decoded released shape descriptor used by editorial validation and projection. */
data class EditorialShape(
    val pin: RecordShapePin,
    val fields: List<PagesField>,
    val publicIds: List<String>,
    val editorIds: List<String>,
) {
    val fieldMap: Map<String, PagesField> = fields.associateBy { it.id }
    val editorFields: List<PagesField> = editorIds.map { fieldMap.getValue(it) }
    val publicFields: List<PagesField> = publicIds.map { fieldMap.getValue(it) }
}

/** Active exposed reader grant requirement checked on publication and editor-mapping switches. */
data class ExposedReaderRequirement(
    val grantId: UUID,
    val shape: EditorialShape,
    val fields: List<String>,
)

/** One immutable revision snapshot for working or published record detail. */
data class RecordRevisionSnapshot(
    val revision: Long,
    val slug: String,
    val shapeId: UUID,
    val shapeVersion: Int,
    val values: Map<String, PagesValue?>,
)

/** Summary row returned by UUID-ordered operator listing. */
data class RecordSummary(
    val id: UUID,
    val archived: Boolean,
    val editRevision: Long,
    val workingRevision: Long,
    val publishedRevision: Long?,
)

/** Full operator record detail read from a single read-only writer-pool snapshot. */
data class RecordDetail(
    val id: UUID,
    val archived: Boolean,
    val editRevision: Long,
    val working: RecordRevisionSnapshot,
    val published: RecordRevisionSnapshot?,
    val createdAt: Instant,
    val createdBy: String,
    val updatedAt: Instant,
    val updatedBy: String,
)

/** Paged operator listing with an opaque cursor bound to caller, scope, filter and head. */
data class RecordListPage(
    val items: List<RecordSummary>,
    val nextCursor: String?,
)

/** Result of an editorial mutation command. */
data class RecordMutationReceipt(
    val id: UUID,
    val editRevision: Long,
    val publishedRevision: Long?,
    val created: Boolean = false,
    val replayed: Boolean = false,
)

/** Editorial write commands executed through [RecordService]. */
sealed interface RecordCommand {
    /** Create a new record with six-part idempotency key and canonical body digest. */
    class Create(
        val slug: String,
        val shapeVersion: RecordShapePin,
        values: Map<String, Any?>,
        val idempotencyKey: String,
        internal val wireByteCount: Long? = null,
    ) : RecordCommand {
        val values: Map<String, Any?> = deepFreezeMap(values)

        companion object {
            /** Streams and decodes one closed `{slug, shape_version, values}` JSON envelope once under [maxBytes]. */
            fun fromWire(
                rawUtf8: java.io.InputStream,
                idempotencyKey: String,
                resolveShape: (String) -> RecordShapePin,
                maxBytes: Long = co.datapipelines.pipeline.RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
            ): Create = EditorialValidation.decodeCreateWire(rawUtf8, idempotencyKey, resolveShape, maxBytes)

            /** Byte-array convenience overload for [fromWire]. */
            fun fromWire(
                rawUtf8: ByteArray,
                idempotencyKey: String,
                resolveShape: (String) -> RecordShapePin,
                maxBytes: Long = co.datapipelines.pipeline.RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
            ): Create = fromWire(rawUtf8.inputStream(), idempotencyKey, resolveShape, maxBytes)
        }
    }

    /** Full working-revision replacement checked against [expectedRevision]. */
    class Replace(
        val recordId: UUID,
        val expectedRevision: Long,
        val slug: String,
        val shapeVersion: RecordShapePin,
        values: Map<String, Any?>,
        internal val wireByteCount: Long? = null,
    ) : RecordCommand {
        val values: Map<String, Any?> = deepFreezeMap(values)

        companion object {
            /** Streams and decodes one closed `{expected_revision, slug, shape_version, values}` JSON envelope once under [maxBytes]. */
            fun fromWire(
                recordId: UUID,
                rawUtf8: java.io.InputStream,
                resolveShape: (String) -> RecordShapePin,
                maxBytes: Long = co.datapipelines.pipeline.RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
            ): Replace = EditorialValidation.decodeReplaceWire(recordId, rawUtf8, resolveShape, maxBytes)

            /** Byte-array convenience overload for [fromWire]. */
            fun fromWire(
                recordId: UUID,
                rawUtf8: ByteArray,
                resolveShape: (String) -> RecordShapePin,
                maxBytes: Long = co.datapipelines.pipeline.RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
            ): Replace = fromWire(recordId, rawUtf8.inputStream(), resolveShape, maxBytes)
        }
    }

    /** Materialize working revision into public projection (interactive human only). */
    data class Publish(
        val recordId: UUID,
        val expectedRevision: Long,
    ) : RecordCommand

    /** Clear public projection and slug without allocating a revision (interactive human only). */
    data class Withdraw(
        val recordId: UUID,
        val expectedRevision: Long,
    ) : RecordCommand

    /** Withdraw and mark terminal without allocating a revision (interactive human only). */
    data class Archive(
        val recordId: UUID,
        val expectedRevision: Long,
    ) : RecordCommand
}

/** Field-scoped editorial validation diagnostic. */
data class RecordIssue(
    val path: String,
    val code: String,
    val message: String,
)

/** Validation refusal carrying ordered field-path diagnostics and zero side effects. */
class EditorialValidationException(
    val issues: List<RecordIssue>,
    code: String = PagesErrorCodes.CONTENT_INVALID_RECORD,
    message: String = issues.firstOrNull()?.let { "${it.path}: ${it.message}" } ?: "Invalid editorial record",
) : DatapipelinesException(
        code,
        message,
        mapOf("issues" to issues.map { mapOf("path" to it.path, "code" to it.code, "message" to it.message) }),
    )

/** Verified public record exposure grant matched before public reads or sitemap enumeration. */
data class PublicRecordGrant(
    val grantId: UUID,
    val bindingId: UUID,
    val siteId: UUID,
    val recordType: String,
    val shape: EditorialShape,
    val fields: List<String>,
    val predicate: String,
    val audience: String,
    val enabled: Boolean,
) {
    @Suppress("LongParameterList")
    fun matches(
        expectedBindingId: UUID,
        expectedSiteId: UUID,
        expectedType: String,
        expectedShapeId: UUID,
        expectedShapeVersion: Int,
        requestedFields: List<String>,
        expectedShapeDigest: String? = null,
    ): Boolean =
        enabled &&
            audience == PUBLIC_AUDIENCE &&
            predicate == PUBLISHED_PREDICATE &&
            bindingId == expectedBindingId &&
            siteId == expectedSiteId &&
            recordType == expectedType &&
            shape.pin.shapeId == expectedShapeId &&
            shape.pin.shapeVersion == expectedShapeVersion &&
            (expectedShapeDigest == null || shape.pin.digest == expectedShapeDigest) &&
            shape.publicIds.toSet().containsAll(fields) &&
            fields.toSet().containsAll(requestedFields)

    companion object {
        const val PUBLIC_AUDIENCE = "public"
        const val PUBLISHED_PREDICATE = "published_records"
    }
}

/** Parameters for a bounded working-preview or public record-binding read (B §4, P5 A3). */
data class RecordBindingQuery(
    val siteId: UUID,
    val recordType: String,
    val shape: EditorialShape,
    val fields: List<String>,
    val many: Boolean,
    val required: Boolean,
    val pageSize: Int? = null,
    val page: Int = 1,
    val slug: String? = null,
    val maxRows: Int = EditorialLimits.MAX_ROWS,
    val maxSourceBytes: Long = EditorialLimits.DEFAULT_MAX_SOURCE_BYTES,
    val maxProjectedBytes: Long = EditorialLimits.DEFAULT_MAX_PROJECTED_BYTES,
) {
    init {
        require(SiteNames.valid(recordType))
        require(fields.isNotEmpty() && fields.toSet().size == fields.size)
        require(maxRows in 1..EditorialLimits.MAX_ROWS)
        require(page in 1..EditorialLimits.MAX_PAGE)
        require(maxSourceBytes > 0 && maxProjectedBytes >= 0)
        if (pageSize != null) require(many && pageSize in 1..minOf(EditorialLimits.MAX_ROWS, maxRows))
    }
}

/** One projected row from a public or working-preview binding read. */
data class RecordBindingRow(
    val recordId: UUID,
    val slug: String,
    val values: Map<String, PagesValue?>,
)

/** Outcome of a bounded record-binding read. */
data class RecordBindingResult(
    val rows: List<RecordBindingRow>,
    val hasNext: Boolean,
    val sourceBytes: Long,
    val projectedBytes: Long,
    val optionalBindingFailed: Boolean = false,
    val optionalFailureCode: String? = null,
)

/** Eligible published detail URL emitted for sitemap or link enumeration. */
data class SitemapCandidate(
    val recordId: UUID,
    val slug: String,
    val path: String,
)

/** Result of bounded published sitemap enumeration. */
data class SitemapReadResult(
    val entries: List<SitemapCandidate>,
    val byteCount: Long,
    val complete: Boolean,
)

/** Live working or published revision inspected during editor-shape mapping switches. */
data class LiveRecordRevision(
    val recordId: UUID,
    val revision: Long,
    val isPublished: Boolean,
    val shapeId: UUID,
    val shapeVersion: Int,
    val slug: String,
    val payloadJson: String,
)

/** Stored editorial constants shared across Pages, Application and Web. */
object EditorialLimits {
    const val MAX_RECORDS_PER_SITE: Long = 10_000L
    const val MAX_REVISIONS_PER_SITE: Long = 100_000L
    const val DEFAULT_LIST_LIMIT: Int = 20
    const val MAX_LIST_LIMIT: Int = 100
    const val MAX_ROWS: Int = 100
    const val MAX_PAGE: Int = 1_000
    const val MAX_SLUG_LENGTH: Int = 63
    const val DEFAULT_MAX_SOURCE_BYTES: Long = 1_048_576L
    const val DEFAULT_MAX_PROJECTED_BYTES: Long = 1_048_576L
    const val SESSION_CHANNEL_ACTOR_REVISION: String = "session"
    const val RECORD_WRITER_PROTOCOL_VERSION: Int = ContentStoreContract.WRITER
}

/** Shared transaction-local PostgreSQL lock and statement deadline helpers (A1/A3, B 396–398, 439). */
object EditorialSqlDeadlines {
    private const val PG_LOCK_NOT_AVAILABLE = "55P03"
    private const val PG_QUERY_CANCELED = "57014"

    /** Tighten transaction-local timeouts without widening an existing connection or caller limit. */
    fun tighten(
        db: java.sql.Connection,
        remainingMs: Long,
    ) {
        val sql =
            """
            SELECT set_config(name, LEAST(NULLIF(setting::bigint, 0), ?)::text, true)
            FROM pg_settings WHERE name IN ('lock_timeout', 'statement_timeout')
            """.trimIndent()
        db.prepareStatement(sql).use { statement ->
            statement.setLong(1, remainingMs.coerceIn(1L, Int.MAX_VALUE.toLong()))
            statement.executeQuery().use { result -> check(result.next() && result.next()) }
        }
    }

    /** Sets transaction-local PostgreSQL `lock_timeout` and `statement_timeout` from remaining request/recovery time. */
    fun applyTransactionDeadlines(
        db: java.sql.Connection,
        remainingMs: Long,
    ) {
        check(!db.autoCommit) { "Transaction-local deadlines require an explicit transaction" }
        val setting = "${remainingMs.coerceAtLeast(1L)}ms"
        db.prepareStatement("SELECT set_config('lock_timeout', ?, true), set_config('statement_timeout', ?, true)").use { st ->
            st.setString(1, setting)
            st.setString(2, setting)
            st.executeQuery().use { rs -> check(rs.next()) }
        }
    }

    /** Sets transaction-local PostgreSQL `statement_timeout` on a read-only snapshot transaction. */
    fun applyStatementTimeout(
        db: java.sql.Connection,
        remainingMs: Long,
    ) {
        check(!db.autoCommit) { "Transaction-local statement_timeout requires an explicit transaction" }
        val setting = "${remainingMs.coerceAtLeast(1L)}ms"
        db.prepareStatement("SELECT set_config('statement_timeout', ?, true)").use { st ->
            st.setString(1, setting)
            st.executeQuery().use { rs -> check(rs.next()) }
        }
    }

    /** True when [failure] or any cause is a PostgreSQL lock timeout (`55P03`), query cancel (`57014`), or JDBC timeout. */
    fun isPgTimeout(failure: Throwable): Boolean {
        var cur: Throwable? = failure
        while (cur != null) {
            if (cur is java.sql.SQLTimeoutException) return true
            if (cur is java.sql.SQLException && (cur.sqlState == PG_LOCK_NOT_AVAILABLE || cur.sqlState == PG_QUERY_CANCELED)) {
                return true
            }
            cur = cur.cause
        }
        return false
    }
}

private const val FIRST_VALUE_DEPTH = 3

private fun deepFreezeMap(source: Map<String, Any?>): Map<String, Any?> {
    // The command envelope and its values object occupy the first two levels.
    val pending = ArrayDeque<() -> Unit>()
    val root = LinkedHashMap<String, Any?>()

    fun schedule(
        value: Any?,
        depth: Int,
        store: (Any?) -> Unit,
    ) {
        if (value !is Map<*, *> && value !is List<*>) {
            store(value)
            return
        }
        if (depth > EditorialValidation.MAX_WIRE_NESTING_DEPTH) {
            throw EditorialValidationException(listOf(RecordIssue("", "too_deep", "too_deep")))
        }
        pending.addLast {
            when (value) {
                is Map<*, *> -> {
                    val copy = LinkedHashMap<Any?, Any?>()
                    store(java.util.Collections.unmodifiableMap(copy))
                    value.forEach { (key, child) -> schedule(child, depth + 1) { copy[key] = it } }
                }

                is List<*> -> {
                    val copy = ArrayList<Any?>()
                    store(java.util.Collections.unmodifiableList(copy))
                    value.forEach { child ->
                        val index = copy.size
                        copy.add(null)
                        schedule(child, depth + 1) { copy[index] = it }
                    }
                }
            }
        }
    }
    source.forEach { (key, child) -> schedule(child, FIRST_VALUE_DEPTH) { root[key] = it } }
    while (pending.isNotEmpty()) pending.removeLast().invoke()
    return java.util.Collections.unmodifiableMap(root)
}
