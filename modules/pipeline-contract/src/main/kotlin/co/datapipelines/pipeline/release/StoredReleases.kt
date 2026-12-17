package co.datapipelines.pipeline.release

import java.sql.ResultSet

/**
 * #523 (promotion-tree-walk R10, §A) — one object that stores at least one RELEASED version, as ONE grouped read per
 * family returns it. The same row serves two roles: on a target it is a row of the inventory's `stored_releases`; on a
 * source it is the SOURCE PROJECTION the listing and the planner read (N, the current name, the identity, the pointer
 * word). It carries more than the wire writes: [displayName], which the page shows.
 *
 * [id] is the object's promotion identity — a template's NAME (its internal UUID never leaves its server), every other
 * family's UUID as text. [newestVersion] is the highest RELEASED number and [newestHash] its stored hash. [pointer] is
 * one of [POINTER_RELEASE], [POINTER_OTHER], [POINTER_NONE]; [currentVersion] is the served release, set only when the
 * pointer names a RELEASED version.
 */
data class StoredReleaseRow(
    val id: String,
    val name: String,
    val displayName: String?,
    val newestVersion: Int,
    val newestHash: String,
    val pointer: String,
    val currentVersion: Int?,
    /** Ordered logical identity components; defaults to the single-element `[id]` for existing callers. */
    val keyComponents: List<String> = listOf(id),
) {
    companion object {
        /** The pointer names a RELEASED version: the object serves a release. */
        const val POINTER_RELEASE = "release"

        /** The pointer names a version that is not RELEASED (a draft, under development posture). */
        const val POINTER_OTHER = "other"

        /** The object has no pointer. */
        const val POINTER_NONE = "none"

        /** Orders rows by [id] as UTF-8 bytes (R10: the wire's order), whatever the database's collation. */
        val BY_ID_BYTES: Comparator<StoredReleaseRow> = Comparator { a, b -> Utf8Bytes.compare(a.id, b.id) }
    }
}

/** #523 — one RELEASED version of one object, as the planner lists them: its number, stored hash and the name it bears. */
data class StoredReleaseVersion(
    val version: Int,
    val bodyHash: String,
    val name: String,
)

/**
 * #523 r11 (promotion-tree-walk R11) — one unit of a stored-release read's JVM work: a row mapped, a release converted, one
 * comparison of the id sort. A caller whose deadline must also bound that work (the promotion press) passes a callback
 * that counts the units and reads its clock every so often, ending the read in progress with its own exception; the
 * exception leaves the read like any failure of it (the transaction rolls back, the statement bound is put back). Every
 * other caller passes [NONE], and the read is exactly what it was.
 */
fun interface ReadProgress {
    fun unit()

    /**
     * #523 r12 (owner ruling 2026-12-03) — the caller's clock read NOW, immediately before and immediately after an
     * operation that finishes as a unit (one stored body's column read and decode): an expired caller starts no further
     * body and ends as soon as the one in flight returns. Nothing for [NONE], or for a caller that only counts units.
     */
    fun check() {}

    companion object {
        /** Nothing counted: the page's, the lens's and the target inventory's reads. */
        val NONE: ReadProgress = ReadProgress { }
    }
}

/**
 * #523 r16 (D68) — the bind arrays of a batch read's `(name or id, version)` [keys], one array per key, in [keys]' order:
 * the preparation of a read's keys, counted. One unit of [progress] for each key before its array is built, then ONE
 * clock read ([ReadProgress.check]) after the pass, which the caller makes immediately before its statement — so an
 * expired caller issues no statement, and a long pass (the dialect read's keys) also stops inside, every interval.
 * With [ReadProgress.NONE] it makes no call: the same list in the same order as `keys.map`, as before. The SQL text, the
 * bind order and the statement count are the caller's and do not change.
 */
fun <K : Any> countedKeyArrays(
    keys: Collection<Pair<K, Int>>,
    progress: ReadProgress,
): List<Array<Any>> {
    if (progress === ReadProgress.NONE) return keys.map { (key, version) -> arrayOf<Any>(key, version) }
    val arrays = ArrayList<Array<Any>>(keys.size)
    for ((key, version) in keys) {
        progress.unit()
        arrays.add(arrayOf<Any>(key, version))
    }
    progress.check()
    return arrays
}

/** Compares two strings by their UTF-8 bytes, unsigned — the one byte order promotion uses for names and ids. */
object Utf8Bytes : Comparator<String> {
    override fun compare(
        a: String,
        b: String,
    ): Int = java.util.Arrays.compareUnsigned(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

/**
 * #523 — the two statements of the stored-release read, written once for the five families. A family hands its index
 * table, its version table, the version table's foreign key, the expression of its promotion identity over the index
 * row `s` and the expression of a release's own name over the version row `v`.
 *
 * The grouped read is ONE statement whatever the number of objects: a lateral pick of the highest RELEASED version and a
 * left join on the pointed version for the pointer word. A row exists only for an object with a RELEASED version, so a
 * purged or never-released object has none. Rows come back unordered; [rows] orders them by id bytes.
 */
class StoredReleaseSql(
    index: String,
    versions: String,
    fk: String,
    idExpr: String,
    releaseNameExpr: String,
    idPredicate: String,
) {
    val grouped: String =
        """
        SELECT $idExpr AS promotion_id, s.name, s.display_name, r.version AS newest_version, r.body_hash AS newest_hash,
               s.current_version, c.status AS current_status
          FROM $index s
          JOIN LATERAL (SELECT v.version, v.body_hash
                          FROM $versions v
                         WHERE v.$fk = s.id AND v.status = 'RELEASED'
                         ORDER BY v.version DESC
                         LIMIT 1) r ON TRUE
          LEFT JOIN $versions c ON c.$fk = s.id AND c.version = s.current_version
         WHERE s.workspace_id = :workspaceId
        """.trimIndent()

    /** The RELEASED numbers of ONE object (`:workspaceId`, `:id` as [idPredicate] reads it), ascending. */
    val releasesOfOne: String =
        """
        SELECT v.version, v.body_hash, $releaseNameExpr AS release_name
          FROM $versions v
          JOIN $index s ON s.id = v.$fk
         WHERE s.workspace_id = :workspaceId AND $idPredicate AND v.status = 'RELEASED'
         ORDER BY v.version
        """.trimIndent()

    companion object {
        /** Maps one row of [grouped]; #523 r11: one unit of [progress] first. */
        fun row(
            rs: ResultSet,
            progress: ReadProgress = ReadProgress.NONE,
        ): StoredReleaseRow {
            progress.unit()
            val current = rs.getObject("current_version") as Number?
            val status = rs.getString("current_status")
            val pointer =
                when {
                    current == null -> StoredReleaseRow.POINTER_NONE
                    status == "RELEASED" -> StoredReleaseRow.POINTER_RELEASE
                    else -> StoredReleaseRow.POINTER_OTHER
                }
            return StoredReleaseRow(
                id = rs.getString("promotion_id"),
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                newestVersion = rs.getInt("newest_version"),
                newestHash = rs.getString("newest_hash"),
                pointer = pointer,
                currentVersion = if (pointer == StoredReleaseRow.POINTER_RELEASE) current?.toInt() else null,
            )
        }

        /** Maps one row of [releasesOfOne]; #523 r11: one unit of [progress] first. */
        fun release(
            rs: ResultSet,
            progress: ReadProgress = ReadProgress.NONE,
        ): StoredReleaseVersion {
            progress.unit()
            return StoredReleaseVersion(rs.getInt("version"), rs.getString("body_hash"), rs.getString("release_name"))
        }

        /**
         * The rows in R10's order: by id as UTF-8 bytes; #523 r11: each comparison one unit of [progress]. #523 r13 (D50.3):
         * the sort's array copy sits between two reads of [progress]'s clock ([ReadProgress.check]).
         */
        fun rows(
            unordered: List<StoredReleaseRow>,
            progress: ReadProgress = ReadProgress.NONE,
        ): List<StoredReleaseRow> {
            progress.check()
            val sorted =
                unordered.sortedWith(
                    if (progress === ReadProgress.NONE) {
                        StoredReleaseRow.BY_ID_BYTES
                    } else {
                        Comparator { a, b ->
                            progress.unit()
                            StoredReleaseRow.BY_ID_BYTES.compare(a, b)
                        }
                    },
                )
            progress.check()
            return sorted
        }
    }
}

/**
 * #523 (promotion-tree-walk R7.4, O13) — an object's registry row as a promotion step reads it inside its transaction: the
 * row exists, and [currentVersion] is the release it serves (null: none, so the step may set it).
 */
data class StepObject(
    val currentVersion: Int?,
)
