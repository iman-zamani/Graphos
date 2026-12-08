package com.example.graphos

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * End-to-end test of the phone's connection code against a real desktop app.
 * Skipped unless GRAPHOS_E2E=1. Expects Graphos running on this machine with the
 * device below already paired (see GRAPHOS_E2E_TOKEN), and runs shell hooks from
 * GRAPHOS_E2E_HOOK (e.g. to take screenshots or restart the desktop app).
 */
class LinkEndToEndTest {
    private class FakeIdentity(token: String) : LinkIdentity {
        private val tokens = mutableMapOf("e2e" to token)
        override val deviceId = "e2ephone"
        override val deviceName = "E2E Phone"
        override val previewOn = false
        override fun token(computerId: String) = tokens[computerId]
        override fun setToken(computerId: String, token: String) { tokens[computerId] = token }
        override fun clearToken(computerId: String) { tokens.remove(computerId) }
    }

    private fun hook(step: String) {
        val cmd = System.getenv("GRAPHOS_E2E_HOOK") ?: return
        ProcessBuilder("sh", "-c", "$cmd $step").inheritIO().start().waitFor()
    }

    private fun stroke(points: List<Pair<Float, Float>>) {
        Link.send(String.format(java.util.Locale.US, "D %.5f %.5f", points[0].first, points[0].second))
        for (p in points.drop(1)) Link.send(String.format(java.util.Locale.US, "M %.5f %.5f", p.first, p.second))
        Link.send("U")
    }

    @Test
    fun drawReconnectReplayAndMouse() = runBlocking {
        assumeTrue(System.getenv("GRAPHOS_E2E") == "1")
        val identity = FakeIdentity(System.getenv("GRAPHOS_E2E_TOKEN") ?: "-")
        Link.connect(identity, Computer(id = "e2e", name = "E2E", host = "127.0.0.1", port = 5557))

        val connected = withTimeout(10_000) { Link.state.first { it is Link.State.Connected } } as Link.State.Connected
        println("connected: ${connected.screenW}x${connected.screenH}")

        // a wave in blue, then a stroke that gets undone
        Link.send("S 0a84ffff 0.01000 P")
        stroke((0..60).map { i -> 0.1f + i * 0.013f to 0.5f + 0.15f * kotlin.math.sin(i / 6f) })
        Link.send("S ff3b30ff 0.02000 P")
        stroke(listOf(0.2f to 0.2f, 0.8f to 0.2f))
        Link.send("Z")
        // straight-line pen: wander around, only start -> last point must remain (also after replay)
        Link.send("S 34c759ff 0.00800 L")
        Link.send("D 0.20000 0.80000")
        for (i in 1..30) {
            Link.send(String.format(java.util.Locale.US, "M %.5f %.5f", 0.2f + i * 0.02f, 0.8f - 0.1f * kotlin.math.sin(i / 3f)))
        }
        Link.send("M 0.85000 0.70000")
        Link.send("U")
        // clear, then draw without repeating the (unchanged) style: it must survive the restart
        Link.send("C")
        Link.send("S 0a84ffff 0.03000 P")
        stroke(listOf(0.1f to 0.3f, 0.5f to 0.3f))
        Link.send("C")
        stroke(listOf(0.1f to 0.5f, 0.9f to 0.5f))
        Thread.sleep(800)
        hook("drawn")

        // kill and restart the desktop app: the phone must reconnect and replay the drawing
        hook("restart")
        withTimeout(10_000) { Link.state.first { it is Link.State.Reconnecting || it is Link.State.Connecting } }
        println("reconnecting...")
        withTimeout(20_000) { Link.state.first { it is Link.State.Connected } }
        println("reconnected")
        Thread.sleep(1000)
        hook("replayed")

        // mouse goes to the right place
        Link.sendMouse("MA 0.25000 0.75000")
        Thread.sleep(500)
        hook("mouse")

        Link.disconnect()
        assertEquals(Link.State.Idle, Link.state.value)
    }

    /** USB mode: the computer answers the phone's probe on its TCP port (what adb reverse forwards). */
    @Test
    fun usbProbe() {
        assumeTrue(System.getenv("GRAPHOS_E2E") == "1")
        val c = Discovery.probeUsbOnce()
        assertTrue("found over USB: $c", c != null && c.usb && c.host == "127.0.0.1" && c.id.isNotEmpty())
        assertEquals(null, Discovery.probeUsbOnce(port = 5599))  // nothing there
    }
}
