package io.github.shikaban33.releasepicker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The live probe's pure rules (Probe.kt): [probeScore], [probeBytes], [pickProbed], [probeClear]. */
class ProbeTest {
    private val mb = 1L shl 20
    private val dead = 0L

    /** A live candidate that received [bytes]. */
    private fun live(bytes: Long) = probeScore(peers = 4, bytes = bytes, hasMetadata = true)

    @Test
    fun scoreIsZeroForADeadOneElseOnePlusBytes() {
        assertEquals(0L, probeScore(peers = 5, bytes = 9 * mb, hasMetadata = false))
        assertEquals(0L, probeScore(peers = 0, bytes = 9 * mb, hasMetadata = true))
        assertEquals(0L, probeScore(peers = -1, bytes = 9 * mb, hasMetadata = true))
        assertEquals(1L, probeScore(peers = 1, bytes = 0, hasMetadata = true))
        assertEquals("negative bytes count as none", 1L, probeScore(peers = 1, bytes = -50, hasMetadata = true))
        assertEquals(1 + 3 * mb, probeScore(peers = 2, bytes = 3 * mb, hasMetadata = true))
        assertEquals(3 * mb, probeBytes(live(3 * mb)))
        assertEquals(0L, probeBytes(dead))
        assertEquals(0L, probeBytes(live(0)))
    }

    @Test
    fun theFirstLiveOneKeepsItsPlace() {
        assertEquals(0, pickProbed(listOf(live(2 * mb), live(5 * mb), live(4 * mb))))
        assertEquals(0, pickProbed(listOf(live(0), live(0))))
        assertEquals(0, pickProbed(listOf(live(mb))))
        assertEquals(0, pickProbed(listOf(live(mb), dead, dead)))
    }

    @Test
    fun deadOnesLoseToTheEarliestLiveOne() {
        assertEquals(1, pickProbed(listOf(dead, live(0), live(100))))
        assertEquals(2, pickProbed(listOf(dead, dead, live(0))))
        assertEquals("a later one still needs 3× the earliest live one", 1, pickProbed(listOf(dead, live(2 * mb), live(5 * mb))))
        assertEquals(2, pickProbed(listOf(dead, live(2 * mb), live(6 * mb))))
    }

    @Test
    fun aLaterOneWinsOnlyWithThreeTimesTheBytesAndAMegabyte() {
        assertEquals(1, pickProbed(listOf(live(mb), live(3 * mb))))
        assertEquals("2.9× is not enough", 0, pickProbed(listOf(live(10 * mb), live(29 * mb))))
        assertEquals(0, pickProbed(listOf(live(mb), live(3 * mb - 1))))
        assertEquals("9× but under 1 MB", 0, pickProbed(listOf(live(100_000), live(900_000))))
        assertEquals(0, pickProbed(listOf(live(0), live(mb - 1))))
        assertEquals("exactly 1 MB against nothing", 1, pickProbed(listOf(live(0), live(mb))))
        // the bar rises with each switch
        assertEquals(1, pickProbed(listOf(live(mb), live(3 * mb), live(8 * mb))))
        assertEquals(2, pickProbed(listOf(live(mb), live(3 * mb), live(9 * mb))))
    }

    @Test
    fun allDeadKeepsTheFirst() {
        assertEquals(0, pickProbed(listOf(dead, dead, dead)))
        assertEquals(0, pickProbed(emptyList()))
    }

    @Test
    fun theProbeCanStopOnceItsPickIsClear() {
        assertFalse(probeClear(emptyList()))
        assertFalse(probeClear(listOf(dead, dead)))
        assertTrue(probeClear(listOf(live(4 * mb))))
        assertFalse("under 4 MB", probeClear(listOf(live(4 * mb - 1), dead)))
        assertTrue(probeClear(listOf(live(6 * mb), live(2 * mb))))
        assertFalse("another has more than a third", probeClear(listOf(live(6 * mb), live(2 * mb + 1))))
        assertTrue("a later winner", probeClear(listOf(dead, live(4 * mb), live(mb))))
        assertTrue(probeClear(listOf(live(mb), live(4 * mb))))
        // the first keeps its place (2× only) but isn't 3× ahead of the other: keep probing
        assertFalse(probeClear(listOf(live(4 * mb), live(8 * mb))))
    }
}
