package co.datapipelines.locale

import io.kotest.assertions.throwables.shouldThrow

/** The synthetic catalogs under `src/test/resources`: production packs hold only keys a shipped consumer uses. */
internal object PackFixtures {
    const val MANIFEST = "manifest.json"
    const val ENGLISH = "en-US.json"
    const val ARABIC = "ar-AE.json"

    /** File name → text of the synthetic pack set. */
    val synthetic: Map<String, String> = texts("co/datapipelines/locale/fixtures")

    /** File name → text of the pack set the module ships. */
    val shipped: Map<String, String> = texts(LocalePacks.DIRECTORY)

    /** The synthetic catalog of [pack], through the parsed-catalog entry. */
    fun catalog(pack: PresentationPack): MessageCatalog {
        val problems = mutableListOf<String>()
        val manifest = LocalePackJson.manifest(MANIFEST, synthetic.getValue(MANIFEST).toByteArray(), problems)
        val messages = LocalePackJson.messages(pack.fileName, synthetic.getValue(pack.fileName).toByteArray(), problems)
        return LocalePacks.catalog(ParsedCatalog(pack, manifest!!, messages!!))
    }

    /** Every problem in the synthetic set once [file] reads [text]. */
    fun problems(
        file: String,
        text: String,
    ): List<String> = problems(synthetic + (file to text))

    /** Every problem in the pack set [files]. */
    fun problems(files: Map<String, String>): List<String> =
        shouldThrow<LocalePackException> { LocalePacks.load { files[it]?.toByteArray() } }.problems

    private fun texts(directory: String): Map<String, String> =
        listOf(MANIFEST, ENGLISH, ARABIC).associateWith { name ->
            checkNotNull(PackFixtures::class.java.getResource("/$directory/$name")) { "no resource $directory/$name" }.readText()
        }
}
