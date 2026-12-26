package co.datapipelines

import java.net.Inet4Address
import java.net.NetworkInterface

/** One address of this machine and the interface that carries it. */
internal data class HostAddress(
    val interfaceName: String,
    val address: String,
)

/**
 * The machine's own non-loopback address for a test that must not use `localhost` (#1389).
 *
 * The address has to last as long as the run. The bridge of a user-defined Docker network (`br-…`) disappears when the
 * test that made the network removes it, and a container's `veth…` end goes with the container; an application booted on
 * such an address loses its database in the middle of its start. So neither is ever chosen, even when nothing else is
 * there. `docker0`, the daemon's default bridge, stays as long as the daemon runs and is the fallback.
 */
internal object LastingHostAddress {
    private const val DEFAULT_BRIDGE = "docker0"
    private val TEMPORARY_PREFIXES = listOf("br-", "veth")

    /** The first lasting address of [candidates], `docker0`'s only when there is no other; null when none lasts. */
    fun choose(candidates: List<HostAddress>): HostAddress? {
        val lasting = candidates.filterNot { candidate -> TEMPORARY_PREFIXES.any(candidate.interfaceName::startsWith) }
        return lasting.firstOrNull { it.interfaceName != DEFAULT_BRIDGE } ?: lasting.firstOrNull()
    }

    /** Every site-local IPv4 address on an interface of this machine that is up and not loopback, in the system's order. */
    fun candidates(): List<HostAddress> =
        NetworkInterface
            .getNetworkInterfaces()
            .asSequence()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { nic -> nic.inetAddresses.asSequence().map { nic.name to it } }
            .mapNotNull { (name, address) ->
                (address as? Inet4Address)?.takeIf { it.isSiteLocalAddress }?.let { HostAddress(name, it.hostAddress) }
            }.toList()
}
