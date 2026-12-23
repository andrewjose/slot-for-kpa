package fyi.slot.konkr.saves.cloud

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/*
 * Why the server can't be reached (turnkey sync T3, docs/onboarding/SPEC.md).
 *
 * Pure: the Android glue says which networks there are, this says which of three causes it is
 * and gives the words for it. Only a request that got no HTTP answer at all has a cause here; a
 * server that answered (401, 403, 5xx) and a TLS failure keep their own texts.
 */

internal enum class ReachCause { NO_NETWORK, TAILSCALE_DOWN, SERVER_SILENT }

/** The transports of one network of the device, as NetworkCapabilities.hasTransport reports them. */
internal data class ReachNetwork(
    val wifi: Boolean = false,
    val cellular: Boolean = false,
    val ethernet: Boolean = false,
    val vpn: Boolean = false,
)

/**
 * What is known after a request got no answer.
 *
 * @property host the server's host name or address ([Reach.hostOf] of the configured URL).
 * @property networks EVERY network of the device (ConnectivityManager.allNetworks), not only slot's
 *   own: Tailscale's app split tunnelling may leave slot out of the tunnel.
 * @property unresolved [DavFailure.Network.unresolved] of the failed request.
 */
internal data class ReachFacts(
    val host: String,
    val networks: List<ReachNetwork>,
    val unresolved: Boolean = false,
)

/** The two lines of a notice. Each is at most [Reach.NOTICE_LINE_MAX] characters. */
internal data class ReachNotice(val line1: String, val line2: String)

internal object Reach {
    const val NOTICE_LINE_MAX: Int = 48

    /** Wi-Fi, cellular or Ethernet. A network that is only a VPN does not count. */
    fun hasNetwork(networks: List<ReachNetwork>): Boolean = networks.any { it.wifi || it.cellular || it.ethernet }

    /**
     * `*.ts.net`, an IPv4 address in 100.64.0.0/10 or an IPv6 address in fd7a:115c:a1e0::/48. Nothing is looked up.
     * Only for the words of a failure and for waking Tailscale: it allows nothing, http stays loopback only.
     */
    fun isTailnetHost(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT).removeSuffix(".")
        if (h.endsWith(".ts.net")) return true
        // [URI.getHost] keeps the brackets of an IPv6 address.
        if (':' in h) return h.removePrefix("[").startsWith("fd7a:115c:a1e0:")
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { p ->
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return false
            p.toInt()
        }
        return octets.all { it <= 255 } && octets[0] == 100 && octets[1] in 64..127
    }

    /**
     * A one-label name, as MagicDNS gives a machine of the tailnet ("gaming-pc"). A home network has such names too, so
     * this counts only when the name did not resolve.
     */
    private fun isShortName(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT).removeSuffix(".")
        return h != "localhost" && h.any { it in 'a'..'z' } && h.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }

    /** The host of the configured server URL; "" when it has none. */
    fun hostOf(url: String): String = try {
        URI(url.trim()).host.orEmpty()
    } catch (e: URISyntaxException) {
        ""
    }

    fun cause(facts: ReachFacts): ReachCause = when {
        !hasNetwork(facts.networks) -> ReachCause.NO_NETWORK
        // Android does not say which VPN is up, so another VPN with an unresolved name counts too.
        isTailnetHost(facts.host) && (facts.unresolved || facts.networks.none { it.vpn }) -> ReachCause.TAILSCALE_DOWN
        facts.unresolved && isShortName(facts.host) -> ReachCause.TAILSCALE_DOWN
        else -> ReachCause.SERVER_SILENT
    }

    /**
     * The cause of [failure], or null when it is not one of these three (the server answered, TLS
     * failed, or slot refused to send). A run stopped on purpose also fails as
     * [DavFailure.Network]: do not ask for its cause.
     */
    fun cause(failure: DavFailure, host: String, networks: List<ReachNetwork>): ReachCause? =
        if (failure is DavFailure.Network) cause(ReachFacts(host, networks, failure.unresolved)) else null

    /** The sentence on pages. */
    fun sentence(cause: ReachCause): String = when (cause) {
        ReachCause.NO_NETWORK -> "This device has no network connection."
        ReachCause.TAILSCALE_DOWN -> "Tailscale isn't connected on this device."
        ReachCause.SERVER_SILENT -> "The server isn't answering. The PC may be off, asleep or restarting."
    }

    fun notice(cause: ReachCause): ReachNotice = when (cause) {
        ReachCause.NO_NETWORK -> ReachNotice("Offline: cloud not checked", "slot syncs when you're connected")
        ReachCause.TAILSCALE_DOWN -> ReachNotice("Tailscale isn't connected", "Trying to start it")
        ReachCause.SERVER_SILENT -> ReachNotice("The server isn't answering", "slot keeps trying")
    }
}
