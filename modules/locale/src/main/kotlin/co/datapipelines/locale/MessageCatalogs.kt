package co.datapipelines.locale

import co.datapipelines.typesystem.SupportedPresentationLocales
import java.util.Locale

/** The shipped message packs. */
object MessageCatalogs {
    private val byTag: Map<String, MessageCatalog> by lazy {
        LocalePacks.load { fileName ->
            MessageCatalogs::class.java.getResourceAsStream("/${LocalePacks.DIRECTORY}/$fileName")?.use { it.readBytes() }
        }
    }

    /**
     * The messages of [locale], whose language tag must be exactly one of [SupportedPresentationLocales.tags].
     * Any other locale raises [PresentationCallError]: there is no fallback language.
     */
    fun forLocale(locale: Locale): MessageCatalog {
        val tag = locale.toLanguageTag()
        return byTag[tag]
            ?: throw PresentationCallError("There are no messages for the locale '$tag', only for ${SupportedPresentationLocales.tags}")
    }
}
