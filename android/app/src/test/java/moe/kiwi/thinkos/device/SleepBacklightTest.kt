package moe.kiwi.thinkos.device

import org.junit.Assert.assertEquals
import org.junit.Test

class SleepBacklightTest {
    /** What Android's two-value float animation reports on its last frame. */
    private fun lastFrame(from: Float, to: Float): Float = from + 1f * (to - from)

    @Test fun aFadeFromAnyLevelEndsExactlyOnTheFloor() {
        // 0.47 is the ambient level: its fade ends at 0.0300000012, which once left the backlight on all night.
        for (step in 30..1000) assertEquals(0.03f, windowBrightness(lastFrame(step / 1000f, 0.03f)), 0f)
    }

    @Test fun levelsAboveTheFloorAreKept() {
        assertEquals(0.047f, windowBrightness(0.047f), 0f)
        assertEquals(0.47f, windowBrightness(0.47f), 0f)
        assertEquals(1f, windowBrightness(1.5f), 0f)
        assertEquals(0.03f, windowBrightness(0f), 0f)
    }

    @Test fun aRefusedOrLostLeaseIsAskedForAgain() {
        val sent = mutableListOf<String>()
        val replies = ArrayDeque(listOf(false, true, true, false, true, true))
        val lease = BacklightLease { sent.add(it); replies.removeFirst() }
        repeat(5) { lease.beat() }
        lease.end()
        assertEquals(listOf("DARK_BEGIN", "DARK_BEGIN", "DARK_KEEP", "DARK_KEEP", "DARK_BEGIN", "DARK_END"), sent)
    }

    @Test fun afterReleaseTheNextSleepStartsWithBegin() {
        val sent = mutableListOf<String>()
        val lease = BacklightLease { sent.add(it); true }
        lease.beat(); lease.end(); lease.beat()
        assertEquals(listOf("DARK_BEGIN", "DARK_END", "DARK_BEGIN"), sent)
    }
}
