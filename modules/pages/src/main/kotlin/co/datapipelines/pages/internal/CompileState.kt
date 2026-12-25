package co.datapipelines.pages.internal

import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.DesignIssue
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.FieldRequirement
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesErrorCodes

/**
 * Decodes one raw body into its object members, refusing past [maxBytes]; null for anything but one JSON object.
 * The compiler's seam for counting decoder calls.
 */
internal fun interface BodyDecoder {
    fun decode(
        bytes: ByteArray,
        maxBytes: Long,
    ): Map<String, Any?>?
}

/** Raised when a required describe or resolution cannot be answered; the compile returns provider-unavailable. */
internal class ProviderUnavailableSignal : RuntimeException("A required provider is unavailable") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The mutable state of one compile: its issues, the first deployment limit a stored body exceeds, every resolved
 * pin and the pins that are drafts.
 */
internal class CompileState(
    val context: CompileContext,
    private val decoder: BodyDecoder,
    structuralCode: String = PagesErrorCodes.PAGE_INVALID_DESIGN,
) {
    /** Decodes a stored body (a pinned shape) within the design byte ceiling; null when it is not one object. */
    fun decode(bytes: ByteArray): Map<String, Any?>? = decoder.decode(bytes, LimitSetting.MAX_DESIGN_BYTES.ceiling)

    /** The public pin of [pin], built through dependency-contract's declared pin for [family]. */
    fun declared(
        pin: DesignPin,
        family: String,
    ): DesignPin {
        val declared = DeclaredPin(FamilyKey(family), pin.name, pin.version, assertedBodyHash = pin.digest.ifEmpty { null })
        return DesignPin(declared.family.wire, declared.lookupKey, declared.version, pin.released, declared.assertedBodyHash.orEmpty())
    }

    val issues = Issues(structuralCode)
    val pins = mutableListOf<DesignPin>()
    val drafts = mutableListOf<DesignIssue>()
    val requirements = mutableListOf<FieldRequirement>()
    var limitRefusal: LimitSetting? = null
        private set

    val presentation: PresentationCore get() = context.presentation.core

    /**
     * Checks [observed] against the effective [setting]. A submitted body that exceeds it is invalid at [path]; a
     * stored one is refused with the setting, the first refusal winning.
     */
    fun limit(
        setting: LimitSetting,
        observed: Long,
        path: String,
    ): Boolean {
        val limit = context.limits.of(setting)
        if (observed <= limit) return true
        if (context.origin == BodyOrigin.STORED) {
            if (limitRefusal == null) limitRefusal = setting
        } else {
            issues.invalid(path, "Exceeds ${setting.key} ($limit)")
        }
        return false
    }

    /**
     * Checks a byte count against [setting]. A byte-size excess is refused with the setting (413) whether the body
     * is submitted or stored.
     */
    fun limitBytes(
        setting: LimitSetting,
        observed: Long,
    ): Boolean {
        if (observed <= context.limits.of(setting)) return true
        if (limitRefusal == null) limitRefusal = setting
        return false
    }

    /** Records a resolved [pin]; a draft also records the release conflict at [path]. */
    fun pin(
        pin: DesignPin,
        path: String,
    ) {
        if (pins.none { it.family == pin.family && it.name == pin.name && it.version == pin.version }) pins += pin
        if (!pin.released) drafts += DesignIssue(path, PagesErrorCodes.PAGE_CONFLICT, "A release needs released pins")
    }
}
