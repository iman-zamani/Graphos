package com.example.graphos

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** A computer running Graphos. */
data class Computer(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 5557,
    val lastSeen: Long = SystemClock.elapsedRealtime(),
    /** Reached over the USB cable (adb reverse to this phone's localhost), not Wi-Fi. */
    val usb: Boolean = false,
)

/**
 * Finds computers: listens for the desktop app's UDP broadcast ("GRAPHOS 2 <id> <port> <name>")
 * on port 5555, and every 2 s also asks ("GRAPHOS? 2" to port 5556), which the desktop answers
 * directly. The socket is bound to the Wi-Fi network so a VPN can't swallow the packets.
 * Reference counted: every started screen calls [start]/[stop].
 *
 * USB: when the computer has "Connect phones by USB cable" on, it forwards this phone's
 * localhost:5557 to itself over the cable (adb reverse). Every 2 s we ask there too.
 */
object Discovery {
    private val _computers = MutableStateFlow<List<Computer>>(emptyList())
    val computers: StateFlow<List<Computer>> = _computers

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var usbJob: Job? = null
    private var users = 0
    private var wifiFound: List<Computer> = emptyList()
    private var usbFound: Computer? = null

    @Synchronized
    private fun publish(wifi: List<Computer>? = null, usb: Computer? = usbFound) {
        if (wifi != null) wifiFound = wifi
        usbFound = usb
        _computers.value = listOfNotNull(usbFound) + wifiFound
    }

    @Synchronized
    fun start(context: Context) {
        users++
        if (job?.isActive == true) return
        val app = context.applicationContext
        job = scope.launch { listen(app) }
        usbJob = scope.launch { probeUsb() }
    }

    @Synchronized
    fun stop() {
        users = maxOf(0, users - 1)
        if (users == 0) {
            job?.cancel()
            job = null
            usbJob?.cancel()
            usbJob = null
            publish(emptyList(), null)
        }
    }

    fun find(id: String, usb: Boolean = false): Computer? = _computers.value.firstOrNull { it.id == id && it.usb == usb }

    /** Asks "GRAPHOS? 2" on localhost:5557, which only answers when adb forwards it to a computer. */
    private suspend fun probeUsb() {
        while (currentCoroutineContext().isActive) {
            publish(usb = probeUsbOnce())
            delay(2000)
        }
    }

    internal fun probeUsbOnce(port: Int = 5557): Computer? = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 400)
            s.soTimeout = 1500
            s.getOutputStream().apply { write("GRAPHOS? 2\n".toByteArray()); flush() }
            val line = s.getInputStream().bufferedReader().readLine()?.trim() ?: return@use null
            val p = line.split(" ", limit = 5)
            if (p.size == 5 && p[0] == "GRAPHOS" && p[1] == "2") {
                Computer(id = p[2], name = p[4].ifBlank { "Computer" }, host = "127.0.0.1", port = p[3].toIntOrNull() ?: port, usb = true)
            } else {
                null
            }
        }
    }.getOrNull()

    private suspend fun listen(context: Context) {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // some phones drop broadcast packets unless a multicast lock is held
        val lock = wifi.createMulticastLock("graphos-discovery").apply {
            setReferenceCounted(false)
            acquire()
        }
        val found = LinkedHashMap<String, Computer>()
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.broadcast = true
                socket.bind(InetSocketAddress(5555))
                LocalNetwork.network(context)?.let { runCatching { it.bindSocket(socket) } }
                socket.soTimeout = 500
                val buf = ByteArray(1024)
                val probe = "GRAPHOS? 2".toByteArray()
                var lastProbe = 0L
                while (currentCoroutineContext().isActive) {
                    if (SystemClock.elapsedRealtime() - lastProbe > 2000) {
                        lastProbe = SystemClock.elapsedRealtime()
                        val targets = LocalNetwork.broadcastAddresses(context) +
                            InetAddress.getByName("255.255.255.255")
                        for (t in targets.distinct()) {
                            runCatching { socket.send(DatagramPacket(probe, probe.size, t, 5556)) }
                        }
                    }
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(packet)
                        val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        val parts = msg.split(" ", limit = 5)
                        if (parts.size == 5 && parts[0] == "GRAPHOS" && parts[1] == "2") {
                            val c = Computer(
                                id = parts[2],
                                name = parts[4].ifBlank { "Computer" },
                                host = packet.address.hostAddress ?: continue,
                                port = parts[3].toIntOrNull() ?: 5557,
                            )
                            found[c.id] = c
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                    val now = SystemClock.elapsedRealtime()
                    found.values.removeAll { now - it.lastSeen > 5000 }
                    publish(found.values.sortedBy { it.name.lowercase() })
                }
            }
        } catch (_: Exception) {
            // port busy or no network; screens show "no computers found"
        } finally {
            lock.release()
            publish(emptyList())
        }
    }
}
