package moe.kiwi.thinkos.device

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val MIN_WINDOW_BRIGHTNESS = 0.03f

/**
 * The window brightness for a requested level. A fade ends at `start + (floor - start)`, which in float arithmetic can
 * land a hair above the floor, so anything that close counts as the floor itself.
 */
internal fun windowBrightness(value: Float): Float =
    if (value <= MIN_WINDOW_BRIGHTNESS + 0.001f) MIN_WINDOW_BRIGHTNESS else value.coerceAtMost(1f)

/** One lease with the power guard: each beat renews a held lease, or asks for one again after a refusal or a loss. */
internal class BacklightLease(private val send: (String) -> Boolean) {
    private var held = false
    fun beat() { held = send(if (held) "DARK_KEEP" else "DARK_BEGIN") }
    fun end() { held = false; send("DARK_END") }
}

/** The foreground Activity may hold a short lease, independently of its UI and audio state. */
internal object SleepBacklight {
    private val worker by lazy { Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ThinkOS-Backlight").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    } }
    private val lease = PowerClient().let { client -> BacklightLease(client::sleepBacklight) }
    private var owner: Any? = null // main thread only
    private var keep: ScheduledFuture<*>? = null // worker only

    fun set(window: Any, enable: Boolean) {
        if (enable && owner === window || !enable && owner !== window) return
        if (enable && owner != null) release()
        owner = if (enable) window else null
        if (!enable) release()
        else worker.execute { keep = worker.scheduleWithFixedDelay(lease::beat, 0, 5, TimeUnit.SECONDS) }
    }

    private fun release() = worker.execute {
        keep?.cancel(false)
        keep = null
        lease.end()
    }
}
