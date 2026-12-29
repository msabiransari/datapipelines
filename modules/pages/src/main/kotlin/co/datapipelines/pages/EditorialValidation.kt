package co.datapipelines.pages

import co.datapipelines.pages.internal.DemoChecker
import co.datapipelines.pages.internal.SLUG
import co.datapipelines.pages.internal.StructuredDecoder
import co.datapipelines.pages.internal.WireValues
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import co.datapipelines.typesystem.body.StructuredBodyLimits
import co.datapipelines.typesystem.body.StructuredBodyRefusalReason
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * Closed editorial body validation, canonical create-receipt digesting, and shape compatibility checks
 * (B 88–90, 133–135, 255, 359, 378; I 179, 305–307; P5 A1–A3).
 */
@Suppress("TooManyFunctions")
object EditorialValidation {
    /** Effective JSON container nesting ceiling shared by wire and programmatic submissions (= 64). */
    val MAX_WIRE_NESTING_DEPTH: Int = minOf(RequestLimits.MAX_NESTING_DEPTH, StructuredBodyLimits.MAX_DEPTH)

    private val slugGrammar = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
    private val createEnvelopeKeys = setOf("slug", "shape_version", "values")
    private val replaceEnvelopeKeys = setOf("expected_revision", "slug", "shape_version", "values")

    /** B 255: 1..63 lowercase ASCII slug bytes with no escapes, percent-encoding or repeated hyphens. */
    fun validSlug(slug: String): Boolean =
        slug.length in 1..EditorialLimits.MAX_SLUG_LENGTH &&
            slugGrammar.matches(slug) &&
            SLUG.matches(slug)

    /** Resolves a detail path for [slug] under [pathPrefix], returning null when shadowed by [literalPaths]. */
    fun detailLinkOrNull(
        slug: String,
        pathPrefix: String,
        literalPaths: Set<String>,
    ): String? {
        val path = if (pathPrefix == "/") "/$slug" else "${pathPrefix.trimEnd('/')}/$slug"
        return if (path in literalPaths) null else path
    }

    /** Counts UTF-8 input bytes incrementally before materializing; refuses excess with 413 `page.limit_exceeded`. */
    fun readBoundedBytes(
        input: InputStream,
        maxBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw DatapipelinesException(
                    PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                    "Editorial payload exceeds max-request-bytes ($maxBytes)",
                    mapOf("setting" to "max-request-bytes", "limit" to maxBytes),
                )
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    /** Enforces [maxBytes] and strict no-duplicate-key JSON decoding using [RequestLimits] nesting constraints. */
    fun decodeStrictJsonObject(
        rawBytes: ByteArray,
        maxBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    ): Map<String, Any?> = decodeStrictJsonObjectStream(rawBytes.inputStream(), maxBytes).first

    /**
     * Streams one raw UTF-8 JSON object incrementally via [StructuredBodyDecoder], counting raw bytes
     * before materialization and refusing excess bytes with 413 `page.limit_exceeded` and invalid UTF-8,
     * duplicate keys, trailing tokens, non-object roots, or excess depth (> 64) with 400 `content.invalid_record`.
     */
    fun decodeStrictJsonObjectStream(
        input: InputStream,
        maxBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    ): Pair<Map<String, Any?>, Long> {
        val counter = ByteCountingInputStream(input)
        val limits = StructuredBodyLimits(maxBytes, MAX_WIRE_NESTING_DEPTH)
        return when (val decoded = StructuredBodyDecoder(limits).decode(counter)) {
            is StructuredBodyDecoding.Decoded -> {
                val members =
                    (decoded.body as? StructuredBody.ObjectRoot)?.members
                        ?: EditorialWireHelpers.invalidJson("Body must be one JSON object")
                members to counter.bytesRead
            }

            is StructuredBodyDecoding.Refused -> {
                if (decoded.refusal.reason == StructuredBodyRefusalReason.TOO_MANY_BYTES) {
                    EditorialWireHelpers.payloadTooLarge(maxBytes)
                }
                val reason = decoded.refusal.reason
                val issueCode = if (reason == StructuredBodyRefusalReason.TOO_DEEP) reason.wire else PagesErrorCodes.CONTENT_INVALID_RECORD
                EditorialWireHelpers.invalidJson("Body refused: ${reason.wire}", issueCode)
            }
        }
    }

    /** Single-producer wire decoding for closed `Create` `{slug, shape_version, values}` envelopes. */
    fun decodeCreateWire(
        rawUtf8: InputStream,
        idempotencyKey: String,
        resolveShape: (String) -> RecordShapePin,
        maxBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    ): RecordCommand.Create {
        val (root, byteCount) = decodeStrictJsonObjectStream(rawUtf8, maxBytes)
        EditorialWireHelpers.requireClosedEnvelopeKeys(root, createEnvelopeKeys)
        val slug = root["slug"] as? String ?: EditorialWireHelpers.invalidField("slug", "slug must be a string")
        val shapeRef =
            root["shape_version"] as? String ?: EditorialWireHelpers.invalidField("shape_version", "shape_version must be a string")
        val values = EditorialWireHelpers.extractValuesMap(root["values"])
        return RecordCommand.Create(
            slug = slug,
            shapeVersion = resolveShape(shapeRef),
            values = values,
            idempotencyKey = idempotencyKey,
            wireByteCount = byteCount,
        )
    }

    /** Single-producer wire decoding for closed `Replace` `{expected_revision, slug, shape_version, values}` envelopes. */
    fun decodeReplaceWire(
        recordId: UUID,
        rawUtf8: InputStream,
        resolveShape: (String) -> RecordShapePin,
        maxBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    ): RecordCommand.Replace {
        val (root, byteCount) = decodeStrictJsonObjectStream(rawUtf8, maxBytes)
        EditorialWireHelpers.requireClosedEnvelopeKeys(root, replaceEnvelopeKeys)
        val expectedRev = EditorialWireHelpers.extractExpectedRevision(root["expected_revision"])
        val slug = root["slug"] as? String ?: EditorialWireHelpers.invalidField("slug", "slug must be a string")
        val shapeRef =
            root["shape_version"] as? String ?: EditorialWireHelpers.invalidField("shape_version", "shape_version must be a string")
        val values = EditorialWireHelpers.extractValuesMap(root["values"])
        return RecordCommand.Replace(
            recordId = recordId,
            expectedRevision = expectedRev,
            slug = slug,
            shapeVersion = resolveShape(shapeRef),
            values = values,
            wireByteCount = byteCount,
        )
    }

    /**
     * Enforces identical byte-ceiling (`maxBytes`) and container-depth (`64`) budgets on programmatic and wire
     * `Create`/`Replace` commands before any reservation or database effect.
     */
    fun enforceCommandBounds(
        command: RecordCommand,
        maxBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
    ) {
        val (wireBytes, envelope) =
            when (command) {
                is RecordCommand.Create -> {
                    command.wireByteCount to
                        linkedMapOf<String, Any?>(
                            "shape_version" to "${command.shapeVersion.shapeName}@${command.shapeVersion.shapeVersion}",
                            "slug" to command.slug,
                            "values" to command.values,
                        )
                }

                is RecordCommand.Replace -> {
                    command.wireByteCount to
                        linkedMapOf<String, Any?>(
                            "expected_revision" to command.expectedRevision,
                            "shape_version" to "${command.shapeVersion.shapeName}@${command.shapeVersion.shapeVersion}",
                            "slug" to command.slug,
                            "values" to command.values,
                        )
                }

                else -> {
                    return
                }
            }
        if (wireBytes != null && wireBytes > maxBytes) EditorialWireHelpers.payloadTooLarge(maxBytes)
        val limits = StructuredBodyLimits(maxBytes, MAX_WIRE_NESTING_DEPTH)
        val canonicalEstimate = EditorialWireHelpers.boundedCanonicalByteEstimate(envelope, maxBytes)
        if (canonicalEstimate > maxBytes) EditorialWireHelpers.payloadTooLarge(maxBytes)
        val structuralRefusal = limits.refusalOf(envelope)
        if (structuralRefusal != null) {
            if (structuralRefusal == StructuredBodyRefusalReason.TOO_MANY_BYTES) EditorialWireHelpers.payloadTooLarge(maxBytes)
            EditorialWireHelpers.invalidJson("Submission refused: ${structuralRefusal.wire}")
        }
    }

    /** Decodes a persisted canonical shape body into an [EditorialShape] for editorial commands. */
    fun decodeShape(
        pin: RecordShapePin,
        canonicalBody: ByteArray,
        presentation: PagesPresentation,
    ): EditorialShape {
        val context =
            CompileContext(
                workspaceId = "00000000-0000-0000-0000-000000000000",
                kind = DesignKind.SHAPE,
                operation = DesignOperation.VALIDATE,
                origin = BodyOrigin.STORED,
                limits = DesignLimits(),
                resolver = EmptyShapeResolver,
                reader = EmptySourceReader,
                presentation = presentation,
            )
        val compiled =
            Pages.compiler().compile(canonicalBody, context) as? CompileResult.Compiled
                ?: throw DatapipelinesException(
                    PagesErrorCodes.PAGE_INCOMPATIBLE,
                    "Stored shape ${pin.shapeName}@${pin.shapeVersion} invalid",
                )
        val summary = checkNotNull(compiled.design.shapeSummary)
        return EditorialShape(pin, summary.fields, summary.publicProjection, summary.editorProjection)
    }

    /**
     * Validates a closed `projections.editor` body (slug + values) against [shape] and [presentation].
     * Absent nullable editor fields are normalized to `null` in the returned canonical value map.
     */
    fun validateEditorSubmission(
        slug: String,
        rawValues: Map<String, Any?>,
        shape: EditorialShape,
        presentation: PagesPresentation,
        normalizeAbsentNullable: Boolean = true,
    ): Map<String, PagesValue?> {
        val issues = mutableListOf<RecordIssue>()
        if (!validSlug(slug)) {
            issues += RecordIssue("slug", PagesErrorCodes.CONTENT_INVALID_RECORD, "Slug must match 1..63 lowercase ASCII segments")
        }
        val allowedIds = shape.editorIds.toSet()
        for (key in rawValues.keys) {
            if (key !in allowedIds) {
                issues += RecordIssue("/values/$key", PagesErrorCodes.CONTENT_INVALID_RECORD, "Unknown or non-editor field '$key'")
            }
        }
        val parsed = linkedMapOf<String, PagesValue?>()
        for (field in shape.editorFields) {
            parseEditorField(field, rawValues, normalizeAbsentNullable, parsed, issues)
        }
        if (issues.isEmpty()) {
            validatePresentationValues(shape.editorFields, shape.fields, parsed, presentation, issues)
        }
        if (issues.isNotEmpty()) throw EditorialValidationException(issues)
        return parsed
    }

    /** Revalidates stored working values and slug against the revision's original [shape] before publish. */
    fun validateStoredRevision(
        slug: String,
        payloadJson: String,
        shape: EditorialShape,
        presentation: PagesPresentation,
    ): Map<String, PagesValue?> {
        val raw =
            decodePayloadMap(payloadJson)
                ?: throw EditorialValidationException(
                    listOf(RecordIssue("/values", PagesErrorCodes.CONTENT_INVALID_RECORD, "Stored payload is malformed")),
                )
        return validateEditorSubmission(slug, raw, shape, presentation, normalizeAbsentNullable = true)
    }

    /**
     * Deterministic SHA-256 hex digest over canonical UTF-8 JSON of `{shape_version, slug, values}` (P5 A1).
     * Canonicalizes typed wire values under the submitted shape, normalizes absent nullable fields to `null`,
     * and preserves exact slug bytes.
     */
    fun canonicalCreateDigest(
        slug: String,
        shape: EditorialShape,
        canonicalValues: Map<String, PagesValue?>,
    ): String {
        val wireValues = linkedMapOf<String, Any?>()
        for (fieldId in shape.editorIds.sorted()) {
            wireValues[fieldId] = WireValues.wire(canonicalValues[fieldId])
        }
        val envelope =
            linkedMapOf<String, Any?>(
                "shape_version" to "${shape.pin.shapeName}@${shape.pin.shapeVersion}",
                "slug" to slug,
                "values" to wireValues,
            )
        val canonical =
            requireNotNull(StructuredBody.ObjectRoot(envelope).canonical()) { "Create envelope cannot canonicalize" }
                .toByteArray(Charsets.UTF_8)
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical))
    }

    /** Encodes validated editorial or public values as compact canonical JSONB text. */
    fun encodeCanonicalPayload(
        fieldOrder: List<String>,
        values: Map<String, PagesValue?>,
    ): String {
        val wire = linkedMapOf<String, Any?>()
        for (fieldId in fieldOrder) {
            wire[fieldId] = WireValues.wire(values[fieldId])
        }
        return requireNotNull(StructuredBody.ObjectRoot(wire).canonical()) { "Payload cannot canonicalize" }
    }

    /** Decodes a stored JSONB payload object into raw wire values. */
    fun decodePayloadMap(json: String): Map<String, Any?>? {
        val bytes = json.toByteArray(Charsets.UTF_8)
        return StructuredDecoder.decode(bytes, maxOf(bytes.size.toLong(), LimitSetting.MAX_DESIGN_BYTES.ceiling))
    }

    /** Projects and validates approved fields for public or working-preview output, filling missing nullable fields with null. */
    fun projectAndValidateRow(
        rawPayload: Map<String, Any?>,
        targetShape: EditorialShape,
        selectedFields: List<String>,
        presentation: PagesPresentation,
    ): Map<String, PagesValue?> {
        val allowedPublic = targetShape.publicIds.toSet()
        for (fieldId in selectedFields) {
            if (fieldId !in allowedPublic) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, "Field '$fieldId' is not in public projection")
            }
        }
        val fieldList = selectedFields.map { targetShape.fieldMap.getValue(it) }
        val parsed = linkedMapOf<String, PagesValue?>()
        val issues = mutableListOf<RecordIssue>()
        for (field in fieldList) {
            parseEditorField(field, rawPayload, normalizeAbsentNullable = true, parsed, issues)
        }
        if (issues.isEmpty()) {
            validatePresentationValues(fieldList, targetShape.fields, parsed, presentation, issues)
        }
        if (issues.isNotEmpty()) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, "Row failed projection validation: ${issues.first().path}")
        }
        return parsed
    }

    /** Validates every displayed field descriptor before row iteration, even on zero rows (B §4, P5 A3). */
    fun validateBindingDescriptors(
        shape: EditorialShape,
        selectedFields: List<String>,
        presentation: PagesPresentation,
    ) {
        val allowedPublic = shape.publicIds.toSet()
        for (fieldId in selectedFields) {
            if (fieldId !in allowedPublic) EditorialWireHelpers.bindingInvalid("Requested field '$fieldId' not in public projection")
            val field = shape.fieldMap.getValue(fieldId)
            when (val check = presentation.validateField(field, shape.fields)) {
                FieldCheck.Valid, FieldCheck.LocalCurrencyMissing -> Unit
                is FieldCheck.InvalidDescriptor -> EditorialWireHelpers.bindingInvalid(check.message)
                FieldCheck.LimitExceeded -> EditorialWireHelpers.bindingInvalid("Display scale limit")
            }
        }
    }

    /** Compact UTF-8 byte length of a raw or projected row for binding byte budgets. */
    fun canonicalRowBytes(values: Map<String, PagesValue?>): Long = DemoChecker.canonicalBytes(values)

    /** Compact UTF-8 byte length of JSON payload text, stripping PostgreSQL `jsonb::text` separator spaces outside strings. */
    fun rawJsonBytes(json: String): Long = compactJsonByteLength(json.toByteArray(Charsets.UTF_8))

    /** Counts compact UTF-8 JSON bytes (excluding ASCII whitespace outside string literals). */
    fun compactJsonByteLength(utf8: ByteArray): Long {
        var count = 0L
        var inString = false
        var escaped = false
        for (b in utf8) {
            if (inString) {
                count++
                if (escaped) {
                    escaped = false
                } else if (b == '\\'.code.toByte()) {
                    escaped = true
                } else if (b == '"'.code.toByte()) {
                    inString = false
                }
            } else if (!isJsonWhitespace(b)) {
                count++
                if (b == '"'.code.toByte()) inString = true
            }
        }
        return count
    }

    internal fun isJsonWhitespace(b: Byte): Boolean =
        b == ' '.code.toByte() || b == '\t'.code.toByte() || b == '\n'.code.toByte() || b == '\r'.code.toByte()

    /** Verifies two shape field definitions preserve type and semantic meaning (display, scale, precision, choices). */
    fun fieldMeaningCompatible(
        existing: PagesField,
        proposed: PagesField,
    ): Boolean =
        existing.type == proposed.type &&
            existing.display == proposed.display &&
            existing.displayScale == proposed.displayScale &&
            existing.precision == proposed.precision &&
            existing.scale == proposed.scale &&
            existing.choices == proposed.choices

    /**
     * Checks working-preview field projection safety against the active mapping [activeShape], the target
     * binding shape [targetShape], and optionally a working revision's original shape [revisionShape].
     * Never exposes any column that is editor-only on [activeShape] or [revisionShape] unless promoted via an
     * approved active mapping switch.
     */
    fun isWorkingPreviewCompatible(
        activeShape: EditorialShape,
        targetShape: EditorialShape,
        selectedFields: List<String>,
        revisionShape: EditorialShape? = null,
    ): Boolean {
        val targetPublic = targetShape.publicIds.toSet()
        val activePublic = activeShape.publicIds.toSet()
        if (!targetPublic.containsAll(selectedFields) || !activePublic.containsAll(selectedFields)) return false
        val activeCompatible =
            selectedFields.all { fieldId ->
                val aField = activeShape.fieldMap[fieldId]
                val tField = targetShape.fieldMap[fieldId]
                aField != null && tField != null && fieldCompatibleForReader(aField, tField)
            }
        if (!activeCompatible) return false
        if (revisionShape == null) return true
        val revPublic = revisionShape.publicIds.toSet()
        val revEditorOnly = revisionShape.editorIds.toSet() - revPublic
        val switchedActive =
            activeShape.pin.shapeId != revisionShape.pin.shapeId ||
                activeShape.pin.shapeVersion != revisionShape.pin.shapeVersion
        return selectedFields.all { fieldId ->
            val wasEditorOnly = fieldId in revEditorOnly
            val allowedBySwitch = !wasEditorOnly || (switchedActive && fieldId in activePublic)
            val rField = revisionShape.fieldMap[fieldId]
            val tField = targetShape.fieldMap.getValue(fieldId)
            val typeOk = if (rField == null) tField.nullable else fieldCompatibleForReader(rField, tField)
            allowedBySwitch && typeOk
        }
    }

    /**
     * Checks whether an existing revision (with [values] valid under [revisionShape]) is compatible with
     * [targetShape] across [requiredFields], accepting compatible label edits and optional nullable additions.
     */
    fun isCompatibleWithTarget(
        values: Map<String, PagesValue?>,
        revisionShape: EditorialShape,
        targetShape: EditorialShape,
        requiredFields: List<String>,
        presentation: PagesPresentation,
    ): Boolean {
        val inProjection =
            targetShape.publicIds.toSet().containsAll(requiredFields) ||
                targetShape.editorIds.toSet().containsAll(requiredFields)
        val targetFields = requiredFields.mapNotNull { targetShape.fieldMap[it] }
        if (!inProjection || targetFields.size != requiredFields.size) return false
        val rawMap = values.mapValues { WireValues.wire(it.value) }
        val structuralOk =
            targetFields.all { targetField ->
                val orig = revisionShape.fieldMap[targetField.id]
                if (orig == null) targetField.nullable else fieldMeaningCompatible(orig, targetField)
            }
        if (!structuralOk) return false
        val issues = mutableListOf<RecordIssue>()
        val reParsed = linkedMapOf<String, PagesValue?>()
        targetFields.forEach { parseEditorField(it, rawMap, normalizeAbsentNullable = true, reParsed, issues) }
        if (issues.isEmpty()) validatePresentationValues(targetFields, targetShape.fields, reParsed, presentation, issues)
        return issues.isEmpty()
    }

    /**
     * Checks whether switching a site/type editor mapping from [previousShape] to [proposed] is compatible with
     * [previousShape], all [liveRevisions], and all [exposedReaders], and whether any public-projection widening
     * matches the exact [approvedAddedPublicFields] set (B 265, 378; P5 A3).
     */
    @Suppress("LongParameterList")
    fun isMappingSwitchCompatible(
        previousShape: EditorialShape?,
        proposed: EditorialShape,
        liveRevisions: List<Pair<LiveRecordRevision, EditorialShape>>,
        exposedReaders: List<ExposedReaderRequirement>,
        presentation: PagesPresentation,
        approvedAddedPublicFields: Set<String> = emptySet(),
    ): Boolean {
        val previousOk = previousShape == null || previousShapeCompatibleWithProposed(previousShape, proposed)
        val wideningOk = publicWideningApproved(previousShape, proposed, liveRevisions, approvedAddedPublicFields)
        val readersOk = exposedReaders.all { readerCompatibleWithShape(proposed, it) }
        val revisionsOk =
            liveRevisions.all { (rev, revShape) ->
                revisionCompatibleWithSwitch(rev, revShape, proposed, exposedReaders, presentation)
            }
        return previousOk && wideningOk && readersOk && revisionsOk
    }

    /** Backwards-compatible overload when there is no prior mapping (e.g., pure domain unit checks). */
    fun isMappingSwitchCompatible(
        proposed: EditorialShape,
        liveRevisions: List<Pair<LiveRecordRevision, EditorialShape>>,
        exposedReaders: List<ExposedReaderRequirement>,
        presentation: PagesPresentation,
    ): Boolean = isMappingSwitchCompatible(null, proposed, liveRevisions, exposedReaders, presentation, emptySet())

    private fun previousShapeCompatibleWithProposed(
        previous: EditorialShape,
        proposed: EditorialShape,
    ): Boolean {
        val proposedPublic = proposed.publicIds.toSet()
        if (!proposedPublic.containsAll(previous.publicIds)) return false
        return previous.fields.all { prevField ->
            val nextField = proposed.fieldMap[prevField.id]
            if (prevField.id in previous.publicIds) {
                nextField != null && fieldCompatibleForReader(nextField, prevField)
            } else {
                nextField == null || fieldMeaningCompatible(prevField, nextField)
            }
        }
    }

    private fun publicWideningApproved(
        previous: EditorialShape?,
        proposed: EditorialShape,
        liveRevisions: List<Pair<LiveRecordRevision, EditorialShape>>,
        approvedAddedPublicFields: Set<String>,
    ): Boolean {
        val proposedPublic = proposed.publicIds.toSet()
        val baselinePublic =
            when {
                previous != null -> previous.publicIds.toSet()
                liveRevisions.isNotEmpty() -> liveRevisions.map { it.second.publicIds.toSet() }.reduce { a, b -> a intersect b }
                else -> proposedPublic
            }
        val addedPublic = proposedPublic - baselinePublic
        return approvedAddedPublicFields == addedPublic
    }

    private fun readerCompatibleWithShape(
        proposed: EditorialShape,
        reader: ExposedReaderRequirement,
    ): Boolean =
        proposed.publicIds.toSet().containsAll(reader.fields) &&
            reader.fields.all { fieldId ->
                val pField = proposed.fieldMap[fieldId]
                val rField = reader.shape.fieldMap[fieldId]
                pField != null && rField != null && fieldCompatibleForReader(pField, rField)
            }

    private fun revisionCompatibleWithSwitch(
        rev: LiveRecordRevision,
        revShape: EditorialShape,
        proposed: EditorialShape,
        exposedReaders: List<ExposedReaderRequirement>,
        presentation: PagesPresentation,
    ): Boolean {
        val raw = decodePayloadMap(rev.payloadJson) ?: return false
        val validated =
            runCatching { validateEditorSubmission(rev.slug, raw, revShape, presentation) }.getOrNull() ?: return false
        val fitsProposed = isCompatibleWithTarget(validated, revShape, proposed, proposed.editorIds, presentation)
        return fitsProposed &&
            exposedReaders.all { reader ->
                isCompatibleWithTarget(validated, revShape, reader.shape, reader.fields, presentation)
            }
    }

    /** Checks whether a working revision can be published against the active mapping and all live exposed readers. */
    fun isPublishCompatible(
        workingValues: Map<String, PagesValue?>,
        workingShape: EditorialShape,
        activeMapping: EditorialShape?,
        exposedReaders: List<ExposedReaderRequirement>,
        presentation: PagesPresentation,
    ): Boolean {
        if (activeMapping != null &&
            !isCompatibleWithTarget(workingValues, workingShape, activeMapping, activeMapping.publicIds, presentation)
        ) {
            return false
        }
        for (reader in exposedReaders) {
            if (!isCompatibleWithTarget(workingValues, workingShape, reader.shape, reader.fields, presentation)) {
                return false
            }
        }
        return true
    }

    private fun fieldCompatibleForReader(
        proposed: PagesField,
        reader: PagesField,
    ): Boolean {
        if (!fieldMeaningCompatible(reader, proposed)) return false
        if (proposed.nullable && !reader.nullable) return false
        return true
    }

    private fun parseEditorField(
        field: PagesField,
        rawValues: Map<String, Any?>,
        normalizeAbsentNullable: Boolean,
        out: MutableMap<String, PagesValue?>,
        issues: MutableList<RecordIssue>,
    ) {
        if (field.id !in rawValues) {
            if (normalizeAbsentNullable && field.nullable) {
                out[field.id] = null
            } else {
                issues += RecordIssue("/values/${field.id}", PagesErrorCodes.CONTENT_INVALID_RECORD, "Missing required field '${field.id}'")
            }
            return
        }
        when (val read = WireValues.read(field, rawValues[field.id])) {
            is WireValues.Read.Value -> out[field.id] = read.value
            is WireValues.Read.Refused -> issues += RecordIssue("/values/${field.id}", PagesErrorCodes.CONTENT_INVALID_RECORD, read.reason)
        }
    }

    private fun validatePresentationValues(
        checkedFields: List<PagesField>,
        allShapeFields: List<PagesField>,
        values: Map<String, PagesValue?>,
        presentation: PagesPresentation,
        issues: MutableList<RecordIssue>,
    ) {
        for (field in checkedFields) {
            validateSinglePresentationField(field, allShapeFields, values, presentation, issues)
        }
    }

    private fun validateSinglePresentationField(
        field: PagesField,
        allShapeFields: List<PagesField>,
        values: Map<String, PagesValue?>,
        presentation: PagesPresentation,
        issues: MutableList<RecordIssue>,
    ) {
        val path = "/values/${field.id}"
        when (val descriptorCheck = presentation.validateField(field, allShapeFields)) {
            is FieldCheck.InvalidDescriptor -> {
                issues += RecordIssue(path, PagesErrorCodes.CONTENT_INVALID_RECORD, descriptorCheck.message)
                return
            }

            FieldCheck.LimitExceeded -> {
                issues += RecordIssue(path, PagesErrorCodes.CONTENT_INVALID_RECORD, "Display scale exceeds limit")
                return
            }

            FieldCheck.Valid, FieldCheck.LocalCurrencyMissing -> {}
        }
        val rowCurrency = (field.display as? PagesDisplay.RowMoney)?.let { (values[it.field] as? PagesValue.Text)?.value }
        when (val result = presentation.core.format(field, values[field.id], rowCurrency, validationOnly = true)) {
            is FormatResult.Formatted -> Unit
            is FormatResult.Mismatch -> issues += RecordIssue(path, PagesErrorCodes.CONTENT_INVALID_RECORD, result.message)
            FormatResult.LimitExceeded -> issues += RecordIssue(path, PagesErrorCodes.CONTENT_INVALID_RECORD, "Exceeds 1024 numeric digits")
            is FormatResult.Refused -> issues += RecordIssue(path, PagesErrorCodes.CONTENT_INVALID_RECORD, "Invalid display value")
        }
    }

    private class ByteCountingInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) bytesRead += n.toLong()
            return n
        }
    }

    private const val BUFFER_SIZE = 8_192

    private object EmptyShapeResolver : DesignResolver {
        override fun shape(
            workspaceId: String,
            reference: ObjectReference,
        ): ShapeResolution = ShapeResolution.NotFound

        override fun pipeline(
            workspaceId: String,
            reference: ObjectReference,
        ): PipelineResolution = PipelineResolution.NotFound
    }

    private object EmptySourceReader : SourceReader {
        override fun describe(request: DescribeRequest): DescribeOutcome = DescribeOutcome.ProviderUnavailable

        override fun read(request: ReadRequest): ReadOutcome = ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "No reader")
    }
}

private object EditorialWireHelpers {
    private const val CONTAINER_OVERHEAD_BYTES = 2L
    private const val KEY_QUOTES_COLON_BYTES = 3L
    private const val STRING_QUOTES_BYTES = 2L
    private const val SCALAR_MIN_BYTES = 1L

    fun requireClosedEnvelopeKeys(
        root: Map<String, Any?>,
        allowed: Set<String>,
    ) {
        val unknown = root.keys - allowed
        if (unknown.isNotEmpty()) invalidField(unknown.first(), "Unknown top-level key '${unknown.first()}'")
        val missing = allowed - root.keys
        if (missing.isNotEmpty()) invalidField(missing.first(), "Missing required top-level key '${missing.first()}'")
    }

    fun extractValuesMap(raw: Any?): Map<String, Any?> {
        val map = raw as? Map<*, *> ?: invalidField("/values", "values must be a JSON object")
        val out = LinkedHashMap<String, Any?>(map.size)
        map.forEach { (k, v) ->
            val key = k as? String ?: invalidField("/values", "values keys must be strings")
            out[key] = v
        }
        return out
    }

    fun extractExpectedRevision(raw: Any?): Long {
        val value =
            when (raw) {
                is Long -> raw
                is Int -> raw.toLong()
                else -> invalidField("expected_revision", "expected_revision must be a positive integer")
            }
        if (value <= 0L) invalidField("expected_revision", "expected_revision must be positive")
        return value
    }

    fun boundedCanonicalByteEstimate(
        root: Any?,
        limit: Long,
    ): Long {
        val stack = ArrayDeque<Any?>()
        stack.addLast(root)
        var bytes = 0L
        while (stack.isNotEmpty()) {
            bytes += estimateNode(stack.removeLast(), stack, limit - bytes)
            if (bytes > limit) return bytes
        }
        return bytes
    }

    private fun estimateNode(
        cur: Any?,
        stack: ArrayDeque<Any?>,
        remaining: Long,
    ): Long =
        when (cur) {
            is Map<*, *> -> {
                estimateMap(cur, stack, remaining)
            }

            is List<*> -> {
                cur.forEach { stack.addLast(it) }
                CONTAINER_OVERHEAD_BYTES
            }

            is String -> {
                cur.toByteArray(Charsets.UTF_8).size.toLong() + STRING_QUOTES_BYTES
            }

            else -> {
                SCALAR_MIN_BYTES
            }
        }

    private fun estimateMap(
        map: Map<*, *>,
        stack: ArrayDeque<Any?>,
        remaining: Long,
    ): Long {
        var added = CONTAINER_OVERHEAD_BYTES
        for ((k, v) in map) {
            val keyBytes = (k as? String)?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L
            added += keyBytes + KEY_QUOTES_COLON_BYTES
            if (added > remaining) return added
            stack.addLast(v)
        }
        return added
    }

    fun payloadTooLarge(maxBytes: Long): Nothing =
        throw DatapipelinesException(
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
            "Editorial payload exceeds max-request-bytes ($maxBytes)",
            mapOf("setting" to "max-request-bytes", "limit" to maxBytes),
        )

    fun invalidJson(
        message: String,
        issueCode: String = PagesErrorCodes.CONTENT_INVALID_RECORD,
    ): Nothing = throw EditorialValidationException(listOf(RecordIssue("", issueCode, message)))

    fun invalidField(
        path: String,
        message: String,
    ): Nothing = throw EditorialValidationException(listOf(RecordIssue(path, PagesErrorCodes.CONTENT_INVALID_RECORD, message)))

    fun bindingInvalid(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, message)
}
