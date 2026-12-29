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
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Closed editorial body validation, canonical create-receipt digesting, and shape compatibility checks
 * (B 88–90, 133–135, 255, 359, 378; I 179, 305–307; P5 A1–A3).
 */
object EditorialValidation {
    private val slugGrammar = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")

    /** B 255: 1..63 lowercase ASCII slug bytes with no escapes, percent-encoding or repeated hyphens. */
    fun validSlug(slug: String): Boolean =
        slug.length in 1..EditorialLimits.MAX_SLUG_LENGTH &&
            slugGrammar.matches(slug) &&
            SLUG.matches(slug)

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
    ): Map<String, Any?> {
        if (rawBytes.size.toLong() > maxBytes) payloadTooLarge(maxBytes)
        val limits = StructuredBodyLimits(maxBytes, minOf(RequestLimits.MAX_NESTING_DEPTH, StructuredBodyLimits.MAX_DEPTH))
        return when (val decoded = StructuredBodyDecoder(limits).decode(rawBytes)) {
            is StructuredBodyDecoding.Decoded -> {
                (decoded.body as? StructuredBody.ObjectRoot)?.members
                    ?: invalidJson("Body must be one JSON object")
            }

            else -> {
                invalidJson("Body must be strict UTF-8 JSON without duplicate keys")
            }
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
            if (fieldId !in allowedPublic) bindingInvalid("Requested field '$fieldId' not in public projection")
            val field = shape.fieldMap.getValue(fieldId)
            when (val check = presentation.validateField(field, shape.fields)) {
                FieldCheck.Valid, FieldCheck.LocalCurrencyMissing -> Unit
                is FieldCheck.InvalidDescriptor -> bindingInvalid(check.message)
                FieldCheck.LimitExceeded -> bindingInvalid("Display scale limit")
            }
        }
    }

    /** Compact UTF-8 byte length of a raw or projected row for binding byte budgets. */
    fun canonicalRowBytes(values: Map<String, PagesValue?>): Long = DemoChecker.canonicalBytes(values)

    /** Compact UTF-8 byte length of raw JSONB payload text. */
    fun rawJsonBytes(json: String): Long = json.toByteArray(Charsets.UTF_8).size.toLong()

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
                if (orig == null) targetField.nullable else orig.type == targetField.type
            }
        if (!structuralOk) return false
        val issues = mutableListOf<RecordIssue>()
        val reParsed = linkedMapOf<String, PagesValue?>()
        targetFields.forEach { parseEditorField(it, rawMap, normalizeAbsentNullable = true, reParsed, issues) }
        if (issues.isEmpty()) validatePresentationValues(targetFields, targetShape.fields, reParsed, presentation, issues)
        return issues.isEmpty()
    }

    /**
     * Checks whether switching a site/type editor mapping to [proposed] is compatible with all [liveRevisions]
     * and all [exposedReaders] (B 378, P5 A3). Added public fields not already approved by an exposed reader
     * do not silently widen that reader; breaking changes or missing required fields refuse with false.
     */
    fun isMappingSwitchCompatible(
        proposed: EditorialShape,
        liveRevisions: List<Pair<LiveRecordRevision, EditorialShape>>,
        exposedReaders: List<ExposedReaderRequirement>,
        presentation: PagesPresentation,
    ): Boolean {
        val readersOk = exposedReaders.all { readerCompatibleWithShape(proposed, it) }
        val revisionsOk =
            liveRevisions.all { (rev, revShape) ->
                revisionCompatibleWithSwitch(rev, revShape, proposed, exposedReaders, presentation)
            }
        return readersOk && revisionsOk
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
        if (proposed.type != reader.type) return false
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

    private fun payloadTooLarge(maxBytes: Long): Nothing =
        throw DatapipelinesException(
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
            "Editorial payload exceeds max-request-bytes ($maxBytes)",
            mapOf("setting" to "max-request-bytes", "limit" to maxBytes),
        )

    private fun invalidJson(message: String): Nothing =
        throw EditorialValidationException(listOf(RecordIssue("", PagesErrorCodes.CONTENT_INVALID_RECORD, message)))

    private fun bindingInvalid(message: String): Nothing = throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, message)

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
