package co.datapipelines.locale

/** Makes the deployment's [SitePresentation]. */
object SitePresentations {
    /**
     * The presentation for [settings]. Raises [PresentationCallError] for a locale without a message pack, or a
     * domestic currency whose minor unit the JDK does not define (`XXX`, `XAU`).
     */
    fun create(settings: PresentationSettings): SitePresentation {
        val catalog = MessageCatalogs.forLocale(settings.locale)
        val domestic = settings.domestic
        if (domestic != null && !CurrencyCodes.hasMinorUnit(domestic)) {
            throw PresentationCallError("The currency '${domestic.currencyCode}' has no defined minor unit")
        }
        return LocalizedPresentation(settings, catalog)
    }
}
