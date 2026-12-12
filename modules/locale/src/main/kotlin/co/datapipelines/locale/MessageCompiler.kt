package co.datapipelines.locale

/** A message that satisfied the manifest, ready to render. [arguments] are the names a caller supplies. */
internal sealed interface CompiledMessage {
    val arguments: Set<String>

    data class Plain(
        override val arguments: Set<String>,
        val template: MessageTemplate,
    ) : CompiledMessage

    data class Plural(
        override val arguments: Set<String>,
        val branches: Map<PluralCategory, MessageTemplate>,
    ) : CompiledMessage
}

/**
 * Holds one pack's message against its manifest [entry]: the shape, the plural categories of the language and the
 * placeholder names. What it refuses goes to [problems], each line naming the file, the key and the category.
 */
internal class MessageCompiler(
    private val pack: PresentationPack,
    private val entry: ManifestEntry,
    private val problems: MutableList<String>,
) {
    /** The compiled message, or null when one of its templates cannot be used. */
    fun compile(message: ParsedMessage): CompiledMessage? =
        when {
            entry.kind == MessageKind.PLAIN && message is ParsedMessage.Text -> {
                template(message.text, category = null)?.let { CompiledMessage.Plain(entry.arguments, it) }
            }

            entry.kind == MessageKind.PLURAL && message is ParsedMessage.Branches -> {
                plural(message.byCategory)
            }

            else -> {
                refuse("must be a ${entry.kind.wire} message, as the manifest declares")
                null
            }
        }

    private fun plural(byCategory: Map<String, String>): CompiledMessage {
        val required = pack.plurals.categories.associateBy { it.wire }
        (required.keys - byCategory.keys).forEach { refuse("is missing the plural category '$it'") }
        (byCategory.keys - required.keys).forEach { refuse("has the plural category '$it', which ${pack.tag} does not use") }
        val branches =
            required
                .mapNotNull { (wire, category) -> byCategory[wire]?.let { template(it, wire) }?.let { category to it } }
                .toMap()
        return CompiledMessage.Plural(entry.arguments, branches)
    }

    private fun template(
        text: String,
        category: String?,
    ): MessageTemplate? {
        val where = category?.let { " in the plural category '$it'" }.orEmpty()
        if (text.isBlank()) refuse("has no text$where")
        val template = MessageTemplate.parseOrNull(text)
        if (template == null) {
            refuse("has a brace that is not part of a {name} placeholder$where")
            return null
        }
        // A branch may leave {count} out: its grammar can convey the number ("one row").
        val automatic = if (category == null) emptySet() else setOf(MessageTemplate.COUNT)
        (template.placeholders - entry.arguments - automatic).forEach { refuse("uses the undeclared placeholder {$it}$where") }
        (entry.arguments - template.placeholders).forEach { refuse("does not use the declared argument {$it}$where") }
        return template
    }

    private fun refuse(what: String) {
        problems += "${pack.fileName}: key '${entry.key}' $what"
    }
}
