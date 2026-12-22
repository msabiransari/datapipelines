package co.datapipelines.application.configuration

/**
 * Loads the release catalog. It accepts bytes or the packaged resource, never a file name from a caller, and returns a
 * catalog only when every rule holds. Otherwise it throws [SettingsCatalogException] with all the problems it found.
 */
class SettingsCatalogLoader(
    private val adapters: SettingsAdapterRegistry = SettingsAdapterRegistry.PRODUCTION,
) {
    /** The catalog packaged with this build. */
    fun loadPackaged(): SettingsCatalog {
        val stream = SettingsCatalogLoader::class.java.getResourceAsStream(RESOURCE)
        return load(checkNotNull(stream) { "The build does not package $RESOURCE" }.use { it.readBytes() })
    }

    fun load(bytes: ByteArray): SettingsCatalog {
        val root = CatalogYaml.read(bytes)
        val problems = mutableListOf<CatalogProblem>()
        val reader = CatalogReader(problems)
        val releases = reader.releases(root)
        val tables = reader.tables(root)
        // The rules compare settings with each other, which means nothing while a field is unreadable.
        if (problems.isEmpty()) problems += CatalogRules(adapters).check(releases)
        if (problems.isEmpty()) problems += ReferenceLayoutRules.check(tables, installed(releases))
        if (problems.isNotEmpty()) throw SettingsCatalogException(problems)
        return SettingsCatalog(releases, tables)
    }

    private fun installed(releases: List<SettingRelease>): Map<String, SettingDefinition> =
        releases.mapNotNull { it.definition }.associateBy { it.key }

    companion object {
        /** Where the module packages the repository's `config/settings.yml`. */
        const val RESOURCE = "/config/settings.yml"
    }
}
