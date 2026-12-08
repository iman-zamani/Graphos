package com.example.graphos

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the phone re-sends after the computer restarts or the Wi-Fi drops. */
class LinkHistoryTest {
    private fun history(vararg cmds: String) = Link.History().apply { cmds.forEach { remember(it) } }.cmds

    @Test
    fun clearKeepsThePenStyle() {
        // thick blue, clear, then more strokes (the phone doesn't repeat an unchanged style)
        assertEquals(
            listOf("S 0a84ffff 0.03000 P", "D 0.1 0.1", "M 0.2 0.1", "U"),
            history("S 0a84ffff 0.03000 P", "D 0.5 0.5", "U", "C", "D 0.1 0.1", "M 0.2 0.1", "U"),
        )
    }

    @Test
    fun clearFromTheComputerKeepsThePenStyle() {
        val h = Link.History()
        listOf("S ff3b30ff 0.00500 H", "D 0.5 0.5", "U").forEach { h.remember(it) }
        h.clear()
        h.remember("D 0.1 0.1")
        assertEquals(listOf("S ff3b30ff 0.00500 H", "D 0.1 0.1"), h.cmds)
    }

    @Test
    fun undoKeepsTheStyleOfTheNextStroke() {
        assertEquals(
            listOf("S 0a84ffff 0.01000 P", "D 0.1 0.1", "U", "S ff3b30ff 0.02000 P"),
            history("S 0a84ffff 0.01000 P", "D 0.1 0.1", "U", "S ff3b30ff 0.02000 P", "D 0.2 0.2", "U", "Z"),
        )
    }

    @Test
    fun straightLineKeepsOnlyItsEnd() {
        assertEquals(
            listOf("S 34c759ff 0.00800 L", "D 0.2 0.8", "M 0.9 0.7", "U"),
            history("S 34c759ff 0.00800 L", "D 0.2 0.8", "M 0.3 0.8", "M 0.5 0.6", "M 0.9 0.7", "U"),
        )
    }

    @Test
    fun mouseAndPingAreNotKept() {
        assertEquals(listOf("D 0.1 0.1"), history("PING", "MA 0.5 0.5", "MR 1 2", "D 0.1 0.1", "PV 1"))
    }

    @Test
    fun undoKeepsAStyleChosenAfterTheLastStroke() {
        assertEquals(
            listOf("S 0a84ffff 0.01000 P", "S ff3b30ff 0.02000 P"),
            history("S 0a84ffff 0.01000 P", "D 0.1 0.1", "M 0.2 0.2", "U", "S ff3b30ff 0.02000 P", "Z"),
        )
    }

    @Test
    fun retractRemovesTheChosenStrokeOnly() {
        // three strokes; the palm was the middle one (1 from the end)
        assertEquals(
            listOf("S 0a84ffff 0.01000 P", "D 0.1 0.1", "U", "D 0.3 0.3", "U"),
            history("S 0a84ffff 0.01000 P", "D 0.1 0.1", "U", "D 0.2 0.2", "M 0.25 0.25", "U", "D 0.3 0.3", "U", "X 1"),
        )
        assertEquals(
            listOf("S 0a84ffff 0.01000 P", "D 0.1 0.1", "U"),
            history("S 0a84ffff 0.01000 P", "D 0.1 0.1", "U", "D 0.2 0.2", "U", "X 0"),
        )
        // out of range: nothing happens
        assertEquals(listOf("D 0.1 0.1", "U"), history("D 0.1 0.1", "U", "X 3"))
    }
}
