package co.datapipelines.locale

import co.datapipelines.typesystem.SupportedPresentationLocales

/** The packs break their contract. [problems] holds everything found, each line naming the file and the key. */
internal class LocalePackException(
    val problems: List<String>,
) : IllegalStateException("The locale packs are invalid:\n" + problems.joinToString("\n") { "  - $it" })

/**
 * The one validator of the shipped packs. The build runs it over `src/main/resources` before it packages the JAR
 * ([ValidateLocalePacks]); the running product runs it again over the resources it was shipped with.
 */
internal object LocalePacks {
    /** Where the manifest and the packs sit, as a resource path without a leading slash. */
    const val DIRECTORY = "co/datapipelines/locale/messages"

    const val MANIFEST = "manifest.json"

    /** Every file the directory must hold, and the only ones it may. */
    val fileNames: Set<String> = SupportedPresentationLocales.tags.map { "$it.json" }.toSet() + MANIFEST

    /**
     * The catalog of every tag in [tags], by tag, or a [LocalePackException] naming every problem found.
     * [read] returns a file's bytes, or null when there is no such file; it is only ever handed the manifest's
     * name and a supported pack's. [unexpectedFiles] are names the caller found in the directory beside those.
     */
    fun load(
        tags: List<String> = SupportedPresentationLocales.tags,
        unexpectedFiles: List<String> = emptyList(),
        read: (fileName: String) -> ByteArray?,
    ): Map<String, MessageCatalog> {
        val problems = unexpectedFiles.map { "$it: is neither the manifest nor the pack of a supported tag" }.toMutableList()

        fun bytes(fileName: String): ByteArray? = read(fileName).also { if (it == null) problems += "$fileName: is missing" }

        val manifest = bytes(MANIFEST)?.let { LocalePackJson.manifest(MANIFEST, it, problems) }
        val catalogs = tags.associateWith { tag -> catalog(tag, manifest, problems, ::bytes) }
        if (problems.isNotEmpty()) throw LocalePackException(problems)
        return catalogs.mapValues { (_, catalog) -> checkNotNull(catalog) }
    }

    /** The catalog of an already-parsed pack. */
    fun catalog(parsed: ParsedCatalog): MessageCatalog {
        val problems = mutableListOf<String>()
        val catalog = compile(parsed, problems)
        if (problems.isNotEmpty()) throw LocalePackException(problems)
        return catalog
    }

    /** Null when a file could not be read, which [problems] then says. */
    private fun catalog(
        tag: String,
        manifest: List<ManifestEntry>?,
        problems: MutableList<String>,
        read: (fileName: String) -> ByteArray?,
    ): MessageCatalog? {
        val pack = PresentationPack.forTag(tag)
        if (pack == null) {
            problems += "$tag: is a supported tag without a direction and a plural rule"
            return null
        }
        val messages = read(pack.fileName)?.let { LocalePackJson.messages(pack.fileName, it, problems) }
        return if (manifest == null || messages == null) null else compile(ParsedCatalog(pack, manifest, messages), problems)
    }

    private fun compile(
        parsed: ParsedCatalog,
        problems: MutableList<String>,
    ): MessageCatalog {
        val (pack, manifest, messages) = parsed
        val declared = manifest.map { it.key }.toSet()
        problems += (declared - messages.keys).map { "${pack.fileName}: key '$it' is missing" }
        problems += (messages.keys - declared).map { "${pack.fileName}: key '$it' is not declared in the manifest" }
        val compiled = linkedMapOf<String, CompiledMessage>()
        for (entry in manifest) {
            val message = messages[entry.key]?.let { MessageCompiler(pack, entry, problems).compile(it) }
            if (message != null) compiled[entry.key] = message
        }
        return MessageCatalog(pack, compiled)
    }
}
