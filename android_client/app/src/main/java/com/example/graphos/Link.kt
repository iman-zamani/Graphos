package com.example.graphos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/** What the connection needs to know about this phone (implemented by [Prefs]). */
interface LinkIdentity {
    val deviceId: String
    val deviceName: String
    val previewOn: Boolean
    /** The preview is shown (nearly) opaque, so ask for a sharper picture. */
    val previewSharp: Boolean get() = false
    fun token(computerId: String): String?
    fun setToken(computerId: String, token: String)
    fun clearToken(computerId: String)
}

/**
 * The connection to one computer (protocol: see server/src/net.h).
 *
 * One persistent TCP socket. A single writer coroutine sends everything in order; it also keeps
 * the drawing history so that after a dropped connection the computer gets the full drawing back.
 */
object Link {
    sealed interface State {
        data object Idle : State
        data class Connecting(val name: String) : State
        data class Waiting(val name: String) : State
        data class Connected(val name: String, val screenW: Int, val screenH: Int) : State
        data class Reconnecting(val name: String) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** Latest screen preview from the computer. */
    private val _frame = MutableStateFlow<Bitmap?>(null)
    val frame: StateFlow<Bitmap?> = _frame

    /** Fires when the drawing was cleared on the computer itself. */
    private val _remoteCleared = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val remoteCleared: SharedFlow<Unit> = _remoteCleared

    /** What the connected computer supports beyond the 1.x protocol (its CAPS line), e.g. "retract". */
    private val _caps = MutableStateFlow<Set<String>>(emptySet())
    val caps: StateFlow<Set<String>> = _caps

    /** Messages from the computer to show to the user (NOTE lines). */
    private val _notes = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notes: SharedFlow<String> = _notes

    var computer: Computer? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var outbox = Channel<String>(Channel.UNLIMITED)
    @Volatile private var preview = true
    @Volatile private var sharp = false

    private const val CLEAR_HISTORY = "\u0000clear"

    fun connect(context: Context, target: Computer) {
        val app = context.applicationContext
        // computers on the Wi-Fi are reached over the Wi-Fi even if a VPN is on
        connect(Prefs(app), target) { socket, host -> LocalNetwork.networkFor(app, host)?.bindSocket(socket) }
    }

    fun connect(prefs: LinkIdentity, target: Computer, bind: (Socket, String) -> Unit = { _, _ -> }) {
        stop(sayBye = false)
        preview = prefs.previewOn
        sharp = prefs.previewSharp
        computer = target
        outbox = Channel(Channel.UNLIMITED)
        val box = outbox
        job = scope.launch { run(prefs, target, box, bind) }
    }

    /** Leave: tells the computer (which then clears the drawing) and closes the connection. */
    fun disconnect() = stop(sayBye = true)

    private fun stop(sayBye: Boolean) {
        val old = job
        job = null
        computer = null
        _frame.value = null
        _state.value = State.Idle
        if (old == null) return
        if (sayBye && old.isActive) {
            outbox.trySend("BYE")
            scope.launch {  // give the writer a moment to send it
                delay(300)
                old.cancel()
                if (job == null) _state.value = State.Idle
            }
        } else {
            old.cancel()
        }
    }

    /** Clears a Failed state once the UI has shown it. */
    fun acknowledge() {
        if (_state.value is State.Failed) _state.value = State.Idle
    }

    /** Drawing commands (S/D/M/U/C/Z) are queued even while reconnecting. */
    fun send(cmd: String) {
        outbox.trySend(cmd)
    }

    /** Mouse commands are dropped while not connected: a late click is worse than none. */
    fun sendMouse(cmd: String) {
        if (_state.value is State.Connected) outbox.trySend(cmd)
    }

    fun setPreview(on: Boolean, sharp: Boolean = this.sharp) {
        if (on == preview && sharp == this.sharp) return
        preview = on
        this.sharp = sharp
        if (!on) _frame.value = null
        outbox.trySend(previewCommand())
    }

    private fun previewCommand() = when {
        !preview -> "PV 0"
        sharp -> "PV 2"
        else -> "PV 1"
    }

    // ------------------------------------------------------------------
    private suspend fun run(prefs: LinkIdentity, target: Computer, box: Channel<String>, bind: (Socket, String) -> Unit) {
        val history = History()
        var everConnected = false
        var failures = 0
        while (currentCoroutineContext().isActive) {
            val host = Discovery.find(target.id, target.usb)?.host ?: target.host  // the IP may change
            _state.value = if (everConnected) State.Reconnecting(target.name) else State.Connecting(target.name)
            var ended: String? = null
            try {
                Socket().use { socket ->
                    socket.tcpNoDelay = true  // small packets out immediately
                    runCatching { bind(socket, host) }
                    socket.connect(InetSocketAddress(host, target.port), 4000)
                    val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
                    val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))

                    val token = prefs.token(target.id) ?: "-"
                    out.write("HELLO 2 ${prefs.deviceId} $token ${prefs.deviceName}\n".toByteArray())
                    out.flush()

                    // handshake (waiting for approval can take a while)
                    var w = 16
                    var h = 9
                    while (true) {
                        val line = readLine(input) ?: throw EOFException()
                        when {
                            line == "WAIT" -> _state.value = State.Waiting(target.name)
                            line.startsWith("OK ") -> {
                                val p = line.split(" ", limit = 5)
                                prefs.setToken(target.id, p[1])
                                w = p.getOrNull(2)?.toIntOrNull() ?: 16
                                h = p.getOrNull(3)?.toIntOrNull() ?: 9
                                break
                            }
                            line == "DENY" -> {
                                prefs.clearToken(target.id)
                                _state.value = State.Failed("${target.name} didn't allow this phone.")
                                return
                            }
                            line == "BUSY" -> {
                                _state.value = State.Failed("${target.name} is busy with another pairing request. Try again in a moment.")
                                return
                            }
                            else -> throw IOException("unexpected reply")
                        }
                    }
                    _caps.value = emptySet()  // until this computer's CAPS line arrives (older ones send none)
                    everConnected = true
                    failures = 0
                    socket.soTimeout = 8000  // the computer answers PING every 2 s
                    _state.value = State.Connected(target.name, w, h)

                    // resync the computer with our drawing
                    val sync = StringBuilder("C\n")
                    for (cmd in history.cmds) sync.append(cmd).append('\n')
                    sync.append(previewCommand()).append('\n')
                    out.write(sync.toString().toByteArray())
                    out.flush()

                    coroutineScope {
                        launch(Dispatchers.IO) {
                            try {
                                ended = readLoop(input, box)
                            } finally {
                                socket.close()
                            }
                        }
                        launch {
                            while (isActive) {
                                delay(2000)
                                box.trySend("PING")
                            }
                        }
                        try {
                            writeLoop(out, box, history)
                        } finally {
                            socket.close()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            ended?.let {
                _frame.value = null
                _state.value = State.Failed(it)
                return
            }
            if (!everConnected && ++failures >= 3) {
                _state.value = State.Failed("Couldn't reach ${target.name}. Is Graphos open on it, on the same Wi-Fi?")
                return
            }
            delay(1000)
        }
    }

    /** Returns a message if the computer ended the session, otherwise throws when the link breaks. */
    private suspend fun readLoop(input: DataInputStream, box: Channel<String>): String? {
        while (true) {
            val line = readLine(input) ?: throw EOFException()
            when {
                line.startsWith("FRAME ") -> {
                    val size = line.split(" ").getOrNull(1)?.toIntOrNull() ?: throw IOException("bad frame")
                    if (size <= 0 || size > 16 * 1024 * 1024) throw IOException("bad frame size")
                    val bytes = ByteArray(size)
                    input.readFully(bytes)
                    if (preview) BitmapFactory.decodeByteArray(bytes, 0, size)?.let { _frame.value = it }
                }
                line == "CLR" -> {
                    box.trySend(CLEAR_HISTORY)
                    _remoteCleared.tryEmit(Unit)
                }
                line == "BYE" -> return "The computer ended the session."
                line.startsWith("CAPS") -> _caps.value = line.split(" ").drop(1).filter { it.isNotEmpty() }.toSet()
                line.startsWith("NOTE ") -> _notes.tryEmit(line.substring(5))
                else -> Unit  // PONG etc.: any data resets the read timeout
            }
        }
    }

    private suspend fun writeLoop(out: OutputStream, box: Channel<String>, history: History) {
        val batch = StringBuilder()
        while (true) {
            var cmd = box.receive()
            batch.setLength(0)
            while (true) {
                if (cmd == CLEAR_HISTORY) {
                    history.clear()
                } else {
                    history.remember(cmd)
                    batch.append(cmd).append('\n')
                }
                cmd = box.tryReceive().getOrNull() ?: break
            }
            if (batch.isNotEmpty()) {
                out.write(batch.toString().toByteArray())
                out.flush()
            }
        }
    }

    /**
     * What is needed to redraw everything after a reconnect: the drawing commands since the last
     * clear, always starting with the pen style in use (the phone only sends a style when it
     * changes, so a clear must not forget it).
     */
    internal class History {
        val cmds = ArrayList<String>()
        private var style: String? = null

        fun clear() {
            cmds.clear()
            style?.let { cmds.add(it) }
        }

        fun remember(cmd: String) {
            val isDrawing = cmd.isNotEmpty() && cmd[0] in "SDMUCZX" && (cmd.length == 1 || cmd[1] == ' ')
            if (!isDrawing) return
            if (cmd.startsWith("S ")) style = cmd
            // a straight line only needs its latest end point
            if (style?.endsWith(" L") == true && cmd.startsWith("M ") && cmds.lastOrNull()?.startsWith("M ") == true) {
                cmds[cmds.size - 1] = cmd
                return
            }
            when {
                cmd == "C" -> clear()
                cmd == "Z" -> removeStroke(0)  // drop the stroke instead of storing the undo
                cmd.startsWith("X ") -> cmd.substring(2).trim().toIntOrNull()?.let { removeStroke(it) }
                else -> cmds.add(cmd)
            }
        }

        /** Removes the [fromEnd]-th last stroke (its D..U), keeping the styles around it. */
        private fun removeStroke(fromEnd: Int) {
            if (fromEnd < 0) return
            var seen = -1
            for (i in cmds.indices.reversed()) {
                if (!cmds[i].startsWith("D ")) continue
                if (++seen < fromEnd) continue
                var end = i + 1
                while (end < cmds.size && cmds[end] != "U") end++
                cmds.subList(i, minOf(end + 1, cmds.size)).clear()
                return
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8")
            if (buf.size() > 4096) throw IOException("line too long")
            buf.write(b)
        }
    }
}
