package co.datapipelines.pipeline

import co.datapipelines.calculators.CalculatorKind
import co.datapipelines.calculators.CalculatorRegistry
import co.datapipelines.pipeline.PipelineErrorCodes.Validation
import co.datapipelines.typesystem.LogicalType

/** What supplies a Context key to ONE reading node, with the type that tier gives it (null: typed only by the run). */
internal sealed interface ContextProvider {
    val type: LogicalType?

    /**
     * Another node writes the key and the reader depends on it. [checkedAtSave] is false for a SCRIPT's ordinary key:
     * the pinned contract types it at the node, so a calculator input or a composition argument stays untyped at save
     * (§12.9, §12.10). A SCRIPT key that shadows an org or platform key IS checked — that reference always was.
     */
    data class Written(
        override val type: LogicalType?,
        val checkedAtSave: Boolean,
    ) : ContextProvider

    /** Node [writer] writes the key and the reader does not depend on it: refused whatever else could supply the key. */
    data class Unordered(
        val writer: String,
    ) : ContextProvider {
        override val type: LogicalType? get() = null
    }

    data class Declared(
        val parameter: Parameter,
    ) : ContextProvider {
        override val type: LogicalType get() = parameter.type
    }

    data class Platform(
        override val type: LogicalType,
    ) : ContextProvider

    /** Every org value is STRING on purpose (§0.2). */
    data object Org : ContextProvider {
        override val type: LogicalType get() = LogicalType.STRING
    }
}

/**
 * §7.2's precedence, read at save time: which tier a reference to a Context key resolves to. ONE order for every typed
 * reader — a calculator input (§12.10), a SCRIPT value input (§12.13) and a composition argument (§12.9) — and the
 * runtime's own (`RunContext`): a node that writes the key, then a declared parameter, then a platform key, then an org
 * key THIS deployment defines. A writer's `depends_on` edge is judged first: without it the reader may run before the
 * writer, and a lower tier of the same spelling would silently answer instead.
 */
internal class ContextProviders private constructor(
    private val pipeline: Pipeline,
    private val orgKeys: Set<String>,
    /** The node that writes each key; the FIRST writer, so a duplicate is reported on the node that came second. */
    val keyToWriter: Map<String, String>,
    private val ancestors: Ancestry,
    private val kinds: (String) -> CalculatorKind?,
    private val scriptContract: (Node) -> ScriptContractView?,
) {
    /** What supplies [key] to node [reader], or null when nothing does. */
    fun resolve(
        reader: String,
        key: String,
    ): ContextProvider? {
        val lower = lowerTier(key)
        val writer = keyToWriter[key]
        return when {
            writer == null -> lower

            // A node does not precede itself: what it reads under a key it also writes is the tier below.
            writer == reader -> lower ?: written(writer, key)

            !ancestors.reaches(reader, writer) -> ContextProvider.Unordered(writer)

            else -> written(writer, key)
        }
    }

    /** The writer of [key] that [reader] does not depend on, or null: the ordering half of [resolve], for untyped readers. */
    fun unorderedWriter(
        reader: String,
        key: String,
    ): String? = keyToWriter[key]?.takeIf { it != reader && !ancestors.reaches(reader, it) }

    private fun lowerTier(key: String): ContextProvider? {
        val parameter = pipeline.parameters[key]
        val platform = ContextKeys.PLATFORM_TYPES[key]
        return when {
            parameter != null -> ContextProvider.Declared(parameter)
            platform != null -> ContextProvider.Platform(platform)
            key in orgKeys -> ContextProvider.Org
            else -> null
        }
    }

    private fun written(
        writerId: String,
        key: String,
    ): ContextProvider {
        val writer = pipeline.node(writerId)
        if (writer?.type == NodeType.SCRIPT) {
            val output = scriptContract(writer)?.output as? ScriptContractView.Output.Value
            return ContextProvider.Written(output?.type, checkedAtSave = key in orgKeys || key in ContextKeys.PLATFORM_TYPES)
        }
        val kind = writer?.kind?.let(kinds)
        val type = if (kind == null) null else calculatorOutputEntries(writer, kind).firstOrNull { it.first == key }?.second
        return ContextProvider.Written(type, checkedAtSave = true)
    }

    companion object {
        fun of(
            pipeline: Pipeline,
            org: OrgContext,
            kinds: (String) -> CalculatorKind? = CalculatorRegistry::find,
            scriptContract: (Node) -> ScriptContractView? = { null },
        ): ContextProviders {
            // Every key a CALCULATOR or a value-mode SCRIPT names, whatever its mapping shape: §12.10 and §12.13 own the
            // shape verdicts, and a key an author named is tracked for ordering while its shape is being refused.
            val keyToWriter =
                pipeline.nodes
                    .filter { it.type == NodeType.CALCULATOR || it.type == NodeType.SCRIPT }
                    .flatMap { node ->
                        (listOfNotNull(node.contextKey) + node.contextKeys?.values.orEmpty())
                            .filter(String::isNotBlank)
                            .map { it to node.id }
                    }.groupBy({ it.first }, { it.second })
                    .mapValues { (_, ids) -> ids.first() }
            val ancestors = Ancestry.of(pipeline, keyToWriter.values)
            return ContextProviders(pipeline, org.keys, keyToWriter, ancestors, kinds, scriptContract)
        }

        /** §12.10 `calculator_input_unordered`, the one verdict for every reader of a node-written key. */
        fun unordered(
            path: String,
            node: Node,
            key: String,
            writer: String,
            into: FailureCollector,
        ) = into.add(
            Validation.CALCULATOR_INPUT_UNORDERED,
            path,
            "'${key.truncateForError()}' is written by node '${writer.truncateForError()}', which " +
                "'${node.id.truncateForError()}' does not depend on. Add '${writer.truncateForError()}' to its " +
                "depends_on — sequencing is topology, not array order.",
            mapOf(
                "node" to node.id.truncateForError(),
                "context_key" to key.truncateForError(),
                "written_by" to writer.truncateForError(),
            ),
        )
    }
}

/**
 * §12.6's save-time sample Context: the deployment tiers, then the declared parameters and every node-written key. One
 * derivation for the validator's dry render ([ReferenceRules]) and the receiver's import check, so the two render the
 * same template against the same names.
 */
fun Pipeline.sampleContext(
    org: OrgContext,
    kinds: (String) -> CalculatorKind? = CalculatorRegistry::find,
): Map<String, Any?> =
    ContextKeys.deploymentValues(org) +
        ParameterBinder(parameters, calculatorOutputs(kinds), scriptKeys = scriptOutputKeys()).sampleContext()

/**
 * Every Context key the BODY names outside SQL: a `"$key"` in a CALCULATOR's or SCRIPT's `inputs` (list elements
 * included) and a whole `"${key}"` in a PIPELINE node's `parameters`.
 */
fun Pipeline.referencedContextKeys(): Set<String> = nodes.flatMapTo(LinkedHashSet()) { it.referencedContextKeys() }

/** [Pipeline.referencedContextKeys] for one node. */
internal fun Node.referencedContextKeys(): Set<String> {
    val read =
        inputs
            .orEmpty()
            .values
            .flatMap { value -> if (value.isArray) value.toList() else listOf(value) }
            .filter { it.isTextual }
            .map { it.asText() }
            .filter { it.startsWith("$") }
            .map { it.substring(1) }
    val arguments =
        parameters
            .orEmpty()
            .values
            .filter { it.isTextual }
            .mapNotNull {
                CompositionRules.PARAMETER_REFERENCE
                    .matchEntire(it.asText())
                    ?.groupValues
                    ?.get(1)
            }
    return LinkedHashSet(read + arguments)
}
