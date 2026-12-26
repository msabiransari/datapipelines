package co.datapipelines.application.configuration

/**
 * Loads the release catalog. It accepts bytes or the packaged resource, never a file name from a caller, and returns a
 * catalog only when every rule holds. Otherwise it throws [SettingsCatalogException] with all the problems it found.
 */
class SettingsCatalogLoader(
    private val adapters: SettingsAdapterRegistry = SettingsAdapterRegistry.PRODUCTION,
) {
    /** The catalog packaged with this build. */
    fun loadPackaged(): SettingsCatalog = load(packagedBytes())

    fun load(bytes: ByteArray): SettingsCatalog = load(bytes, adapters, allowEmpty = false)

    companion object {
        /** Where the module packages the repository's `config/settings.yml`. */
        const val RESOURCE = "/config/settings.yml"

        /** Loads packaged public definitions and authored placement without binding any setting consumers. */
        fun loadPackagedReference(): SettingsCatalog = loadReference(packagedBytes())

        internal fun loadReference(bytes: ByteArray): SettingsCatalog = load(bytes, adapters = null, allowEmpty = false)

        private fun packagedBytes(): ByteArray =
            checkNotNull(SettingsCatalogLoader::class.java.getResourceAsStream(RESOURCE)) {
                "The build does not package $RESOURCE"
            }.use { it.readBytes() }

        /**
         * Reads a catalog that an earlier build published, to compare histories. Every rule of the file itself still holds. Its
         * editable settings are not matched with this build's adapters, and an empty list means nothing was published yet.
         */
        internal fun loadPublished(bytes: ByteArray): SettingsCatalog = load(bytes, adapters = null, allowEmpty = true)

        private fun load(
            bytes: ByteArray,
            adapters: SettingsAdapterRegistry?,
            allowEmpty: Boolean,
        ): SettingsCatalog {
            val root = CatalogYaml.read(bytes)
            val problems = mutableListOf<CatalogProblem>()
            val reader = CatalogReader(problems, allowEmpty)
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
    }
}
