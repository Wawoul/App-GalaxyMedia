package com.galaxymedia.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMathTest {
    private val three = listOf(10_000L, 5_000L, 15_000L) // 30s loop

    @Test fun findsTheItemAndPositionFromTheServerClock() {
        assertEquals(SyncMath.Slot(0, 0, 0), SyncMath.slotAt(0, three, 30_000))
        assertEquals(SyncMath.Slot(1, 2_000, 0), SyncMath.slotAt(12_000, three, 30_000))
        assertEquals(SyncMath.Slot(2, 1_000, 3), SyncMath.slotAt(3 * 30_000L + 16_000, three, 30_000))
    }

    @Test fun aShorterSharedLoopTrimsAndALongerOneHoldsTheLastFrame() {
        assertEquals(SyncMath.Slot(0, 1_000, 1), SyncMath.slotAt(13_000, three, 12_000))
        assertEquals(SyncMath.Slot(2, 15_000, 0), SyncMath.slotAt(33_000, three, 40_000))
    }

    @Test fun ignoresTinyDriftNudgesSmallDriftAndJumpsWhenFarOut() {
        assertEquals(SyncMath.Correction.Speed(1f), SyncMath.correct(20, 60_000))
        val behind = SyncMath.correct(60, 60_000) as SyncMath.Correction.Speed
        assertTrue(behind.rate > 1f && behind.rate <= 1.05f)
        val ahead = SyncMath.correct(-300, 60_000) as SyncMath.Correction.Speed
        assertTrue(ahead.rate < 1f && ahead.rate >= 0.95f)
        assertEquals(SyncMath.Correction.Seek, SyncMath.correct(2_000, 60_000))
    }

    @Test fun aimsAheadByAsMuchAsTheLastJumpFellShort() {
        assertEquals(800L, SyncMath.nextLead(0, 800))
        assertEquals(700L, SyncMath.nextLead(800, -100))
        assertEquals(0L, SyncMath.nextLead(100, -900))
        assertEquals(800L, SyncMath.nextLead(800, 20_000)) // a clock jump is not slowness
    }

    @Test fun aWallScreenScalesUpAndShiftsItsOwnPartOntoThePanel() {
        // the middle third of a row of three, on a 1920x1080 panel
        val p = WallMath.place(WallRect(1.0 / 3, 0.0, 1.0 / 3, 1.0), 1920f, 1080f)
        assertEquals(3f, p.scaleX, 0.001f)
        assertEquals(1f, p.scaleY, 0.001f)
        assertEquals(-1920f, p.shiftX, 0.5f) // the whole picture is 5760 wide; its second third starts at 1920
        assertEquals(0f, p.shiftY, 0.001f)
        // bottom-right of a 2x2
        val q = WallMath.place(WallRect(0.5, 0.5, 0.5, 0.5), 1920f, 1080f)
        assertEquals(2f, q.scaleX, 0.001f)
        assertEquals(-1920f, q.shiftX, 0.5f)
        assertEquals(-1080f, q.shiftY, 0.5f)
    }

    @Test fun treatsTheEndAndStartOfAVideoAsNeighbours() {
        // expected 100ms into the loop, player still 100ms before the end: 200ms behind, not 59.8s ahead
        val fix = SyncMath.correct(100L - 59_900L, 60_000) as SyncMath.Correction.Speed
        assertTrue(fix.rate > 1f)
    }
}
