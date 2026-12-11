package co.datapipelines.locale

import java.text.NumberFormat
import java.util.Locale

/**
 * The messages of one supported language, validated and immutable. Every invalid call raises
 * [PresentationCallError].
 *
 * The text is plain: a value comes out exactly as the caller passed it, so a consumer escapes the whole message
 * once, for the place it prints it.
 */
class MessageCatalog internal constructor(
    private val pack: PresentationPack,
    private val messages: Map<String, CompiledMessage>,
) {
    /** The canonical locale of the pack. */
    val locale: Locale get() = pack.locale

    /** The direction a page in this language reads. */
    val direction: TextDirection get() = pack.direction

    /** The key of a message this catalog declares. */
    fun key(name: String): MessageKey = if (name in messages) MessageKey(name) else throw unknown(name)

    /**
     * The text of [key]. [arguments] holds exactly the names the manifest declares for it. A plural message needs
     * a nonnegative [count], which selects its branch and fills `{count}`; a plain message takes none.
     */
    fun message(
        key: MessageKey,
        arguments: Map<String, String> = emptyMap(),
        count: Long? = null,
    ): String {
        val message = messages[key.name] ?: throw unknown(key.name)
        if (MessageTemplate.COUNT in arguments) refuse(key, "takes its count as a number, never as an argument")
        if (arguments.keys != message.arguments) {
            refuse(key, "takes the arguments ${message.arguments.sorted()}, not ${arguments.keys.sorted()}")
        }
        return when (message) {
            is CompiledMessage.Plain -> {
                if (count != null) refuse(key, "is a plain message and takes no count")
                message.template.render(arguments)
            }

            is CompiledMessage.Plural -> {
                if (count == null || count < 0) refuse(key, "is a plural message and needs a nonnegative count")
                message.branches.getValue(pack.plurals.select(count)).render(arguments + (MessageTemplate.COUNT to format(count)))
            }
        }
    }

    // A NumberFormat is mutable, so each call makes its own, for the pack's locale and not the JVM's default.
    private fun format(count: Long): String = NumberFormat.getIntegerInstance(locale).format(count)

    private fun unknown(name: String) = PresentationCallError("There is no message '$name'")

    private fun refuse(
        key: MessageKey,
        complaint: String,
    ): Nothing = throw PresentationCallError("The message '$key' $complaint")
}
