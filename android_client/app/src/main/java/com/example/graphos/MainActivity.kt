package com.example.graphos

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.graphos.databinding.ActivityMainBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * Streams pen events to the desktop over ONE persistent TCP connection, one short text line per
 * event (see server/main.cpp for the protocol). A stroke point is ~16 bytes instead of a
 * multi-megabyte full-screen PNG every 100 ms.
 */
class MainActivity : AppCompatActivity(), DrawingView.StrokeListener {
    private lateinit var binding: ActivityMainBinding
    private lateinit var coordinatesTextView: TextView

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outbox = Channel<String>(Channel.UNLIMITED)

    @Volatile private var serverIp: String? = null

    private val listenPort = 5555
    private val serverPort = 5557 // not 5000: macOS uses that for AirPlay Receiver
    private val expectedResponse = "Hello from Graphos Desktop app"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        coordinatesTextView = binding.coordinatesTextView
        coordinatesTextView.text = "Pairing..."

        binding.drawingView.strokeListener = this
        binding.clearButton.setOnClickListener { binding.drawingView.clear() }

        scope.launch { discoverServer() }
        scope.launch { senderLoop() }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ---- DrawingView.StrokeListener (UI thread): just enqueue, never touch the network here ----

    // Locale.US: the server expects '.' decimals and ASCII digits (not "0,5" or Persian digits).
    private fun point(cmd: Char, x: Float, y: Float) =
        String.format(Locale.US, "%c %.4f %.4f", cmd, x, y)

    override fun onPenDown(x: Float, y: Float) { outbox.trySend(point('D', x, y)) }
    override fun onPenMove(x: Float, y: Float) { outbox.trySend(point('M', x, y)) }
    override fun onPenUp() { outbox.trySend("U") }
    override fun onClear() { outbox.trySend("C") }

    // ---- networking (background) ----

    /** Listens for the desktop's UDP broadcast. Keeps listening so a changed IP is picked up. */
    private suspend fun discoverServer() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("graphos").apply { setReferenceCounted(false); acquire() }
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(listenPort))
                socket.soTimeout = 1000
                val buf = ByteArray(1024)
                while (currentCoroutineContext().isActive) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    val msg = String(packet.data, 0, packet.length).trim()
                    val ip = packet.address.hostAddress
                    if (msg == expectedResponse && ip != serverIp) {
                        serverIp = ip
                        updateUI("Paired with $ip")
                        outbox.trySend("U") // harmless no-op that makes the sender connect now
                    }
                }
            }
        } catch (e: IOException) {
            updateUI("Discovery failed: ${e.message}")
        } finally {
            lock.release()
        }
    }

    /**
     * The only coroutine that touches the TCP socket, so events always arrive in order.
     * It waits for one event, then drains everything else queued and sends it in a single write.
     */
    private suspend fun senderLoop() {
        val history = ArrayList<String>() // everything since the last clear; replayed after a reconnect
        val batch = StringBuilder()
        var socket: Socket? = null
        var out: OutputStream? = null
        var connectedIp: String? = null

        while (currentCoroutineContext().isActive) {
            batch.setLength(0)
            var cmd = outbox.receive()
            while (true) {
                when {
                    cmd == "C" -> history.clear()
                    cmd == "U" && history.lastOrNull() == "U" -> {} // don't pile up retry no-ops
                    else -> history.add(cmd)
                }
                batch.append(cmd).append('\n')
                cmd = outbox.tryReceive().getOrNull() ?: break
            }

            val ip = serverIp ?: continue // not paired yet; history will be replayed on connect

            try {
                if (socket == null || ip != connectedIp) {
                    try { socket?.close() } catch (_: IOException) {}
                    val s = Socket()
                    s.tcpNoDelay = true // don't let Nagle hold back small packets
                    s.connect(InetSocketAddress(ip, serverPort), 3000)
                    socket = s
                    out = BufferedOutputStream(s.getOutputStream())
                    connectedIp = ip
                    // Re-sync the desktop with the full drawing (includes this batch).
                    batch.setLength(0)
                    batch.append("C\n")
                    for (h in history) batch.append(h).append('\n')
                    updateUI("Connected to $ip")
                }
                out!!.write(batch.toString().toByteArray(Charsets.US_ASCII))
                out!!.flush()
            } catch (e: IOException) {
                updateUI("Connection lost, retrying...")
                try { socket?.close() } catch (_: IOException) {}
                socket = null
                out = null
                delay(500)
                outbox.trySend("U") // retry soon even if the user isn't drawing
            }
        }
        try { socket?.close() } catch (_: IOException) {}
    }

    private fun updateUI(text: String) {
        runOnUiThread { coordinatesTextView.text = text }
    }
}
