package co.datapipelines.visualization

import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

internal const val NAME_RESERVED = "test.staged.name_reserved"
internal const val VERSION_RESERVED = "test.staged.version_reserved"

internal data class NameCall(
    val family: String,
    val name: String,
    val expectedIdentity: List<String>?,
)

internal data class VersionCall(
    val family: String,
    val identity: List<String>,
    val version: Int,
    val action: String,
)

/**
 * The staged-version reservation as a recording double: it keeps every call's exact arguments and refuses on demand.
 * [onVersionCheck] runs on each version check BEFORE the refusal is decided, on the writer's own thread, so a case can
 * read the row the writer has inserted but not committed.
 */
internal class RecordingRefusingReservation : StagedVersionReservation {
    val nameCalls = mutableListOf<NameCall>()
    val versionCalls = mutableListOf<VersionCall>()
    var refuseName: Boolean = false
    var refuseVersionAction: String? = null
    var onVersionCheck: (VersionCall) -> Unit = {}

    override fun requireNameNotStaged(
        workspaceId: UUID,
        familyWire: String,
        logicalName: String,
        expectedIdentity: List<String>?,
    ) {
        nameCalls += NameCall(familyWire, logicalName, expectedIdentity)
        if (refuseName) throw DatapipelinesException(NAME_RESERVED, "reserved name $logicalName")
    }

    override fun requireVersionNotStaged(
        workspaceId: UUID,
        familyWire: String,
        identityComponents: List<String>,
        version: Int,
        action: String,
    ) {
        val call = VersionCall(familyWire, identityComponents, version, action)
        versionCalls += call
        onVersionCheck(call)
        if (refuseVersionAction == action) {
            throw DatapipelinesException(VERSION_RESERVED, "reserved version $version for $action")
        }
    }

    /** Lifts every refusal, forgets the recorded calls and removes the hook. */
    fun reset() {
        nameCalls.clear()
        versionCalls.clear()
        refuseName = false
        refuseVersionAction = null
        onVersionCheck = {}
    }
}

/** The services' id source: fresh random ids, each kept in [issued] in order. */
internal class RecordingIds : () -> UUID {
    val issued = mutableListOf<UUID>()

    override fun invoke(): UUID = UUID.randomUUID().also { issued += it }
}

/** One artifact as stored: the whole index row (null when there is none) and every version, newest first. */
internal data class ArtifactState(
    val record: ArtifactRecord?,
    val versions: List<ArtifactVersionDetail>,
)

/**
 * What the metadata database holds for one family in one workspace, read past the services' lens and listing rules:
 * discarded artifacts, every version status and version rows with no index row are all visible here.
 */
internal class ArtifactStateReads(
    private val repository: ArtifactRepository<*>,
    private val jdbc: NamedParameterJdbcTemplate,
    private val workspaceId: UUID,
) {
    fun state(id: UUID) = ArtifactState(repository.findRecord(workspaceId, id), repository.listVersions(workspaceId, id))

    fun byName(name: String): ArtifactRecord? = repository.findRecordByName(workspaceId, name)

    /** The family's index rows in the workspace, live or discarded. */
    fun indexRows(): Int =
        count(
            when (repository.kind) {
                ArtifactKind.VISUALIZATION -> "SELECT COUNT(*) FROM visualizations WHERE workspace_id = :value"
                ArtifactKind.DASHBOARD -> "SELECT COUNT(*) FROM dashboards WHERE workspace_id = :value"
            },
            workspaceId,
        )

    /** The version rows stored for [id], counted without the index row [state] joins them to. */
    fun versionRows(id: UUID): Int =
        count(
            when (repository.kind) {
                ArtifactKind.VISUALIZATION -> "SELECT COUNT(*) FROM visualization_versions WHERE visualization_id = :value"
                ArtifactKind.DASHBOARD -> "SELECT COUNT(*) FROM dashboard_versions WHERE dashboard_id = :value"
            },
            id,
        )

    private fun count(
        sql: String,
        value: UUID,
    ): Int = checkNotNull(jdbc.queryForObject(sql, mapOf("value" to value), Int::class.java))
}
