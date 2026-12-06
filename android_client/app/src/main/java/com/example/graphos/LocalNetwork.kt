package com.example.graphos

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Keeps Graphos traffic on the local Wi-Fi even when a VPN is on.
 *
 * Most VPN apps route *all* traffic into the tunnel, including traffic meant for the computer
 * next to you. Binding a socket to the Wi-Fi [Network] sends it straight over Wi-Fi instead.
 * Only addresses that are actually on the Wi-Fi's subnet are bound, so reaching a computer
 * *through* a VPN (e.g. Tailscale, typed in by address) still works.
 */
object LocalNetwork {

    /** The Wi-Fi (or Ethernet) network, ignoring VPNs. */
    fun network(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        }
    }

    /** Subnets (address + prefix) of the Wi-Fi network. */
    private fun subnets(context: Context, network: Network): List<Pair<Inet4Address, Int>> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return emptyList()
        val props = cm.getLinkProperties(network) ?: return emptyList()
        return props.linkAddresses.mapNotNull { la ->
            (la.address as? Inet4Address)?.let { it to la.prefixLength }
        }
    }

    /** Subnet broadcast addresses of the Wi-Fi network, e.g. 192.168.1.255. */
    fun broadcastAddresses(context: Context): List<InetAddress> {
        val network = network(context) ?: return emptyList()
        return subnets(context, network).map { (addr, prefix) ->
            val ip = addr.toInt()
            val mask = if (prefix <= 0) 0 else (-1 shl (32 - prefix.coerceAtMost(32)))
            fromInt(ip or mask.inv())
        }
    }

    /** The Wi-Fi network if [host] is on it (so the socket should be bound to it), else null. */
    fun networkFor(context: Context, host: String): Network? {
        val network = network(context) ?: return null
        val target = runCatching { InetAddress.getByName(host) }.getOrNull() as? Inet4Address ?: return null
        val t = target.toInt()
        val onLink = subnets(context, network).any { (addr, prefix) ->
            val mask = if (prefix <= 0) 0 else (-1 shl (32 - prefix.coerceAtMost(32)))
            (addr.toInt() and mask) == (t and mask)
        }
        return if (onLink) network else null
    }

    private fun Inet4Address.toInt(): Int =
        address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }

    private fun fromInt(v: Int): InetAddress = InetAddress.getByAddress(
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    )
}
