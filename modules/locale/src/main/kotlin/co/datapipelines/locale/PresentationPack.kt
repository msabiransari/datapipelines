package co.datapipelines.locale

import java.util.Locale

/**
 * What the code knows about each supported tag: its direction and its plural rule. Both stay out of the JSON
 * packs, so editing a translation cannot turn a page around. [LocalePacks.load] refuses a supported tag that has
 * no entry here.
 */
internal enum class PresentationPack(
    val tag: String,
    val direction: TextDirection,
    val plurals: PluralRule,
) {
    EN_US("en-US", TextDirection.LTR, PluralRule.ENGLISH),
    AR_AE("ar-AE", TextDirection.RTL, PluralRule.ARABIC),
    ;

    val locale: Locale get() = Locale.forLanguageTag(tag)

    val fileName: String get() = "$tag.json"

    companion object {
        fun forTag(tag: String): PresentationPack? = entries.firstOrNull { it.tag == tag }
    }
}
