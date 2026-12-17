package co.datapipelines.application.promotion

import co.datapipelines.application.dependencies.dashboard.DashboardReleaseProvider
import co.datapipelines.application.dependencies.parameterset.ParameterSetReleaseProvider
import co.datapipelines.application.dependencies.prerequisites.DatasourceEdges
import co.datapipelines.application.dependencies.progress
import co.datapipelines.application.dependencies.template.TemplateReleaseProvider
import co.datapipelines.application.dependencies.visualization.VisualizationReleaseProvider
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRouteKey
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.dependencies.ActivationConstraints
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.ExactPin
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.ImpactFacts
import co.datapipelines.dependencies.LocalRequirement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.PromotionPinResolver
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredVersionState
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetJson
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.release.PipelineDependencySource
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.ScriptContract
import co.datapipelines.templates.ScriptInvariant
import co.datapipelines.templates.ScriptTestCase
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateImport
import co.datapipelines.templates.TemplateJson
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.Dialect
import co.datapipelines.visualization.ArtifactJson
import co.datapipelines.visualization.DashboardReader
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationReader
import co.datapipelines.visualization.VisualizationRepository
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/**
 * Built-in `template` family (rank 1) implementing [PromotableFamily] over [TemplateRepository] and
 * [StandardVersionedAdapter]. Preserves legacy `body_hash` (including script blocks, excluding `implements` sidecar).
 */
class TemplatePromotableFamily(
    private val templates: TemplateRepository,
    hooks: FamilySaveHooks<TemplateReleasedDef>,
) : PromotableFamily<TemplateReleasedDef> {
    override val descriptor: PromotableFamilyDescriptor = BuiltInPromotableFamilies.TEMPLATE

    override val storage: PromotableStoragePort<TemplateReleasedDef> =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks(
                conflictCode = checkNotNull(descriptor.conflictErrorCode),
                listStoredObjects = { scope, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    PromotionCodecSupport.summaries(descriptor.key, scope, templates.findStoredReleases(ws, meter.progress()), meter)
                },
                listReleasedVersions = { scope, key, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    templates
                        .findReleasedVersions(
                            ws,
                            key.key.singleComponent(),
                            meter.progress(),
                        ).map(PromotionCodecSupport::toReleaseSummary)
                },
                readReleased = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    templates
                        .findVersion(ws, key.key.singleComponent(), version)
                        ?.takeIf { it.status == PipelineVersionStatus.RELEASED }
                        ?.let(::TemplateReleasedDef)
                },
                existsByName = { scope, name -> templates.existsId(PromotionCodecSupport.requireWorkspace(scope), name) },
                findStoredVersion = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    templates.findVersionDetail(ws, key.key.singleComponent(), version)?.let {
                        StoredVersionState(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
                    }
                },
                findPointer = { scope, key ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    templates.findStepObject(ws, key.key.singleComponent())?.let { StoredPointerState(it.currentVersion) }
                },
                resolvePinTarget = { scope, lookupKey ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    lookupKey.takeIf { templates.existsId(ws, it) }?.let { ScopedObjectKey(scope, LogicalObjectKey.of(it)) }
                },
                identityOf = ::identity,
                versionOf = ::version,
                validateDefinition = hooks.validate,
                precheckAbsent = hooks.precheckAbsent,
                lockForSave = hooks.lockForSave,
                insertImmutable = hooks.insertImmutable,
                setPointerIfNone = hooks.setPointerIfNone,
                usableForSave = hooks.usableForSave,
            ),
        )

    override fun identity(
        scope: OwnerScope,
        definition: TemplateReleasedDef,
    ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition.template.id))

    override fun version(definition: TemplateReleasedDef): Int = definition.template.version

    override fun name(definition: TemplateReleasedDef): String = definition.template.id

    override fun displayName(definition: TemplateReleasedDef): String = definition.template.displayName

    override fun encode(
        definition: TemplateReleasedDef,
        formatVersion: Int,
    ): ByteArray {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val stored = definition.template
        val node = PromotionCodecSupport.MAPPER.createObjectNode()
        node.put("schema_version", stored.schemaVersion)
        node.put("id", stored.id)
        node.put("engine", stored.engine)
        node.put("type", stored.type.wire)
        stored.dialect?.let { node.put("dialect", it.wire) }
        node.put("display_name", stored.displayName)
        node.put("description", stored.description)
        node.put("body", stored.body)
        node.put("is_library", stored.isLibrary)
        stored.contract?.let { node.set<JsonNode>("contract", scriptTree(it)) }
        stored.invariants?.let { node.set<JsonNode>("invariants", scriptTree(it)) }
        stored.tests?.let { node.set<JsonNode>("tests", scriptTree(it)) }
        node.put("version", stored.version)
        node.put("body_hash", stored.bodyHash)
        val imports = node.putArray("imports")
        stored.imports.forEach { imported ->
            imports
                .addObject()
                .put("id", imported.id)
                .put("version", imported.version)
                .put("alias", imported.alias)
        }
        return PromotionCodecSupport.MAPPER.writeValueAsBytes(node)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): TemplateReleasedDef {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val obj = PromotionCodecSupport.decodeBoundedObject(bytes, limits, ALLOWED_FIELDS, PromotionPayloadJson::read)
        val id = requireNonEmptyText(obj, "id")
        val version = requirePositiveInt(obj, "version")
        val type =
            TemplateType.entries.firstOrNull { it.wire == requireNonEmptyText(obj, "type") }
                ?: throw IllegalArgumentException("unknown template type")
        val dialect =
            obj.get("dialect")?.takeIf { !it.isNull }?.let { node ->
                require(node.isTextual) { "dialect must be textual" }
                Dialect.entries.firstOrNull { it.wire == node.asText() }
                    ?: throw IllegalArgumentException("unknown template dialect '${node.asText()}'")
            }
        val imports = parseImports(obj.get("imports"))
        val contract = scriptBlock(obj, "contract", ScriptContract::class.java)
        val invariants = scriptBlocks(obj, "invariants", ScriptInvariant::class.java)
        val tests = scriptBlocks(obj, "tests", ScriptTestCase::class.java)
        val template =
            Template(
                schemaVersion = if (obj.has("schema_version")) requirePositiveInt(obj, "schema_version") else 1,
                id = id,
                engine = requireNonEmptyText(obj, "engine"),
                type = type,
                dialect = dialect,
                displayName = optionalText(obj, "display_name") ?: id,
                description = optionalText(obj, "description") ?: "",
                body = requireNotNull(optionalText(obj, "body")) { "missing template body" },
                isLibrary = optionalBoolean(obj, "is_library") ?: false,
                imports = imports,
                version = version,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = requireNonEmptyText(obj, "body_hash"),
                createdAt = Instant.EPOCH,
                createdBy = UUID(0L, 0L),
                contract = contract,
                invariants = invariants,
                tests = tests,
                implements = null,
            )
        return TemplateReleasedDef(template)
    }

    override fun digest(
        definition: TemplateReleasedDef,
        formatVersion: Int,
    ): String {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val t = definition.template
        return templates.computeBodyHash(
            engine = t.engine,
            dialect = t.dialect?.wire,
            isLibrary = t.isLibrary,
            importsJson = TemplateJson.writeImports(t.imports),
            body = t.body,
            // The stored form of each block, as a save writes it: a body input's fixtures are hashed by their exact text.
            contractJson = ScriptBlocks.writeContract(t.contract),
            invariantsJson = ScriptBlocks.writeInvariants(t.invariants),
            testsJson = ScriptBlocks.writeTests(t.tests, t.contract),
        )
    }

    override fun declaredPins(
        scope: OwnerScope,
        definition: TemplateReleasedDef,
    ): List<DeclaredPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        return TemplateReleaseProvider.importsOf(ws, definition.template.imports).map { (target, _) ->
            DeclaredPin(
                family = FamilyKey.TEMPLATE,
                lookupKey = target.entityId,
                version = target.version,
                directKey = LogicalObjectKey.of(target.entityId),
            )
        }
    }

    override fun pins(
        scope: OwnerScope,
        definition: TemplateReleasedDef,
    ): List<ExactPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val view =
            SingleRepositoryPinView(
                scope = scope,
                resolve = { _, lookupKey, directKey -> ScopedObjectKey(scope, directKey ?: LogicalObjectKey.of(lookupKey)) },
                lookupHash = { _, key, version -> templates.findVersionDetail(ws, key.key.singleComponent(), version)?.bodyHash },
            )
        return PromotionPinResolver.resolveExactPinsWithFallback(view, declaredPins(scope, definition))
    }

    override fun requirements(
        scope: OwnerScope,
        definition: TemplateReleasedDef,
    ): List<LocalRequirement> = emptyList()

    override fun impact(
        scope: OwnerScope,
        definition: TemplateReleasedDef,
    ): ImpactFacts = ImpactFacts(changedDependencies = pins(scope, definition), uncertain = true)

    override fun activation(
        scope: OwnerScope,
        definition: TemplateReleasedDef,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    override fun isPresentationOnlyChange(
        previous: TemplateReleasedDef,
        incoming: TemplateReleasedDef,
    ): Boolean =
        previous.template.id == incoming.template.id &&
            previous.template.type == incoming.template.type &&
            digest(previous, 1) == digest(incoming, 1)

    private fun parseImports(node: JsonNode?): List<TemplateImport> {
        if (node == null || node.isNull) return emptyList()
        require(node.isArray) { "template imports must be an array" }
        return node.map { elem ->
            require(elem.isObject) { "template import entry must be an object" }
            PromotionCodecSupport.rejectUndeclared(elem, IMPORT_FIELDS, "template import")
            TemplateImport(
                id = requireNonEmptyText(elem as ObjectNode, "id"),
                version = requirePositiveInt(elem, "version"),
                alias = requireNonEmptyText(elem, "alias"),
            )
        }
    }

    /** A block as its own mapper writes it, a fixture's numbers as they were stored. */
    private fun scriptTree(block: Any): JsonNode = PromotionPayloadJson.tree(ScriptBlocks.mapper.writeValueAsBytes(block))

    private fun <B : Any> scriptBlock(
        obj: ObjectNode,
        field: String,
        type: Class<B>,
    ): B? {
        val node = obj.get(field)?.takeIf { !it.isNull } ?: return null
        require(node.isObject) { "$field must be an object" }
        return PromotionCodecSupport.binding(descriptor.key) { ScriptBlocks.mapper.treeToValue(node, type) }
    }

    private fun <B : Any> scriptBlocks(
        obj: ObjectNode,
        field: String,
        type: Class<B>,
    ): List<B>? {
        val node = obj.get(field)?.takeIf { !it.isNull } ?: return null
        require(node.isArray) { "$field must be an array" }
        return node.map { item -> PromotionCodecSupport.binding(descriptor.key) { ScriptBlocks.mapper.treeToValue(item, type) } }
    }

    private companion object {
        val IMPORT_FIELDS = setOf("id", "version", "alias")
        val ALLOWED_FIELDS =
            setOf(
                "schema_version",
                "id",
                "engine",
                "type",
                "dialect",
                "display_name",
                "description",
                "body",
                "is_library",
                "contract",
                "invariants",
                "tests",
                "version",
                "body_hash",
                "imports",
            )
    }
}

/** Built-in `parameter_set` family (rank 2) over [ParameterSetRepository] and [StandardVersionedAdapter]. */
class ParameterSetPromotableFamily(
    private val parameterSets: ParameterSetRepository,
    private val templates: TemplateRepository,
    hooks: FamilySaveHooks<ParameterSetReleasedDef>,
) : PromotableFamily<ParameterSetReleasedDef> {
    override val descriptor: PromotableFamilyDescriptor = BuiltInPromotableFamilies.PARAMETER_SET

    override val storage: PromotableStoragePort<ParameterSetReleasedDef> =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks(
                conflictCode = checkNotNull(descriptor.conflictErrorCode),
                listStoredObjects = { scope, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    PromotionCodecSupport.summaries(descriptor.key, scope, parameterSets.findStoredReleases(ws, meter.progress()), meter)
                },
                listReleasedVersions = { scope, key, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks emptyList()
                    parameterSets.findReleasedVersions(ws, uuid, meter.progress()).map(PromotionCodecSupport::toReleaseSummary)
                },
                readReleased = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    val record = parameterSets.findRecord(ws, uuid) ?: return@Callbacks null
                    val detail =
                        parameterSets.findVersionDetail(ws, uuid, version)?.takeIf { it.status == PipelineVersionStatus.RELEASED }
                            ?: return@Callbacks null
                    val ver = parameterSets.findVersion(ws, uuid, version) ?: return@Callbacks null
                    ParameterSetReleasedDef(
                        id = record.id,
                        name = record.name,
                        displayName = record.displayName,
                        version = version,
                        bodyHash = detail.bodyHash,
                        releasedAt = detail.releasedAt,
                        body = ver.body,
                    )
                },
                existsByName = { scope, name ->
                    parameterSets.findRecordByName(PromotionCodecSupport.requireWorkspace(scope), name) != null
                },
                findStoredVersion = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    parameterSets.findVersionDetail(ws, uuid, version)?.let {
                        StoredVersionState(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
                    }
                },
                findPointer = { scope, key ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    parameterSets.findRecord(ws, uuid)?.let { StoredPointerState(it.currentVersion) }
                },
                resolvePinTarget = { scope, lookupKey ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    parameterSets.findRecordByName(ws, lookupKey)?.id?.let {
                        ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                    }
                },
                identityOf = ::identity,
                versionOf = ::version,
                validateDefinition = hooks.validate,
                precheckAbsent = hooks.precheckAbsent,
                lockForSave = hooks.lockForSave,
                insertImmutable = hooks.insertImmutable,
                setPointerIfNone = hooks.setPointerIfNone,
                usableForSave = hooks.usableForSave,
            ),
        )

    override fun identity(
        scope: OwnerScope,
        definition: ParameterSetReleasedDef,
    ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition.id.toString()))

    override fun version(definition: ParameterSetReleasedDef): Int = definition.version

    override fun name(definition: ParameterSetReleasedDef): String = definition.name

    override fun displayName(definition: ParameterSetReleasedDef): String = definition.displayName

    override fun encode(
        definition: ParameterSetReleasedDef,
        formatVersion: Int,
    ): ByteArray {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val node = ParameterSetJson.mapper.valueToTree<ObjectNode>(definition.body)
        node.put("id", definition.id.toString())
        node.put("name", definition.name)
        node.put("display_name", definition.displayName)
        node.put("version", definition.version)
        node.put("body_hash", definition.bodyHash)
        definition.releasedAt?.let { node.put("released_at", it.toString()) }
        return PromotionCodecSupport.MAPPER.writeValueAsBytes(node)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): ParameterSetReleasedDef {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val obj = PromotionCodecSupport.decodeBoundedObject(bytes, limits, ALLOWED_FIELDS)
        val envelope = envelopeOf(obj)
        val bodyNode = obj.deepCopy().apply { remove(ENVELOPE_FIELDS) }
        val body =
            PromotionCodecSupport.binding(descriptor.key) { ParameterSetJson.mapper.treeToValue(bodyNode, ParameterSetBody::class.java) }
        return ParameterSetReleasedDef(
            id = envelope.id,
            name = envelope.name,
            displayName = body.displayName,
            version = envelope.version,
            bodyHash = envelope.bodyHash,
            releasedAt = envelope.releasedAt,
            body = body,
        )
    }

    override fun digest(
        definition: ParameterSetReleasedDef,
        formatVersion: Int,
    ): String {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        return parameterSets.computeBodyHash(definition.body)
    }

    override fun declaredPins(
        scope: OwnerScope,
        definition: ParameterSetReleasedDef,
    ): List<DeclaredPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        return ParameterSetReleaseProvider.templatePins(ws, definition.body).map { (target, _) ->
            DeclaredPin(
                family = FamilyKey.TEMPLATE,
                lookupKey = target.entityId,
                version = target.version,
                directKey = LogicalObjectKey.of(target.entityId),
            )
        }
    }

    override fun pins(
        scope: OwnerScope,
        definition: ParameterSetReleasedDef,
    ): List<ExactPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val view =
            SingleRepositoryPinView(
                scope = scope,
                resolve = { _, lookupKey, directKey -> ScopedObjectKey(scope, directKey ?: LogicalObjectKey.of(lookupKey)) },
                lookupHash = { _, key, version -> templates.findVersionDetail(ws, key.key.singleComponent(), version)?.bodyHash },
            )
        return PromotionPinResolver.resolveExactPinsWithFallback(view, declaredPins(scope, definition))
    }

    override fun requirements(
        scope: OwnerScope,
        definition: ParameterSetReleasedDef,
    ): List<LocalRequirement> =
        definition.body.parameters
            .mapNotNull { it.source?.datasource }
            .distinct()
            .map { LocalRequirement(LocalRequirement.KIND_DATASOURCE, it) }

    override fun impact(
        scope: OwnerScope,
        definition: ParameterSetReleasedDef,
    ): ImpactFacts = ImpactFacts(changedDependencies = pins(scope, definition), uncertain = true)

    override fun activation(
        scope: OwnerScope,
        definition: ParameterSetReleasedDef,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    override fun isPresentationOnlyChange(
        previous: ParameterSetReleasedDef,
        incoming: ParameterSetReleasedDef,
    ): Boolean =
        previous.id == incoming.id &&
            previous.name == incoming.name &&
            previous.body.copy(displayName = "", description = null) == incoming.body.copy(displayName = "", description = null)

    private companion object {
        val ALLOWED_FIELDS = ENVELOPE_FIELDS + setOf("display_name", "description", "parameters")
    }
}

/** Built-in `pipeline` family (rank 3) over [PipelineRepository] and [StandardVersionedAdapter]. */
class PipelinePromotableFamily(
    private val pipelines: PipelineRepository,
    private val templates: TemplateRepository,
    hooks: FamilySaveHooks<PipelineReleasedDef>,
) : PromotableFamily<PipelineReleasedDef> {
    private val deserializer = PipelineDeserializer()

    override val descriptor: PromotableFamilyDescriptor = BuiltInPromotableFamilies.PIPELINE

    override val storage: PromotableStoragePort<PipelineReleasedDef> =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks(
                conflictCode = checkNotNull(descriptor.conflictErrorCode),
                listStoredObjects = { scope, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    PromotionCodecSupport.summaries(descriptor.key, scope, pipelines.findStoredReleases(ws, meter.progress()), meter)
                },
                listReleasedVersions = { scope, key, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks emptyList()
                    pipelines.findReleasedVersions(ws, uuid, meter.progress()).map(PromotionCodecSupport::toReleaseSummary)
                },
                readReleased = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    val record = pipelines.findByIdAnyStatus(ws, uuid) ?: return@Callbacks null
                    val detail =
                        pipelines.findVersionDetail(ws, uuid, version)?.takeIf { it.status == PipelineVersionStatus.RELEASED }
                            ?: return@Callbacks null
                    val body = pipelines.findVersionBody(ws, uuid, version) ?: return@Callbacks null
                    val releasedAt = pipelines.releasedAtFor(ws, listOf(uuid to version))[uuid to version]
                    PipelineReleasedDef(
                        id = uuid,
                        name = record.name,
                        displayName = record.displayName,
                        version = version,
                        bodyHash = detail.bodyHash,
                        releasedAt = releasedAt,
                        bodyJson = body,
                        callerOutputJson = detail.callerOutputJson,
                    )
                },
                existsByName = { scope, name ->
                    pipelines.findByNameAnyStatus(PromotionCodecSupport.requireWorkspace(scope), name) != null
                },
                findStoredVersion = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    pipelines.findVersionDetail(ws, uuid, version)?.let {
                        StoredVersionState(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
                    }
                },
                findPointer = { scope, key ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    pipelines.findByIdAnyStatus(ws, uuid)?.let { StoredPointerState(it.currentVersion) }
                },
                resolvePinTarget = { scope, lookupKey ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    pipelines.findByNameAnyStatus(ws, lookupKey)?.id?.let {
                        ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                    }
                },
                identityOf = ::identity,
                versionOf = ::version,
                validateDefinition = hooks.validate,
                precheckAbsent = hooks.precheckAbsent,
                lockForSave = hooks.lockForSave,
                insertImmutable = hooks.insertImmutable,
                setPointerIfNone = hooks.setPointerIfNone,
                usableForSave = hooks.usableForSave,
            ),
        )

    override fun identity(
        scope: OwnerScope,
        definition: PipelineReleasedDef,
    ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition.id.toString()))

    override fun version(definition: PipelineReleasedDef): Int = definition.version

    override fun name(definition: PipelineReleasedDef): String = definition.name

    override fun displayName(definition: PipelineReleasedDef): String = definition.displayName

    override fun encode(
        definition: PipelineReleasedDef,
        formatVersion: Int,
    ): ByteArray {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val node = PromotionCodecSupport.MAPPER.readTree(definition.bodyJson) as ObjectNode
        node.put("id", definition.id.toString())
        node.put("version", definition.version)
        node.put("body_hash", definition.bodyHash)
        definition.releasedAt?.let { node.put("released_at", it.toString()) }
        definition.callerOutputJson?.let { node.set<JsonNode>("caller_output", PromotionCodecSupport.MAPPER.readTree(it)) }
        return PromotionCodecSupport.MAPPER.writeValueAsBytes(node)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): PipelineReleasedDef {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val obj = PromotionCodecSupport.decodeBoundedObject(bytes, limits, ALLOWED_FIELDS)
        val envelope = envelopeOf(obj)
        val callerOutputJson = StrictPipelineCodec.callerOutput(obj.get("caller_output"))
        val bodyNode = obj.deepCopy().apply { remove(ENVELOPE_FIELDS - "name" + "caller_output") }
        return PipelineReleasedDef(
            id = envelope.id,
            name = envelope.name,
            displayName = optionalText(obj, "display_name") ?: envelope.name,
            version = envelope.version,
            bodyHash = envelope.bodyHash,
            releasedAt = envelope.releasedAt,
            bodyJson = StrictPipelineCodec.canonicalBody(bodyNode),
            callerOutputJson = callerOutputJson,
        )
    }

    override fun digest(
        definition: PipelineReleasedDef,
        formatVersion: Int,
    ): String {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        return pipelines.computeBodyHash(definition.bodyJson)
    }

    override fun declaredPins(
        scope: OwnerScope,
        definition: PipelineReleasedDef,
    ): List<DeclaredPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val pipeline = deserializer.readOrThrow(definition.bodyJson)
        return PipelineDependencySource.pinsOf(ws, pipeline).map { pin ->
            val targetFamily = FamilyKey(pin.target.family.wire)
            DeclaredPin(
                family = targetFamily,
                lookupKey = pin.target.entityId,
                version = pin.target.version,
                directKey = if (targetFamily == FamilyKey.TEMPLATE) LogicalObjectKey.of(pin.target.entityId) else null,
            )
        }
    }

    override fun pins(
        scope: OwnerScope,
        definition: PipelineReleasedDef,
    ): List<ExactPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val view =
            SingleRepositoryPinView(
                scope = scope,
                resolve = { family, lookupKey, directKey ->
                    when (family) {
                        FamilyKey.TEMPLATE -> {
                            ScopedObjectKey(scope, directKey ?: LogicalObjectKey.of(lookupKey))
                        }

                        FamilyKey.PIPELINE -> {
                            pipelines.findByNameAnyStatus(ws, lookupKey)?.id?.let {
                                ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                            }
                        }

                        else -> {
                            null
                        }
                    }
                },
                lookupHash = { family, key, version ->
                    when (family) {
                        FamilyKey.TEMPLATE -> {
                            templates.findVersionDetail(ws, key.key.singleComponent(), version)?.bodyHash
                        }

                        FamilyKey.PIPELINE -> {
                            PromotionCodecSupport.uuidOrNull(key)?.let {
                                pipelines.findVersionDetail(ws, it, version)?.bodyHash
                            }
                        }

                        else -> {
                            null
                        }
                    }
                },
            )
        return PromotionPinResolver.resolveExactPinsWithFallback(view, declaredPins(scope, definition))
    }

    override fun requirements(
        scope: OwnerScope,
        definition: PipelineReleasedDef,
    ): List<LocalRequirement> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val pipeline = deserializer.readOrThrow(definition.bodyJson)
        return DatasourceEdges
            .ofPipeline(ws, pipeline)
            .map { it.request.address.lookupKey }
            .distinct()
            .map { LocalRequirement(LocalRequirement.KIND_DATASOURCE, it) }
    }

    override fun impact(
        scope: OwnerScope,
        definition: PipelineReleasedDef,
    ): ImpactFacts = ImpactFacts(changedDependencies = pins(scope, definition), uncertain = true)

    override fun activation(
        scope: OwnerScope,
        definition: PipelineReleasedDef,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    override fun isPresentationOnlyChange(
        previous: PipelineReleasedDef,
        incoming: PipelineReleasedDef,
    ): Boolean {
        if (previous.id != incoming.id || previous.name != incoming.name) return false
        if (previous.callerOutputJson != incoming.callerOutputJson) return false
        val prevPipe = deserializer.readOrThrow(previous.bodyJson).copy(displayName = "", description = "")
        val nextPipe = deserializer.readOrThrow(incoming.bodyJson).copy(displayName = "", description = "")
        return prevPipe == nextPipe
    }

    private companion object {
        val ALLOWED_FIELDS =
            ENVELOPE_FIELDS +
                setOf(
                    "schema_version",
                    "display_name",
                    "description",
                    "settings",
                    "parameters",
                    "nodes",
                    "checks",
                    "request_body",
                    "caller_output",
                )
    }
}

/** Built-in `visualization` family (rank 4) over [VisualizationRepository] and [StandardVersionedAdapter]. */
class VisualizationPromotableFamily(
    private val visualizations: VisualizationRepository,
    private val templates: TemplateRepository,
    private val reader: VisualizationReader = VisualizationReader(),
    hooks: FamilySaveHooks<VisualizationReleasedDef>,
) : PromotableFamily<VisualizationReleasedDef> {
    override val descriptor: PromotableFamilyDescriptor = BuiltInPromotableFamilies.VISUALIZATION

    override val storage: PromotableStoragePort<VisualizationReleasedDef> =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks(
                conflictCode = checkNotNull(descriptor.conflictErrorCode),
                listStoredObjects = { scope, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    PromotionCodecSupport.summaries(descriptor.key, scope, visualizations.findStoredReleases(ws, meter.progress()), meter)
                },
                listReleasedVersions = { scope, key, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks emptyList()
                    visualizations.findReleasedVersions(ws, uuid, meter.progress()).map(PromotionCodecSupport::toReleaseSummary)
                },
                readReleased = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    visualizations
                        .findVersion(ws, uuid, version)
                        ?.takeIf { it.detail.status == PipelineVersionStatus.RELEASED }
                        ?.let { stored ->
                            VisualizationReleasedDef(
                                id = stored.record.id,
                                name = stored.record.name,
                                displayName = stored.record.displayName,
                                version = stored.detail.version,
                                bodyHash = stored.detail.bodyHash,
                                releasedAt = stored.detail.releasedAt,
                                body = stored.body,
                            )
                        }
                },
                existsByName = { scope, name ->
                    visualizations.findRecordByName(PromotionCodecSupport.requireWorkspace(scope), name) != null
                },
                findStoredVersion = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    visualizations.findVersionDetail(ws, uuid, version)?.let {
                        StoredVersionState(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
                    }
                },
                findPointer = { scope, key ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    visualizations.findRecord(ws, uuid)?.let { StoredPointerState(it.currentVersion) }
                },
                resolvePinTarget = { scope, lookupKey ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    visualizations.findRecordByName(ws, lookupKey)?.id?.let {
                        ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                    }
                },
                identityOf = ::identity,
                versionOf = ::version,
                validateDefinition = hooks.validate,
                precheckAbsent = hooks.precheckAbsent,
                lockForSave = hooks.lockForSave,
                insertImmutable = hooks.insertImmutable,
                setPointerIfNone = hooks.setPointerIfNone,
                usableForSave = hooks.usableForSave,
            ),
        )

    override fun identity(
        scope: OwnerScope,
        definition: VisualizationReleasedDef,
    ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition.id.toString()))

    override fun version(definition: VisualizationReleasedDef): Int = definition.version

    override fun name(definition: VisualizationReleasedDef): String = definition.name

    override fun displayName(definition: VisualizationReleasedDef): String = definition.displayName

    override fun encode(
        definition: VisualizationReleasedDef,
        formatVersion: Int,
    ): ByteArray {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val node = ArtifactJson.mapper.valueToTree<ObjectNode>(definition.body)
        node.put("id", definition.id.toString())
        node.put("name", definition.name)
        node.put("display_name", definition.displayName)
        node.put("version", definition.version)
        node.put("body_hash", definition.bodyHash)
        definition.releasedAt?.let { node.put("released_at", it.toString()) }
        return PromotionCodecSupport.MAPPER.writeValueAsBytes(node)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): VisualizationReleasedDef {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val obj = PromotionCodecSupport.decodeBoundedObject(bytes, limits, ALLOWED_FIELDS)
        val envelope = envelopeOf(obj)
        optionalText(obj, "display_name")
        val document =
            PromotionCodecSupport.binding(descriptor.key) { reader.readOrThrow(obj.deepCopy().apply { remove(ENVELOPE_FIELDS - "name") }) }
        return VisualizationReleasedDef(
            id = envelope.id,
            name = envelope.name,
            displayName = document.body.displayName,
            version = envelope.version,
            bodyHash = envelope.bodyHash,
            releasedAt = envelope.releasedAt,
            body = document.body,
        )
    }

    override fun digest(
        definition: VisualizationReleasedDef,
        formatVersion: Int,
    ): String {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        return visualizations.computeBodyHash(definition.body)
    }

    override fun declaredPins(
        scope: OwnerScope,
        definition: VisualizationReleasedDef,
    ): List<DeclaredPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val pin = VisualizationReleaseProvider.scriptPin(ws, definition.body)?.first ?: return emptyList()
        return listOf(
            DeclaredPin(
                family = FamilyKey.TEMPLATE,
                lookupKey = pin.entityId,
                version = pin.version,
                directKey = LogicalObjectKey.of(pin.entityId),
            ),
        )
    }

    override fun pins(
        scope: OwnerScope,
        definition: VisualizationReleasedDef,
    ): List<ExactPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val view =
            SingleRepositoryPinView(
                scope = scope,
                resolve = { _, lookupKey, directKey -> ScopedObjectKey(scope, directKey ?: LogicalObjectKey.of(lookupKey)) },
                lookupHash = { _, key, version -> templates.findVersionDetail(ws, key.key.singleComponent(), version)?.bodyHash },
            )
        return PromotionPinResolver.resolveExactPinsWithFallback(view, declaredPins(scope, definition))
    }

    override fun requirements(
        scope: OwnerScope,
        definition: VisualizationReleasedDef,
    ): List<LocalRequirement> = emptyList()

    override fun impact(
        scope: OwnerScope,
        definition: VisualizationReleasedDef,
    ): ImpactFacts = ImpactFacts(changedDependencies = pins(scope, definition), uncertain = true)

    override fun activation(
        scope: OwnerScope,
        definition: VisualizationReleasedDef,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    override fun isPresentationOnlyChange(
        previous: VisualizationReleasedDef,
        incoming: VisualizationReleasedDef,
    ): Boolean =
        previous.id == incoming.id &&
            previous.name == incoming.name &&
            previous.body.copy(displayName = "", description = null) == incoming.body.copy(displayName = "", description = null)

    private companion object {
        val ALLOWED_FIELDS = ENVELOPE_FIELDS + VisualizationReader.DOCUMENT_KEYS
    }
}

/** Built-in `dashboard` family (rank 5) over [DashboardRepository] and [StandardVersionedAdapter]. */
@Suppress("LongParameterList") // cross-aggregate pin resolution over the 4 pinned repositories
class DashboardPromotableFamily(
    private val dashboards: DashboardRepository,
    private val templates: TemplateRepository,
    private val parameterSets: ParameterSetRepository,
    private val pipelines: PipelineRepository,
    private val visualizations: VisualizationRepository,
    private val reader: DashboardReader = DashboardReader(),
    hooks: FamilySaveHooks<DashboardReleasedDef>,
) : PromotableFamily<DashboardReleasedDef> {
    override val descriptor: PromotableFamilyDescriptor = BuiltInPromotableFamilies.DASHBOARD

    override val storage: PromotableStoragePort<DashboardReleasedDef> =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks(
                conflictCode = checkNotNull(descriptor.conflictErrorCode),
                listStoredObjects = { scope, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    PromotionCodecSupport.summaries(descriptor.key, scope, dashboards.findStoredReleases(ws, meter.progress()), meter)
                },
                listReleasedVersions = { scope, key, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks emptyList()
                    dashboards.findReleasedVersions(ws, uuid, meter.progress()).map(PromotionCodecSupport::toReleaseSummary)
                },
                readReleased = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    dashboards
                        .findVersion(ws, uuid, version)
                        ?.takeIf { it.detail.status == PipelineVersionStatus.RELEASED }
                        ?.let { stored ->
                            DashboardReleasedDef(
                                id = stored.record.id,
                                name = stored.record.name,
                                displayName = stored.record.displayName,
                                version = stored.detail.version,
                                bodyHash = stored.detail.bodyHash,
                                releasedAt = stored.detail.releasedAt,
                                body = stored.body,
                            )
                        }
                },
                existsByName = { scope, name ->
                    dashboards.findRecordByName(PromotionCodecSupport.requireWorkspace(scope), name) != null
                },
                findStoredVersion = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    dashboards.findVersionDetail(ws, uuid, version)?.let {
                        StoredVersionState(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
                    }
                },
                findPointer = { scope, key ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val uuid = PromotionCodecSupport.uuidOrNull(key) ?: return@Callbacks null
                    dashboards.findRecord(ws, uuid)?.let { StoredPointerState(it.currentVersion) }
                },
                resolvePinTarget = { scope, lookupKey ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    dashboards.findRecordByName(ws, lookupKey)?.id?.let {
                        ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                    }
                },
                identityOf = ::identity,
                versionOf = ::version,
                validateDefinition = hooks.validate,
                precheckAbsent = hooks.precheckAbsent,
                lockForSave = hooks.lockForSave,
                insertImmutable = hooks.insertImmutable,
                setPointerIfNone = hooks.setPointerIfNone,
                usableForSave = hooks.usableForSave,
            ),
        )

    override fun identity(
        scope: OwnerScope,
        definition: DashboardReleasedDef,
    ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition.id.toString()))

    override fun version(definition: DashboardReleasedDef): Int = definition.version

    override fun name(definition: DashboardReleasedDef): String = definition.name

    override fun displayName(definition: DashboardReleasedDef): String = definition.displayName

    override fun encode(
        definition: DashboardReleasedDef,
        formatVersion: Int,
    ): ByteArray {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val node = ArtifactJson.mapper.valueToTree<ObjectNode>(definition.body)
        node.put("id", definition.id.toString())
        node.put("name", definition.name)
        node.put("display_name", definition.displayName)
        node.put("version", definition.version)
        node.put("body_hash", definition.bodyHash)
        definition.releasedAt?.let { node.put("released_at", it.toString()) }
        return PromotionCodecSupport.MAPPER.writeValueAsBytes(node)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): DashboardReleasedDef {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val obj = PromotionCodecSupport.decodeBoundedObject(bytes, limits, ALLOWED_FIELDS)
        val envelope = envelopeOf(obj)
        optionalText(obj, "display_name")
        val document =
            PromotionCodecSupport.binding(descriptor.key) { reader.readOrThrow(obj.deepCopy().apply { remove(ENVELOPE_FIELDS - "name") }) }
        return DashboardReleasedDef(
            id = envelope.id,
            name = envelope.name,
            displayName = document.body.displayName,
            version = envelope.version,
            bodyHash = envelope.bodyHash,
            releasedAt = envelope.releasedAt,
            body = document.body,
        )
    }

    override fun digest(
        definition: DashboardReleasedDef,
        formatVersion: Int,
    ): String {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        return dashboards.computeBodyHash(definition.body)
    }

    override fun declaredPins(
        scope: OwnerScope,
        definition: DashboardReleasedDef,
    ): List<DeclaredPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        return DashboardReleaseProvider.pinsOf(ws, definition.body).map { (target, _) ->
            val targetFamily = FamilyKey(target.family.wire)
            DeclaredPin(
                family = targetFamily,
                lookupKey = target.entityId,
                version = target.version,
                directKey = if (targetFamily == FamilyKey.TEMPLATE) LogicalObjectKey.of(target.entityId) else null,
            )
        }
    }

    override fun pins(
        scope: OwnerScope,
        definition: DashboardReleasedDef,
    ): List<ExactPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val view =
            SingleRepositoryPinView(
                scope = scope,
                resolve = { family, lookupKey, directKey -> resolveDashboardPinTarget(ws, scope, family, lookupKey, directKey) },
                lookupHash = { family, key, version -> lookupDashboardPinHash(ws, family, key, version) },
            )
        return PromotionPinResolver.resolveExactPinsWithFallback(view, declaredPins(scope, definition))
    }

    override fun requirements(
        scope: OwnerScope,
        definition: DashboardReleasedDef,
    ): List<LocalRequirement> =
        listOfNotNull(definition.body.endUserLookup?.datasource).map { LocalRequirement(LocalRequirement.KIND_DATASOURCE, it) }

    override fun impact(
        scope: OwnerScope,
        definition: DashboardReleasedDef,
    ): ImpactFacts = ImpactFacts(changedDependencies = pins(scope, definition), uncertain = true)

    override fun activation(
        scope: OwnerScope,
        definition: DashboardReleasedDef,
    ): ActivationConstraints = ActivationConstraints.CONSERVATIVE

    override fun isPresentationOnlyChange(
        previous: DashboardReleasedDef,
        incoming: DashboardReleasedDef,
    ): Boolean =
        previous.id == incoming.id &&
            previous.name == incoming.name &&
            previous.body.copy(displayName = "", description = null) == incoming.body.copy(displayName = "", description = null)

    private fun resolveDashboardPinTarget(
        ws: UUID,
        scope: OwnerScope,
        family: FamilyKey,
        lookupKey: String,
        directKey: LogicalObjectKey?,
    ): ScopedObjectKey? =
        when (family) {
            FamilyKey.TEMPLATE -> {
                ScopedObjectKey(scope, directKey ?: LogicalObjectKey.of(lookupKey))
            }

            FamilyKey.PARAMETER_SET -> {
                parameterSets.findRecordByName(ws, lookupKey)?.id?.let {
                    ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                }
            }

            FamilyKey.PIPELINE -> {
                pipelines.findByNameAnyStatus(ws, lookupKey)?.id?.let {
                    ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                }
            }

            FamilyKey.VISUALIZATION -> {
                visualizations.findRecordByName(ws, lookupKey)?.id?.let {
                    ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                }
            }

            else -> {
                null
            }
        }

    private fun lookupDashboardPinHash(
        ws: UUID,
        family: FamilyKey,
        key: ScopedObjectKey,
        version: Int,
    ): String? =
        when (family) {
            FamilyKey.TEMPLATE -> {
                templates.findVersionDetail(ws, key.key.singleComponent(), version)?.bodyHash
            }

            FamilyKey.PARAMETER_SET -> {
                PromotionCodecSupport.uuidOrNull(key)?.let {
                    parameterSets.findVersionDetail(ws, it, version)?.bodyHash
                }
            }

            FamilyKey.PIPELINE -> {
                PromotionCodecSupport.uuidOrNull(key)?.let {
                    pipelines.findVersionDetail(ws, it, version)?.bodyHash
                }
            }

            FamilyKey.VISUALIZATION -> {
                PromotionCodecSupport.uuidOrNull(key)?.let {
                    visualizations.findVersionDetail(ws, it, version)?.bodyHash
                }
            }

            else -> {
                null
            }
        }

    private companion object {
        val ALLOWED_FIELDS = ENVELOPE_FIELDS + DashboardReader.DOCUMENT_KEYS
    }
}

/**
 * Built-in `api_endpoint` family (rank 6) with composite `(path, method)` identity over
 * [PublishedEndpointVersionRepository] and [StandardVersionedAdapter]. Keeps grants local.
 */
class EndpointPromotableFamily(
    private val endpoints: PublishedEndpointVersionRepository,
    private val pipelines: PipelineRepository,
    hooks: FamilySaveHooks<EndpointReleasedDef>,
) : PromotableFamily<EndpointReleasedDef> {
    override val descriptor: PromotableFamilyDescriptor = BuiltInPromotableFamilies.API_ENDPOINT

    override val storage: PromotableStoragePort<EndpointReleasedDef> =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks(
                conflictCode = checkNotNull(descriptor.conflictErrorCode),
                listStoredObjects = { scope, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    endpoints.findStoredReleases(ws, meter.progress()).map { row ->
                        meter.unit()
                        StoredObjectSummary(
                            family = descriptor.key,
                            key = ScopedObjectKey(scope, LogicalObjectKey.of(row.path, row.method)),
                            legacyId = row.routeKey,
                            name = row.routeKey,
                            displayName = row.routeKey,
                            newestVersion = row.newestVersion,
                            newestHash = row.newestHash,
                            pointer = PointerState.fromWire(row.pointer),
                            currentVersion = row.currentVersion,
                            legacy = row.legacy,
                        )
                    }
                },
                listReleasedVersions = { scope, key, meter ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val (path, method) = routeOf(key) ?: return@Callbacks emptyList()
                    endpoints.findReleasedNumbers(ws, method, path, meter.progress()).map(PromotionCodecSupport::toReleaseSummary)
                },
                readReleased = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val (path, method) = routeOf(key) ?: return@Callbacks null
                    endpoints
                        .findByPath(ws, path, version, method)
                        ?.second
                        ?.takeIf { it.status == PipelineVersionStatus.RELEASED }
                        ?.let { stored -> EndpointReleasedDef(path, method, stored.version, stored.bodyHash, stored.body) }
                },
                existsByName = { scope, name ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val parsed = EndpointRouteKey.parse(name) ?: return@Callbacks false
                    val canonical =
                        co.datapipelines.application.endpoints.EndpointPath
                            .parse(parsed.path)
                            .getOrNull()
                            ?.pattern == parsed.path
                    canonical && endpoints.findEntity(ws, parsed.method, parsed.path) != null
                },
                findStoredVersion = { scope, key, version ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val (path, method) = routeOf(key) ?: return@Callbacks null
                    endpoints.findByPath(ws, path, version, method)?.second?.let {
                        StoredVersionState(it.status == PipelineVersionStatus.RELEASED, it.bodyHash)
                    }
                },
                findPointer = { scope, key ->
                    val ws = PromotionCodecSupport.requireWorkspace(scope)
                    val (path, method) = routeOf(key) ?: return@Callbacks null
                    endpoints.findEntity(ws, method, path)?.let { StoredPointerState(it.currentVersion) }
                },
                resolvePinTarget = { _, _ -> null },
                identityOf = ::identity,
                versionOf = ::version,
                validateDefinition = hooks.validate,
                precheckAbsent = hooks.precheckAbsent,
                lockForSave = hooks.lockForSave,
                insertImmutable = hooks.insertImmutable,
                setPointerIfNone = hooks.setPointerIfNone,
                usableForSave = hooks.usableForSave,
            ),
        )

    override fun identity(
        scope: OwnerScope,
        definition: EndpointReleasedDef,
    ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition.path, definition.method.name))

    override fun version(definition: EndpointReleasedDef): Int = definition.version

    override fun name(definition: EndpointReleasedDef): String = EndpointRouteKey.of(definition.method, definition.path)

    override fun encode(
        definition: EndpointReleasedDef,
        formatVersion: Int,
    ): ByteArray {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val node = PromotionCodecSupport.MAPPER.createObjectNode()
        node.put("path", definition.path)
        node.put("method", definition.method.name)
        node.put("version", definition.version)
        node.put("body_hash", definition.bodyHash)
        node.put("pipeline", definition.body.pipelineName)
        node.put("pipeline_version", definition.body.pipelineVersion)
        node.put("timeout_seconds", definition.body.timeoutSeconds)
        node.put("description", definition.body.description)
        return PromotionCodecSupport.MAPPER.writeValueAsBytes(node)
    }

    override fun decode(
        bytes: ByteArray,
        formatVersion: Int,
        limits: CodecLimits,
    ): EndpointReleasedDef {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        val obj = PromotionCodecSupport.decodeBoundedObject(bytes, limits, ALLOWED_FIELDS)
        val path = requireNonEmptyText(obj, "path")
        val method =
            EndpointMethod.of(requireNonEmptyText(obj, "method"))
                ?: throw IllegalArgumentException("unsupported endpoint method")
        val version = requirePositiveInt(obj, "version")
        val bodyHash = requireNonEmptyText(obj, "body_hash")
        val body =
            EndpointVersionBody(
                pipelineName = requireNonEmptyText(obj, "pipeline"),
                pipelineVersion = requirePositiveInt(obj, "pipeline_version"),
                timeoutSeconds = requirePositiveInt(obj, "timeout_seconds"),
                description = requireNotNull(optionalText(obj, "description")) { "missing description" },
            )
        return EndpointReleasedDef(path, method, version, bodyHash, body)
    }

    override fun digest(
        definition: EndpointReleasedDef,
        formatVersion: Int,
    ): String {
        PromotionCodecSupport.requireFormat1(descriptor.key, formatVersion)
        return endpoints.hashOf(definition.body)
    }

    override fun declaredPins(
        scope: OwnerScope,
        definition: EndpointReleasedDef,
    ): List<DeclaredPin> {
        PromotionCodecSupport.requireWorkspace(scope)
        return listOf(
            DeclaredPin(
                family = FamilyKey.PIPELINE,
                lookupKey = definition.body.pipelineName,
                version = definition.body.pipelineVersion,
                directKey = null,
            ),
        )
    }

    override fun pins(
        scope: OwnerScope,
        definition: EndpointReleasedDef,
    ): List<ExactPin> {
        val ws = PromotionCodecSupport.requireWorkspace(scope)
        val view =
            SingleRepositoryPinView(
                scope = scope,
                resolve = { _, lookupKey, _ ->
                    pipelines.findByNameAnyStatus(ws, lookupKey)?.id?.let {
                        ScopedObjectKey(scope, LogicalObjectKey.of(it.toString()))
                    }
                },
                lookupHash = { _, key, version ->
                    PromotionCodecSupport.uuidOrNull(key)?.let { pipelines.findVersionDetail(ws, it, version)?.bodyHash }
                },
            )
        return PromotionPinResolver.resolveExactPinsWithFallback(view, declaredPins(scope, definition))
    }

    override fun requirements(
        scope: OwnerScope,
        definition: EndpointReleasedDef,
    ): List<LocalRequirement> = emptyList()

    override fun impact(
        scope: OwnerScope,
        definition: EndpointReleasedDef,
    ): ImpactFacts =
        ImpactFacts(
            bindings = listOf("${definition.method.name} ${definition.path}"),
            changedDependencies = pins(scope, definition),
            uncertain = true,
            notes = listOf("published_route_exposure"),
        )

    override fun activation(
        scope: OwnerScope,
        definition: EndpointReleasedDef,
    ): ActivationConstraints =
        ActivationConstraints(
            requiresApproval = true,
            routinePresentationOnly = false,
            stickyPointer = true,
            firstInstallSelectsHighest = false,
            notes = listOf("new_or_changed_route_requires_target_review"),
        )

    override fun isPresentationOnlyChange(
        previous: EndpointReleasedDef,
        incoming: EndpointReleasedDef,
    ): Boolean =
        previous.method == incoming.method &&
            previous.path == incoming.path &&
            previous.body.copy(description = "") == incoming.body.copy(description = "")

    private fun routeOf(key: ScopedObjectKey): Pair<String, EndpointMethod>? {
        val components = key.key.components
        if (components.size == 2) {
            val method = EndpointMethod.of(components[1]) ?: return null
            return components[0] to method
        }
        val parsed = EndpointRouteKey.parse(components.first()) ?: return null
        return parsed.path to parsed.method
    }

    private companion object {
        val ALLOWED_FIELDS =
            setOf("path", "method", "version", "body_hash", "pipeline", "pipeline_version", "timeout_seconds", "description")
    }
}

private fun requireNonEmptyText(
    obj: ObjectNode,
    field: String,
): String {
    val node = obj.get(field) ?: throw IllegalArgumentException("missing required field '$field'")
    require(node.isTextual && node.asText().isNotEmpty()) { "field '$field' must be a non-empty string" }
    return node.asText()
}

private fun requirePositiveInt(
    obj: ObjectNode,
    field: String,
): Int {
    val node = obj.get(field) ?: throw IllegalArgumentException("missing required field '$field'")
    require(node.isIntegralNumber && node.canConvertToInt() && node.intValue() >= 1) {
        "field '$field' must be a positive integer"
    }
    return node.intValue()
}

/** A present field must be a JSON string (a null is refused too); absent is null. */
private fun optionalText(
    obj: ObjectNode,
    field: String,
): String? {
    val node = obj.get(field) ?: return null
    require(node.isTextual) { "field '$field' must be a string" }
    return node.asText()
}

private fun optionalBoolean(
    obj: ObjectNode,
    field: String,
): Boolean? {
    val node = obj.get(field) ?: return null
    require(node.isBoolean) { "field '$field' must be a boolean" }
    return node.booleanValue()
}

/** The lifecycle fields the four UUID-identified families carry beside their body. */
private class ReleaseEnvelope(
    val id: UUID,
    val name: String,
    val version: Int,
    val bodyHash: String,
    val releasedAt: Instant?,
)

private val ENVELOPE_FIELDS = setOf("id", "name", "version", "body_hash", "released_at")

private fun envelopeOf(obj: ObjectNode): ReleaseEnvelope {
    val idText = requireNonEmptyText(obj, "id")
    val id = runCatching { UUID.fromString(idText) }.getOrNull()?.takeIf { it.toString() == idText.lowercase() }
    val releasedAt = optionalText(obj, "released_at")
    return ReleaseEnvelope(
        id = requireNotNull(id) { "field 'id' must be a UUID" },
        name = requireNonEmptyText(obj, "name"),
        version = requirePositiveInt(obj, "version"),
        bodyHash = requireNonEmptyText(obj, "body_hash"),
        releasedAt =
            releasedAt?.let {
                requireNotNull(runCatching { Instant.parse(it) }.getOrNull()) { "field 'released_at' must be an ISO-8601 instant" }
            },
    )
}
