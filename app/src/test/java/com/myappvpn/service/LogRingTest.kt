package com.myappvpn.service

import org.junit.Assert.assertEquals
import org.junit.Test

class LogRingTest {

    @Test fun logRingKeepsLastLines() {
        val ring = LogRing(3)
        (1..5).forEach { ring.add("l$it") }
        assertEquals(listOf("l3", "l4", "l5"), ring.snapshot())
        ring.add("x".repeat(LogRing.MAX_LINE + 50))
        assertEquals(LogRing.MAX_LINE + 1, ring.snapshot().last().length)
    }
}
