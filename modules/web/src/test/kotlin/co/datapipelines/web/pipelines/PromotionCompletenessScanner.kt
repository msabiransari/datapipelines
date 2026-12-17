package co.datapipelines.web.pipelines

import java.io.File

/**
 * The repository's own text as the completeness guard reads it: production Kotlin, the rank-7 test module, every SQL file
 * under the application's `db` resources and the metadata document. A value, so a test plants a source with [with] and
 * reads what the same scan makes of it.
 */
internal class RepositorySources private constructor(
    val kotlin: Map<String, KotlinSourceText>,
    val sql: Map<String, String>,
    val metadataDoc: String,
) {
    fun with(
        path: String,
        text: String,
    ): RepositorySources =
        when {
            path == METADATA_DOC -> RepositorySources(kotlin, sql, text)
            path.endsWith(".sql") -> RepositorySources(kotlin, sql + (path to text), metadataDoc)
            else -> RepositorySources(kotlin + (path to KotlinSourceText(path, text)), sql, metadataDoc)
        }

    fun without(path: String): RepositorySources = RepositorySources(kotlin - path, sql - path, metadataDoc)

    /** The `db` resource files in Flyway order: versioned migrations by number, then by path. */
    fun migrations(): List<Pair<String, String>> =
        sql.toList().sortedWith(compareBy({ (path, _) -> versionOf(path) }, { (path, _) -> path }))

    private fun versionOf(path: String): Int =
        VERSIONED
            .find(path.substringAfterLast('/'))
            ?.groupValues
            ?.get(1)
            ?.toInt() ?: Int.MAX_VALUE

    companion object {
        const val METADATA_DOC = "docs/metadata-db.md"
        const val TEST_FAMILY_MODULE = "modules/promotion-test-family/"
        const val DB_RESOURCES = "modules/app/src/main/resources/db"
        private val VERSIONED = Regex("""^V(\d+)__""")

        fun load(root: File): RepositorySources {
            val modules =
                requireNotNull(File(root, "modules").listFiles(File::isDirectory)) { "no modules directory under $root" }
                    .sortedBy { it.name }
            val kotlin = modules.flatMap { files(root, File(it, "src/main/kotlin"), "kt") }
            return RepositorySources(
                kotlin = kotlin.associate { (path, text) -> path to KotlinSourceText(path, text) },
                sql = files(root, File(root, DB_RESOURCES), "sql").toMap(),
                metadataDoc = File(root, METADATA_DOC).readText(),
            )
        }

        private fun files(
            root: File,
            directory: File,
            extension: String,
        ): List<Pair<String, String>> =
            directory
                .walkTopDown()
                .filter { it.isFile && it.extension == extension }
                .map { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
                .sortedBy { it.first }
                .toList()
    }
}

/** What the repository holds, found without consulting any registry, declaration list or `FamilyKey.PRODUCTION`. */
internal data class DiscoveredInventory(
    val tables: Map<String, SqlSchemaText.Table>,
    val docRows: Map<String, MetadataDocRow>,
    val releaseSources: Map<String, ReleaseSource>,
    val graph: GraphRegistrations,
    val testModuleFamilies: Set<String>,
)

internal data class MetadataDocRow(
    val table: String,
    val classification: String,
    val resource: String,
    val versionSeries: String,
    val notes: String,
    val rawLine: String,
) {
    val isPromotable: Boolean get() = classification == "promotable"

    /** The table a promotable row without a series of its own follows (`— (follows X)`), or null. */
    val followedTable: String? get() = FOLLOWS.find(versionSeries)?.groupValues?.get(1)

    private companion object {
        val FOLLOWS = Regex("""^—\s*\(follows `([\w.]+)`\)""")
    }
}

/** One class that moves an authored object through a release, and how the scan recognised it. */
internal data class ReleaseSource(
    val name: String,
    val path: String,
    val kind: Kind,
) {
    enum class Kind { PARTICIPANT, PROVIDER, SERVICE }
}

/** The dependency-graph registrations in production sources: the beans, every key constructed, and what resolved to no key. */
internal data class GraphRegistrations(
    val beans: Map<String, String>,
    val constructedKeys: Set<String>,
    val unresolved: List<String>,
)

/** Reads a [RepositorySources] into a [DiscoveredInventory]. */
internal class PromotionCompletenessScanner(
    private val sources: RepositorySources,
) {
    private val production = sources.kotlin.values.filterNot { it.path.startsWith(RepositorySources.TEST_FAMILY_MODULE) }
    private val supertypesByName: Map<String, Set<String>> by lazy {
        sources.kotlin.values
            .flatMap { it.types }
            .groupBy({ it.name }, { it.supertypes })
            .mapValues { (_, lists) -> lists.flatten().toSet() }
    }

    fun scan(): DiscoveredInventory =
        DiscoveredInventory(
            tables = SqlSchemaText.of(sources.migrations()).tables,
            docRows = docRows(),
            releaseSources = releaseSources(),
            graph = GraphRegistrationScan(production).scan(),
            testModuleFamilies = testModuleFamilies(),
        )

    private fun docRows(): Map<String, MetadataDocRow> =
        sources.metadataDoc
            .substringAfter("## 5A.", "")
            .substringBefore("\n## ")
            .lineSequence()
            .mapNotNull { DOC_ROW.matchEntire(it.trim()) }
            .map { match ->
                val cells = match.groupValues.drop(1).map(String::trim)
                MetadataDocRow(
                    table = SqlSchemaText.keyOf(cells[0]),
                    classification = cells[1],
                    resource = cells[2],
                    versionSeries = cells[3],
                    notes = cells[5],
                    rawLine = match.value,
                )
            }.associateBy { it.table }

    private fun releaseSources(): Map<String, ReleaseSource> {
        val found = LinkedHashMap<String, ReleaseSource>()
        for (file in production) {
            for (type in file.types.filter { it.isConcrete }) {
                kindOf(file, type)?.let { found[type.name] = ReleaseSource(type.name, file.path, it) }
            }
        }
        return found
    }

    private fun kindOf(
        file: KotlinSourceText,
        type: KotlinSourceText.TypeDeclaration,
    ): ReleaseSource.Kind? {
        val ancestors = ancestorsOf(type.name)
        return when {
            PARTICIPANT in ancestors -> ReleaseSource.Kind.PARTICIPANT
            ancestors.any(PROVIDERS::contains) || PROVIDER_NAME.matches(type.name) -> ReleaseSource.Kind.PROVIDER
            file.functionsOf(type).any { isReleaseOfAuthoredObject(type.name, it) } -> ReleaseSource.Kind.SERVICE
            else -> null
        }
    }

    /**
     * A release of something a person authored, told from a lease's or a lock's `release` by what it takes: a service's
     * `release` names an object, a request or a version; anyone else's also names the actor who releases, or the request.
     */
    private fun isReleaseOfAuthoredObject(
        owner: String,
        function: KotlinSourceText.FunctionDeclaration,
    ): Boolean =
        when {
            function.name !in RELEASE_FUNCTIONS -> false
            owner.endsWith("Service") && function.name == "release" -> NAMES_AN_OBJECT.containsMatchIn(function.parameters)
            else -> NAMES_AN_ACTOR.containsMatchIn(function.parameters)
        }

    private fun testModuleFamilies(): Set<String> =
        sources.kotlin.values
            .filter { it.path.startsWith(RepositorySources.TEST_FAMILY_MODULE) }
            .flatMap { it.types }
            .filter { it.isConcrete && "PromotableFamily" in ancestorsOf(it.name) }
            .map { it.name }
            .toSet()

    private fun ancestorsOf(name: String): Set<String> {
        val seen = LinkedHashSet<String>()
        val pending = ArrayDeque(supertypesByName[name].orEmpty())
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (seen.add(next)) pending += supertypesByName[next].orEmpty()
        }
        return seen
    }

    private companion object {
        const val PARTICIPANT = "ReleaseParticipant"
        val PROVIDERS = setOf("DependencyProvider", "DependencySource")
        val PROVIDER_NAME = Regex("""\w+(?:ReleaseProvider|DependencyProvider|DependencySource)""")
        val RELEASE_FUNCTIONS = setOf("release", "prepare")
        val NAMES_AN_OBJECT = Regex("""\b(?:\w*[iI]d\s*:\s*(?:UUID|String)|\w+\s*:\s*\w*(?:Request|Definition|Ref|Key))\b""")
        val NAMES_AN_ACTOR = Regex("""\bactor\w*\s*:\s*UUID\b|:\s*\w*ReleaseRequest\b""")
        val DOC_ROW = Regex("""^\|\s*`([^`]+)`\s*\|([^|]+)\|([^|]+)\|([^|]+)\|([^|]+)\|(.+)\|$""")
    }
}

/**
 * Finds every dependency-graph registration: each `@Bean` returning a `FamilyDescriptor`, and each place that constructs one.
 * A key is read from what the source names — a literal, a `FamilyKey` or `ReleaseFamily` constant, or a `KEY` of its own —
 * and a factory that takes the family as a parameter counts once per caller. What resolves to no key is reported, never skipped.
 */
private class GraphRegistrationScan(
    private val files: List<KotlinSourceText>,
) {
    private val familyKeys =
        constants(Regex("""\bval\s+(\w+)(?:\s*:\s*FamilyKey)?\s*=\s*FamilyKey\("([^"]+)"\)"""), "value class FamilyKey")
    private val releaseFamilies = constants(Regex("""\b([A-Z][A-Z_]+)\("([^"]+)",\s*"[^"]+"\)"""), "enum class ReleaseFamily")
    private val keyByOwner = LinkedHashMap<String, String>()
    private val genericFactories = LinkedHashMap<String, String>()
    private val constructed = LinkedHashSet<String>()
    private val unresolved = mutableListOf<String>()

    fun scan(): GraphRegistrations {
        files.forEach(::readConstructions)
        files.forEach(::readFactoryCallers)
        val beans = LinkedHashMap<String, String>()
        for (file in files) {
            for ((name, text) in descriptorBeans(file)) {
                val key = keyIn(text)
                if (key == null) unresolved += "graph descriptor bean '$name' (${file.path}) names no family key" else beans[name] = key
            }
        }
        return GraphRegistrations(beans, constructed + beans.values, unresolved)
    }

    private fun constants(
        pattern: Regex,
        declaration: String,
    ): Map<String, String> =
        files
            .filter { declaration in it.code }
            .flatMap { file -> pattern.findAll(file.code).map { it.groupValues[1] to it.groupValues[2] } }
            .toMap()

    private fun readConstructions(file: KotlinSourceText) {
        for (match in CONSTRUCTION.findAll(file.shape)) {
            if (file.shape
                    .substring(0, match.range.first)
                    .trimEnd()
                    .endsWith("class")
            ) {
                continue
            }
            val owner = file.typeAround(match.range.first)?.name ?: file.path
            val argument = firstArgument(file, match.range.last)
            val key = resolve(argument, file)
            when {
                key != null -> {
                    constructed += key
                    keyByOwner[owner] = key
                }

                takesFamily(argument, file) -> {
                    genericFactories[owner] = file.path
                }

                !copiesDescriptor(argument, file) -> {
                    unresolved += "graph descriptor constructed in $owner (${file.path}) with an unresolvable key '$argument'"
                }
            }
        }
    }

    private fun readFactoryCallers(file: KotlinSourceText) {
        for (type in file.types) {
            val factory = type.supertypes.firstOrNull(genericFactories::containsKey) ?: continue
            val key = releaseFamilyIn(type.supertypeClause.substringAfter(factory))
            if (key == null) {
                unresolved += "${type.name} (${file.path}) extends $factory without naming its family"
            } else {
                constructed += key
                keyByOwner[type.name] = key
            }
        }
        for (match in DESCRIPTOR_CALL.findAll(file.shape)) {
            val factory = match.groupValues[1]
            if (genericFactories[factory] == null || genericFactories[factory] == file.path) continue
            val key = releaseFamilyIn(firstArgument(file, match.range.last))
            if (key == null) unresolved += "$factory.descriptor called in ${file.path} without naming its family" else constructed += key
        }
    }

    private fun descriptorBeans(file: KotlinSourceText): List<Pair<String, String>> {
        val starts = BEAN.findAll(file.shape).map { it.range.first }.toList()
        return starts.mapIndexedNotNull { index, start ->
            val function = BEAN_FUNCTION.find(file.shape, start) ?: return@mapIndexedNotNull null
            val afterParameters = file.closing(function.range.last) + 1
            val end = starts.getOrNull(index + 1) ?: file.typeAround(start)?.body?.last ?: file.shape.length
            val header = file.shape.substring(afterParameters, end).takeWhile { it != '=' && it != '{' }
            if (RETURNS_DESCRIPTOR.containsMatchIn(header)) {
                function.groupValues[1] to file.code.substring(afterParameters + header.length, end)
            } else {
                null
            }
        }
    }

    /** The first family the text names, in reading order: an owner already resolved, or a constant handed to a factory. */
    private fun keyIn(text: String): String? =
        WORD
            .findAll(text)
            .firstNotNullOfOrNull { word ->
                keyByOwner[word.value]
                    ?: word.value.takeIf(genericFactories::containsKey)?.let { releaseFamilyIn(text.substring(word.range.last)) }
            } ?: CONSTRUCTION.find(text)?.let { resolveLiteral(text.substring(it.range.last)) }

    private fun firstArgument(
        file: KotlinSourceText,
        open: Int,
    ): String {
        val shape = file.shape.substring(open + 1, file.closing(open))
        val code = file.code.substring(open + 1, file.closing(open))
        val named = KEY_ARGUMENT.find(shape)
        val from = named?.range?.last?.plus(1) ?: 0
        var depth = 0
        for (i in from until shape.length) {
            if (shape[i] == '(') depth++
            if (shape[i] == ')') depth--
            if (shape[i] == ',' && depth == 0) return code.substring(from, i).trim()
        }
        return code.substring(from).trim()
    }

    private fun resolve(
        expression: String,
        file: KotlinSourceText,
    ): String? =
        resolveLiteral(expression)
            ?: OWN_CONSTANT.matchEntire(expression)?.let { match ->
                val declared = Regex("""\bval\s+${match.groupValues[1]}(?:\s*:\s*FamilyKey)?\s*=\s*(.+)""").find(file.code)
                declared?.let { resolveLiteral(it.groupValues[1]) }
            }

    private fun resolveLiteral(expression: String): String? =
        KEY_LITERAL.find(expression)?.groupValues?.get(1)
            ?: KEY_CONSTANT.find(expression)?.let { familyKeys[it.groupValues[1]] }
            ?: releaseFamilyIn(expression)

    private fun releaseFamilyIn(text: String): String? = RELEASE_CONSTANT.find(text)?.let { releaseFamilies[it.groupValues[1]] }

    private fun takesFamily(
        argument: String,
        file: KotlinSourceText,
    ): Boolean {
        val parameter = KEY_OF_PARAMETER.matchEntire(argument)?.groupValues?.get(1) ?: return false
        return Regex("""\b$parameter\s*:\s*ReleaseFamily\b""").containsMatchIn(file.shape)
    }

    private fun copiesDescriptor(
        argument: String,
        file: KotlinSourceText,
    ): Boolean {
        val source = COPIED_KEY.matchEntire(argument)?.groupValues?.get(1) ?: return false
        return Regex("""\b$source\s*:\s*FamilyDescriptor\b""").containsMatchIn(file.shape)
    }

    private companion object {
        val CONSTRUCTION = Regex("""(?<!\w)FamilyDescriptor\s*(?:<(?:[^<>()]|<[^<>()]*>)*>)?\(""")
        val DESCRIPTOR_CALL = Regex("""\b(\w+)\s*\.\s*descriptor\(""")
        val BEAN = Regex("""@(?:[\w.]+\.)?Bean\b""")
        val BEAN_FUNCTION = Regex("""\bfun\s+(\w+)\(""")
        val RETURNS_DESCRIPTOR = Regex("""(?<!\w)FamilyDescriptor\b""")
        val KEY_ARGUMENT = Regex("""(?:^|[(,\s])key\s*=(?!=)""")
        val KEY_LITERAL = Regex("""\bFamilyKey\("([^"]+)"\)""")
        val KEY_CONSTANT = Regex("""\bFamilyKey\.([A-Z_]+)\b""")
        val RELEASE_CONSTANT = Regex("""\bReleaseFamily\.([A-Z_]+)\b""")
        val OWN_CONSTANT = Regex("""(?:\w+\.)?([A-Z][A-Z_]*)""")
        val KEY_OF_PARAMETER = Regex("""(?:\w+\.)*keyOf\((\w+)\)""")
        val COPIED_KEY = Regex("""(\w+)\.key""")
        val WORD = Regex("""\b[A-Z]\w+\b""")
    }
}
