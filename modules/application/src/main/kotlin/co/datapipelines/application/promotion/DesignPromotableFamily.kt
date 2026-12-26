package co.datapipelines.application.promotion

import co.datapipelines.dependencies.ActivationConstraints
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.ExactPin
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.ImpactFacts
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pipeline.PipelineRepository
import java.util.UUID

/** One provider per design family. Planning extracts names and exact hashes before any repository resolution. */
class DesignPromotableFamily(
    override val descriptor: PromotableFamilyDescriptor,
    private val transfer: DesignTransferStorage,
    private val pipelines: PipelineRepository,
) : PromotableFamily<PortableDesign> {
    override val storage: PromotableStoragePort<PortableDesign> = transfer.port

    fun validateTransfer(
        workspace: UUID,
        design: PortableDesign,
        overlay: DesignResolver?,
    ) = transfer.validateTransfer(workspace, design, overlay)

    private val kind = DesignKind.valueOf(descriptor.key.wire.uppercase())

    override fun identity(
        scope: OwnerScope,
        definition: PortableDesign,
    ) = ScopedObjectKey(scope, LogicalObjectKey.of(definition.name))

    override fun version(definition: PortableDesign): Int = definition.version

    override fun name(definition: PortableDesign): String = definition.name

    override fun encode(
        definition: PortableDesign,
        formatVersion: Int,
    ): ByteArray {
        require(definition.kind == kind)
        return definition.encode(formatVersion)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): PortableDesign = PortableDesign.decode(kind, bytes, formatVersion, limits.maxBytes, limits.maxDepth)

    override fun digest(
        definition: PortableDesign,
        formatVersion: Int,
    ): String {
        require(definition.kind == kind && formatVersion in descriptor.supportedFormatVersions)
        return definition.digest
    }

    override fun declaredPins(
        scope: OwnerScope,
        definition: PortableDesign,
    ): List<DeclaredPin> =
        definition.pins.map { pin ->
            val family = FamilyKey(pin.family)
            val direct = if (family == BuiltInPromotableFamilies.SHAPE.key) LogicalObjectKey.of(pin.name) else null
            DeclaredPin(family, pin.name, pin.version, direct, pin.digest)
        }

    override fun pins(
        scope: OwnerScope,
        definition: PortableDesign,
    ): List<ExactPin> {
        val workspace = PromotionCodecSupport.requireWorkspace(scope)
        return declaredPins(scope, definition).map { pin ->
            val key =
                pin.directKey ?: LogicalObjectKey.of(requireNotNull(pipelines.findByNameAnyStatus(workspace, pin.lookupKey)).id.toString())
            ExactPin(pin.family, ScopedObjectKey(scope, key), pin.lookupKey, pin.version, requireNotNull(pin.assertedBodyHash))
        }
    }

    override fun requirements(
        scope: OwnerScope,
        definition: PortableDesign,
    ): List<LocalRequirement> = definition.localRequirements.map { (kind, name) -> LocalRequirement(kind, name) }

    override fun impact(
        scope: OwnerScope,
        definition: PortableDesign,
    ): ImpactFacts = ImpactFacts(changedDependencies = pins(scope, definition), uncertain = true)

    override fun activation(
        scope: OwnerScope,
        definition: PortableDesign,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    override fun isPresentationOnlyChange(
        previous: PortableDesign,
        incoming: PortableDesign,
    ): Boolean = previous.sameBehavior(incoming)
}
