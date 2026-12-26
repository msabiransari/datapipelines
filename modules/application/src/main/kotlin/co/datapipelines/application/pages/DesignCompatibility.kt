package co.datapipelines.application.pages

import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignAdmission
import co.datapipelines.pages.DesignFormat
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PortableDesign
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.util.Locale

/** Compile the same requirements for admission and for edits, including dormant historical versions. */
class DesignCompatibility(
    private val fleet: PagesCapabilities,
) : DesignAdmission {
    fun verifyRetained(
        jdbc: JdbcOperations,
        staged: PromotionStagedVersionRepository,
    ) {
        for (kind in DesignKind.entries) {
            jdbc.execute(
                ConnectionCallback { db ->
                    DesignInventory.scanHistory(db, kind) { format, body ->
                        inspect("retained", kind, format) { body }
                    }
                },
            )
            for (row in staged.listAllForFamily(FamilyKey(kind.name.lowercase(Locale.ROOT)))) {
                // The overlay stores a wire envelope. History stores the canonical definition alone.
                inspect("promotion_staged_version", kind, row.formatVersion) {
                    val bytes = row.portableBytes
                    val design = PortableDesign.decode(kind, bytes, row.formatVersion, bytes.size, Int.MAX_VALUE)
                    require(design.version == row.version && design.name == row.logicalName && design.digest == row.bodyHash)
                    design.definition
                }
            }
        }
    }

    private fun inspect(
        source: String,
        kind: DesignKind,
        format: Int,
        definition: () -> ByteArray,
    ) {
        try {
            requireSupport(kind, format, definition())
        } catch (problem: IllegalArgumentException) {
            throw IllegalStateException("Pages admission refused $source for ${kind.name}", problem)
        } catch (problem: DatapipelinesException) {
            throw IllegalStateException("Pages admission refused $source for ${kind.name}", problem)
        }
    }

    override fun save(
        address: DesignAddress,
        candidate: CompileResult.Compiled,
    ) {
        requireSupport(address.kind, DesignFormat.of(candidate.design), candidate.design.canonical)
    }

    override fun change(
        version: DesignVersion,
        operation: DesignTransition,
        currentAfter: Int?,
    ) {
        requireSupport(version.head.address.kind, version.schemaFormat, version.canonical)
    }

    private fun requireSupport(
        kind: DesignKind,
        format: Int,
        bytes: ByteArray,
    ) {
        val family = kind.name.lowercase(Locale.ROOT)
        if (fleet.schemas[family]?.contains(format) != true) unsupported("schemas.$family@$format")
        if (fleet.writers[family]?.contains(format) != true) unsupported("writers.$family@$format")
        val required = DesignFormat.retained(kind, format, bytes)
        required.firstOrNull { it !in fleet.catalogIds }?.let { unsupported("catalogIds.$it") }
    }

    private fun unsupported(requirement: String): Nothing =
        throw DatapipelinesException(PagesErrorCodes.PAGE_INCOMPATIBLE, "Unsupported Pages requirement: $requirement")
}
