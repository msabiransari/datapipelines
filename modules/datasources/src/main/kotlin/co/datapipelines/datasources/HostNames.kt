package co.datapipelines.datasources

import java.net.InetAddress
import java.net.UnknownHostException

/**
 * One spelling per host, so two URLs that name the same endpoint compare equal (#1236, datasources.md §5.9).
 *
 * It never resolves a name: a DNS answer is a fact about the moment it was asked, and a guard that read one would
 * block start-up on a resolver. Two different DNS names that reach one server therefore stay different here — that is
 * what `datapipelines.datasources.metadata-host-aliases` is for, and the database's own privileges stay the authority.
 *
 * Normalised: case, a trailing DNS dot, IPv6 brackets and zone, every spelling of one IP literal (`127.1`,
 * `2130706433`, `::ffff:127.0.0.1`), and every spelling of this machine (an empty host, `localhost`, 127/8, `::1`,
 * the wildcard address), which all become [LOOPBACK].
 */
internal object HostNames {
    const val LOOPBACK = "localhost"
    private const val MAX_DNS_NAME = 253
    private const val MAX_IPV4_PARTS = 4
    private const val BYTE_BITS = 8
    private const val IPV4_BITS = 32
    private const val BYTE_MASK = 0xffL
    private const val LOOPBACK_FIRST_OCTET = 127L

    private val NUMERIC = Regex("""\d{1,10}(\.\d{1,10}){0,3}""")
    private val DNS_NAME = Regex("""[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?(\.[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?)*""")

    /** The canonical spelling of [host]; an unrecognisable one is returned lower-cased, so it still compares. */
    fun canonical(host: String): String = canonicalOrNull(host) ?: host.trim().lowercase()

    /** The canonical spelling of a well-formed DNS name or IP literal, or null for anything else. */
    fun canonicalOrNull(host: String): String? {
        val bare = host.trim().removeSurrounding("[", "]").lowercase()
        val dotless = bare.removeSuffix(".")
        return when {
            bare.isEmpty() -> LOOPBACK
            ':' in bare -> ipv6(bare.substringBefore('%'))
            NUMERIC.matches(dotless) -> ipv4(dotless)
            dotless.length > MAX_DNS_NAME || !DNS_NAME.matches(dotless) -> null
            dotless == LOOPBACK || dotless.endsWith(".$LOOPBACK") -> LOOPBACK
            else -> dotless
        }
    }

    /** A text containing a colon is a literal or an error to [InetAddress], never a lookup. */
    private fun ipv6(text: String): String? =
        try {
            val address = InetAddress.getByName(text)
            if (address.isLoopbackAddress || address.isAnyLocalAddress) LOOPBACK else address.hostAddress
        } catch (_: UnknownHostException) {
            null
        }

    /** The classic `inet_aton` reading: one to four decimal parts, the last filling every byte that is left. */
    private fun ipv4(text: String): String? {
        val parts = text.split('.').map { it.toLong() }
        val last = parts.last()
        val lastBits = BYTE_BITS * (MAX_IPV4_PARTS - parts.size + 1)
        if (parts.dropLast(1).any { it > BYTE_MASK } || last >= (1L shl lastBits)) return null
        val leading = parts.dropLast(1).fold(0L) { acc, part -> (acc shl BYTE_BITS) or part }
        val value = (leading shl lastBits) or last
        val octets = (IPV4_BITS - BYTE_BITS downTo 0 step BYTE_BITS).map { (value shr it) and BYTE_MASK }
        return if (value == 0L || octets.first() == LOOPBACK_FIRST_OCTET) LOOPBACK else octets.joinToString(".")
    }
}
