package co.datapipelines.application.promotion

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransferIndex
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.PostgresDesignRepository
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.util.UUID

/** Both families use permanent names as owner-scoped keys. Physical IDs stay local, including on a retry. */
class DesignTransferStorage(
    private val kind: DesignKind,
    private val jdbc: JdbcOperations,
    private val commands: DesignCommands,
    private val writer: DesignWriter,
    private val admission: DesignCompatibility,
) {
    private val family = FamilyKey(kind.name.lowercase())
    private val conflict = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_CONFLICT else PagesErrorCodes.SHAPE_CONFLICT

    val port =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks<PortableDesign>(
                conflictCode = conflict,
                listStoredObjects = ::objects,
                listReleasedVersions = ::versions,
                readReleased = ::released,
                existsByName = { scope, name -> index(scope) { it.address(name) != null } },
                findStoredVersion = ::state,
                findPointer = {
                    scope,
                    key,
                    ->
                    index(scope) { it.pointer(key.name())?.let { head -> StoredPointerState(head.currentVersion) } }
                },
                resolvePinTarget = { scope, name -> index(scope) { it.address(name)?.let { key(scope, name) } } },
                identityOf = { scope, design -> key(scope, design.name) },
                versionOf = PortableDesign::version,
                validateDefinition = ::validate,
                lockForSave = { scope, keys -> keys.sorted().forEach { lock(scope, it.name()) } },
                insertImmutable = ::insert,
                setPointerIfNone = ::select,
            ),
        )

    private fun key(
        scope: OwnerScope,
        name: String,
    ) = ScopedObjectKey(scope, LogicalObjectKey.of(name))

    private fun ScopedObjectKey.name() = key.singleComponent()

    private fun <T> index(
        scope: OwnerScope,
        action: (DesignTransferIndex) -> T,
    ): T {
        val workspace = PromotionCodecSupport.requireWorkspace(scope)
        return jdbc.execute(ConnectionCallback { db -> action(DesignTransferIndex(db, workspace, kind)) })
    }

    private fun objects(
        scope: OwnerScope,
        meter: WorkMeter,
    ) = index(scope) { rows ->
        rows.inventory(null) { row ->
            meter.unit()
            val name = row.head.name
            val current = row.head.currentVersion
            StoredObjectSummary(
                family,
                key(scope, name),
                name,
                name,
                name,
                row.version,
                row.digest,
                if (current == null) PointerState.NONE else PointerState.RELEASE,
                current,
            )
        }
    }

    private fun versions(
        scope: OwnerScope,
        key: ScopedObjectKey,
        meter: WorkMeter,
    ) = index(scope) { rows ->
        rows.inventory(key.name()) { row ->
            meter.unit()
            StoredReleaseSummary(row.version, row.digest, row.head.name)
        }
    }

    private fun released(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ) = index(scope) { rows ->
        rows.find(key.name(), version)?.takeIf { it.status == DesignStatus.RELEASED }?.let(PortableDesign::released)
    }

    private fun state(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ) = index(scope) { rows ->
        rows.find(key.name(), version)?.let { StoredVersionState(it.status == DesignStatus.RELEASED, it.digest) }
    }

    private fun validate(
        scope: OwnerScope,
        design: PortableDesign,
    ) {
        val address = address(scope, design.name)
        writer.locked(address) { commands.checkIncoming(it, address, design) }
    }

    /** Validate both outbound and staged bytes without creating an ordinary head or selecting a version. */
    fun validateTransfer(
        workspace: UUID,
        design: PortableDesign,
        overlay: DesignResolver?,
    ) {
        require(design.kind == kind)
        val target = address(OwnerScope.Workspace(workspace), design.name)
        writer.locked(target) { commands.checkIncoming(it, target, design, overlay) }
    }

    private fun address(
        scope: OwnerScope,
        name: String,
    ) = index(scope) { it.address(name) } ?: DesignAddress(PromotionCodecSupport.requireWorkspace(scope), kind, UUID.randomUUID())

    private fun lock(
        scope: OwnerScope,
        name: String,
    ) {
        val address = address(scope, name)
        writer.locked(address) { db -> PostgresDesignRepository(db, admission, false).lock(address) ?: Unit }
    }

    private fun insert(
        context: SaveContext,
        design: PortableDesign,
        hash: String,
    ): Boolean {
        require(design.digest == hash && design.kind == kind)
        val address = address(context.scope, design.name)
        return writer.locked(address) { db ->
            val rows = DesignTransferIndex(db, address.workspaceId, kind)
            val existing = rows.address(design.name)
            val local = existing ?: address
            val candidate = commands.checkIncoming(db, local, design)
            PostgresDesignRepository(db, admission, false).importRelease(local, design.version, candidate, context.actorId)
            existing == null
        }
    }

    private fun select(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): Boolean {
        val address = index(scope) { it.address(key.name()) } ?: return false
        return writer.locked(address) { db -> PostgresDesignRepository(db, admission, false).selectIfAbsent(address, version) }
    }
}
