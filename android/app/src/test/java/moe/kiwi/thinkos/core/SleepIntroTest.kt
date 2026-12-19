package moe.kiwi.thinkos.core

import org.junit.Assert.*
import org.junit.Test

class SleepIntroTest {
    @Test fun theFirstSwitchIntoSleepAsks() {
        assertTrue(SleepIntro.beforeSwitch(Mode.SLEEP, Mode.DAY, seen = false))
        assertTrue(SleepIntro.beforeSwitch(Mode.SLEEP, Mode.REDSHIFT, seen = false))
    }

    @Test fun leavingSleepOtherModesAndLaterTimesDoNot() {
        assertFalse(SleepIntro.beforeSwitch(Mode.SLEEP, Mode.DAY, seen = true))
        assertFalse(SleepIntro.beforeSwitch(Mode.SLEEP, Mode.SLEEP, seen = false))
        assertFalse(SleepIntro.beforeSwitch(Mode.DAY, Mode.SLEEP, seen = false))
        assertFalse(SleepIntro.beforeSwitch(Mode.REDSHIFT, Mode.DAY, seen = false))
    }

    @Test fun onlyTurningTheScheduleOnAsks() {
        assertTrue(SleepIntro.beforeSchedule(next = true, current = false, seen = false))
        assertFalse(SleepIntro.beforeSchedule(next = true, current = false, seen = true))
        assertFalse(SleepIntro.beforeSchedule(next = true, current = true, seen = false))
        assertFalse(SleepIntro.beforeSchedule(next = false, current = true, seen = false))
        // A write that does not touch the schedule carries no value for it.
        assertFalse(SleepIntro.beforeSchedule(next = null, current = false, seen = false))
    }
}
