package co.datapipelines.locale

/**
 * The name of a message that a validated catalog declares. Only [MessageCatalog.key] makes one, so a key a
 * consumer holds was checked once, where the consumer looked it up. Every pack declares the same keys, so a key
 * works in each of them.
 */
class MessageKey internal constructor(
    val name: String,
) {
    override fun equals(other: Any?): Boolean = other is MessageKey && other.name == name

    override fun hashCode(): Int = name.hashCode()

    override fun toString(): String = name
}
