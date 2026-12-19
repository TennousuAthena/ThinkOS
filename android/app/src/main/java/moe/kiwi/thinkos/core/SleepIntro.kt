package moe.kiwi.thinkos.core

/**
 * When to explain sleep first: only before a person turns it on, and only until they have said yes once. The schedule
 * starting by itself is never held up, since nobody may be there to answer.
 */
internal object SleepIntro {
    fun beforeSwitch(target: Mode, current: Mode, seen: Boolean): Boolean =
        !seen && target == Mode.SLEEP && current != Mode.SLEEP

    fun beforeSchedule(next: Any?, current: Any?, seen: Boolean): Boolean = !seen && next == true && current != true
}
