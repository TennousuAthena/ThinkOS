package moe.kiwi.thinkos.testing

import android.content.pm.ActivityInfo
import moe.kiwi.thinkos.anim.ClockSchedule
import moe.kiwi.thinkos.core.DeviceOrientation
import moe.kiwi.thinkos.core.Mode
import moe.kiwi.thinkos.core.ModeSettings
import moe.kiwi.thinkos.core.OnboardingEntryPolicy
import moe.kiwi.thinkos.core.OnboardingPolicy
import moe.kiwi.thinkos.core.SleepTaps
import moe.kiwi.thinkos.core.WallClock
import moe.kiwi.thinkos.plugin.PublishPolicy
import moe.kiwi.thinkos.settings.Choice
import moe.kiwi.thinkos.settings.FieldType
import moe.kiwi.thinkos.settings.SettingError
import moe.kiwi.thinkos.settings.SettingField
import moe.kiwi.thinkos.settings.SettingTime
import moe.kiwi.thinkos.settings.SettingsPersistence
import moe.kiwi.thinkos.settings.SettingsStore
import moe.kiwi.thinkos.settings.SystemSettings
import moe.kiwi.thinkos.time.SavedAnchor
import moe.kiwi.thinkos.time.SntpClient
import moe.kiwi.thinkos.tz.TzTestSupport
import moe.kiwi.thinkos.ui.BurnIn
import moe.kiwi.thinkos.ui.DragPrediction
import moe.kiwi.thinkos.ui.ImmediateClick
import moe.kiwi.thinkos.ui.TileCadence
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sign

/**
 * Every historical core-runtime bug commit encoded as a deterministic property test.
 * Each test references the originating commit so regressions across arbitrary inputs fail fast.
 */
class HistoricalBugPropertiesTest {

    // Commit ea160c9c: "Keep the display dark until the sixth valid sleep tap"
    @Test fun sleepTapsNeverWakesBeforeSixthValidTapAndResets() {
        Prop.forAll("ea160c9c SleepTaps 6-tap contract", trials = 300) { rng, _ ->
            val slop = 4f + rng.nextFloat() * 32f
            val longPress = 300 + rng.nextInt(500)
            val debounce = (30 + rng.nextInt(150)).toLong()
            val reset = 1_000L + rng.nextInt(5_000)
            val taps = SleepTaps(slop, longPress, debounce, reset)
            var now = 10_000L
            var validCount = 0
            var lastValidUp: Long? = null

            repeat(40) {
                val x = rng.nextFloat() * 800f
                val y = rng.nextFloat() * 1280f
                val pointerId = rng.nextInt(3)
                when (rng.nextInt(7)) {
                    0, 1 -> { // Valid tap
                        val pause = rng.nextInt(4) == 0 // longer than the window: the count starts again
                        val gap = if (pause) reset + 1 + rng.nextInt(5_000) else debounce + rng.nextInt(200)
                        if (pause) validCount = 0
                        val downAt = (lastValidUp ?: now) + gap
                        val dur = rng.nextInt(longPress)
                        val upAt = downAt + dur
                        now = upAt
                        taps.begin(pointerId, x, y, downAt)
                        val jitter = slop * 0.4f
                        taps.move(pointerId, x + (rng.nextFloat() - 0.5f) * jitter, y + (rng.nextFloat() - 0.5f) * jitter)
                        val woke = taps.end(pointerId, x, y, upAt)
                        validCount++
                        if (validCount < 6) {
                            assertFalse("Woke early on tap #$validCount!", woke)
                            lastValidUp = upAt
                        } else {
                            assertTrue("Failed to wake on 6th valid tap!", woke)
                            validCount = 0
                            lastValidUp = null
                        }
                    }
                    2 -> { // Drag past slop: must never count or wake
                        now += debounce + 50
                        taps.begin(pointerId, x, y, now)
                        taps.move(pointerId, x + slop + 2f, y)
                        assertFalse(taps.end(pointerId, x + slop + 2f, y, now + 50))
                    }
                    3 -> { // Long press (>= longPressMillis): must never count or wake
                        now += debounce + 50
                        taps.begin(pointerId, x, y, now)
                        assertFalse(taps.end(pointerId, x, y, now + longPress + rng.nextInt(500)))
                    }
                    4 -> { // Debounced rapid bounce (< debounceMillis): must never count or wake
                        if (lastValidUp != null && debounce > 1) {
                            val downAt = lastValidUp!! + rng.nextInt(debounce.toInt())
                            taps.begin(pointerId, x, y, downAt)
                            assertFalse(taps.end(pointerId, x, y, downAt + 10))
                        }
                    }
                    5 -> { // Mismatched pointer id / cancel: must never count or wake
                        now += debounce + 50
                        taps.begin(pointerId, x, y, now)
                        assertFalse(taps.end(pointerId + 1, x, y, now + 20))
                    }
                    6 -> { // Explicit reset clears session
                        taps.reset()
                        validCount = 0
                        lastValidUp = null
                    }
                }
            }
        }
    }

    // Commits 968ede91 & 5e385da6: unfinished setup stays on screen & keeps DAY look unless manually overridden
    @Test fun onboardingConfinementAndDayLookProperties() {
        Prop.forAll("968ede91/5e385da6 OnboardingPolicy", trials = 400) { rng, _ ->
            val done = rng.nextInt(4) - 1
            val attempts = rng.nextInt(10)
            val maxPrompts = rng.nextInt(6) - 1
            val safeMode = rng.nextBoolean()
            val open = rng.nextBoolean()

            val shouldPrompt = OnboardingPolicy.prompt(done, attempts, maxPrompts, safeMode)
            if (safeMode || done >= OnboardingPolicy.VERSION) {
                assertFalse("Completed or safeMode must never prompt onboarding", shouldPrompt)
            } else if (maxPrompts <= 0) {
                assertTrue("Unfinished setup with maxPrompts<=0 must prompt on every start", shouldPrompt)
            } else {
                assertEquals(attempts < maxPrompts, shouldPrompt)
            }

            assertEquals(open && done < OnboardingPolicy.VERSION, OnboardingPolicy.holdsScreen(open, done))

            val mode = Mode.values()[rng.nextInt(3)]
            val chosenByPerson = rng.nextBoolean()
            val displayed = OnboardingPolicy.displayMode(mode, chosenByPerson, open)
            if (open && !chosenByPerson) assertEquals(Mode.DAY, displayed) else assertEquals(mode, displayed)

            val role = rng.nextBoolean()
            val owner = listOf(null, "welcome", "other")[rng.nextInt(3)]
            val practiceOwner = listOf(null, "welcome", "other")[rng.nextInt(3)]
            val practiceName = listOf(null, "swipe", "home")[rng.nextInt(3)]
            val requested = listOf("swipe", "home", "back")[rng.nextInt(3)]
            val matched = OnboardingPolicy.practiceMatches(open, role, owner, practiceOwner, practiceName, requested)
            if (matched) {
                assertTrue(open && role && owner != null && owner == practiceOwner && practiceName == requested)
            }
        }

        // OnboardingEntryPolicy: Home wins if requested first, otherwise initial catalog claims at most once
        Prop.forAll("OnboardingEntryPolicy admission", trials = 200) { rng, _ ->
            val entry = OnboardingEntryPolicy()
            var homeCalled = false
            var claimed = 0
            repeat(10) {
                if (rng.nextBoolean()) {
                    entry.homeRequested()
                    homeCalled = true
                } else {
                    if (entry.claimInitialCatalog()) {
                        assertFalse("Catalog claimed after Home request!", homeCalled)
                        claimed++
                    }
                }
            }
            assertTrue("Initial catalog claimed more than once ($claimed)", claimed <= 1)
        }
    }

    // Commit d7193529: SavedAnchor, SntpClient, and WallClock immunity to system clock jumps
    @Test fun savedAnchorRoundTripAndBootUsabilityProperties() {
        Prop.forAll("d7193529 SavedAnchor", trials = 300) { rng, _ ->
            val boot = rng.nextInt(20) - 2
            val wall = 1_500_000_000_000L + (rng.nextLong() and 0x7FFF_FFFF_FFL)
            val elapsed = rng.nextLong() % 1_000_000_000L
            val anchor = SavedAnchor(boot, wall, elapsed)
            val decoded = SavedAnchor.decode(anchor.encode())
            assertNotNull(decoded)
            assertEquals(boot, decoded!!.boot)
            assertEquals(wall, decoded.wall)
            assertEquals(elapsed, decoded.elapsed)

            val curBoot = rng.nextInt(20) - 2
            val nowElapsed = rng.nextLong() % 1_000_000_000L
            val usable = decoded.usable(curBoot, nowElapsed)
            val expected = boot >= 0 && boot == curBoot && elapsed in 0..nowElapsed && wall >= 1_577_836_800_000L
            assertEquals(expected, usable)
        }
        for (bad in listOf("", "1,2", "1,2,3,4", "a,2,3", "1,b,3", "1,2,c")) {
            assertNull("Malformed anchor '$bad' must decode to null", SavedAnchor.decode(bad))
        }
    }

    @Test fun sntpClientParseAndRejectMalformedProperties() {
        Prop.forAll("d7193529 SntpClient RFC 4330", trials = 300) { rng, _ ->
            val request = ByteArray(48)
            val reply = ByteArray(48)
            // Fill originate/transmit 8-byte cookie
            for (i in 0 until 8) {
                val b = (rng.nextInt(254) + 1).toByte()
                request[40 + i] = b
                reply[24 + i] = b
            }
            val leap = rng.nextInt(4)
            val mode = rng.nextInt(8)
            val stratum = rng.nextInt(20)
            reply[0] = ((leap shl 6) or (3 shl 3) or mode).toByte()
            reply[1] = stratum.toByte()
            // Write valid era-0 timestamps (year ~2026 -> seconds ~ 3.97e9 -> top bit 1)
            val sec1 = 3_970_000_000L + rng.nextInt(1_000_000)
            val sec2 = sec1 + rng.nextInt(5)
            fun putTs(buf: ByteArray, at: Int, sec: Long, frac: Long) {
                for (i in 0 until 4) {
                    buf[at + i] = (sec shr (24 - 8 * i)).toByte()
                    buf[at + 4 + i] = (frac shr (24 - 8 * i)).toByte()
                }
            }
            putTs(reply, 32, sec1, rng.nextInt(1_000_000).toLong())
            putTs(reply, 40, sec2, rng.nextInt(1_000_000).toLong())

            val t0 = 1_760_000_000_000L + rng.nextInt(100_000)
            val t3 = t0 + rng.nextInt(500)
            val parsed = SntpClient.parse("pool", request, reply, t0, t3)
            val shouldAccept = mode == 4 && leap != 3 && stratum in 1..15
            assertEquals(shouldAccept, parsed != null)
            if (parsed != null) {
                assertTrue("RTT must be non-negative: ${parsed.rttMillis}", parsed.rttMillis >= 0L)
                val anchored = SntpClient.anchored(parsed, t0, 5_000L, t3 - t0)
                assertEquals(5_000L + (t3 - t0) / 2, anchored.anchorElapsedMillis)
                assertEquals(t0 + (t3 - t0) / 2 + parsed.offsetMillis, anchored.anchorWallMillis)
            }
            // Corrupting any single byte of the 8-byte originate cookie MUST reject the reply
            if (shouldAccept) {
                val idx = 24 + rng.nextInt(8)
                reply[idx] = (reply[idx].toInt() xor 0xFF).toByte()
                assertNull("Mismatched originate timestamp must be rejected", SntpClient.parse("pool", request, reply, t0, t3))
            }
        }
    }

    @Test fun wallClockImmuneToSystemClockJumpsOnceAnchored() {
        try {
            Prop.forAll("d7193529 WallClock monotonic anchor", trials = 150) { rng, _ ->
                var sys = 1_230_768_000_000L // 2009 bad ROM clock
                var mono = 10_000L
                WallClock.reset(realtime = { sys }, monotonic = { mono })
                assertFalse(WallClock.synced)
                assertEquals(sys, WallClock.now())

                val trueBase = 1_795_000_000_000L + rng.nextInt(1_000_000)
                val anchorMono = mono
                WallClock.adopt(trueBase, anchorMono)
                assertTrue(WallClock.synced)

                repeat(20) {
                    val dt = rng.nextInt(60_000).toLong()
                    mono += dt
                    // Wild arbitrary ROM clock jumps (backward to 1970, forward to 2099)
                    sys = rng.nextLong()
                    WallClock.systemClockChanged()
                    assertEquals(trueBase + (mono - anchorMono), WallClock.now())
                }
            }
        } finally {
            WallClock.reset()
        }
    }

    // Commit c192c3ee: "Fix mounted landscape orientation"
    @Test fun mountedLandscapeOrientationProperty() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, DeviceOrientation.forced(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE))
        for (req in listOf(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR,
        )) {
            assertEquals(req, DeviceOrientation.forced(req))
        }
    }

    // Commit cebdd951: "Fix photo stage edges during burn-in drift"
    @Test fun burnInSmoothBoundedQuantizedProperty() {
        BurnIn.forced = null
        Prop.forAll("cebdd951 BurnIn bounds and smoothness", trials = 400) { rng, _ ->
            val t = (rng.nextLong() and 0x7FFF_FFFF_FFFFL)
            val (x1, y1) = BurnIn.offset(t)
            val (x2, y2) = BurnIn.offset(t + 1_000L)
            assertTrue(abs(x1) <= BurnIn.MAX_X && abs(y1) <= BurnIn.MAX_Y)
            // Quantized to 1/8 px
            assertEquals(x1 * 8f, kotlin.math.round(x1 * 8f), 0f)
            assertEquals(y1 * 8f, kotlin.math.round(y1 * 8f), 0f)
            // Adjacent seconds never jump by more than 1px
            assertTrue("Burn-in jumped too fast in 1s: dx=${abs(x2 - x1)} dy=${abs(y2 - y1)}",
                abs(x2 - x1) <= 1f && abs(y2 - y1) <= 1f)
        }
    }

    // Commit 64c33529: TileCadence respects interval, movement suppression, and fair round-robin
    @Test fun tileCadenceFairRoundRobinAndIntervalProperty() {
        Prop.forAll("64c33529 TileCadence", trials = 200) { rng, _ ->
            val cadence = TileCadence()
            val interval = (1_000 + rng.nextInt(10_000)).toLong()
            val count = 1 + rng.nextInt(8)
            val eligible = List(count) { rng.nextBoolean() }
            var now = 0L
            // First select arms due timer and returns null
            assertNull(cadence.select(now, allowed = true, intervalMillis = interval, eligible = eligible, moving = false))
            // Before interval elapses, always null
            assertNull(cadence.select(now + interval - 1, allowed = true, intervalMillis = interval, eligible = eligible, moving = false))
            // While moving, always null even past due
            assertNull(cadence.select(now + interval, allowed = true, intervalMillis = interval, eligible = eligible, moving = true))
            // Collect k flips where k = number of eligible tiles; must visit every eligible tile exactly once
            val expectedCount = eligible.count { it }
            val visited = mutableListOf<Int>()
            now += interval
            repeat(expectedCount) {
                val chosen = cadence.select(now, allowed = true, intervalMillis = interval, eligible = eligible, moving = false)
                assertNotNull(chosen)
                assertTrue(eligible[chosen!!])
                visited += chosen
                now += interval
            }
            assertEquals("Round-robin must visit each eligible tile exactly once", expectedCount, visited.toSet().size)
        }
    }

    // Commit 251d9729: D2 clock backward tick guard, PublishPolicy, DragPrediction, ImmediateClick
    @Test fun responsivenessCommit251d9729Properties() {
        Prop.forAll("251d9729 ClockSchedule monotonic bucket", trials = 300) { rng, _ ->
            val prev = rng.nextLong() / 2
            val curr = rng.nextLong() / 2
            assertTrue("force=true must always accept", ClockSchedule.acceptsBucket(curr, prev, force = true))
            assertEquals("force=false must reject backward buckets", curr >= prev, ClockSchedule.acceptsBucket(curr, prev, force = false))
        }

        Prop.forAll("251d9729 PublishPolicy", trials = 300) { rng, _ ->
            val now = 10_000L + rng.nextInt(100_000)
            val lastEvent = if (rng.nextBoolean()) now - rng.nextInt(1_000) else null
            val lastFast = if (rng.nextBoolean()) now - rng.nextInt(100) else null
            val delay = PublishPolicy.delay(now, lastEvent, lastFast)
            assertTrue("Delay must be in [0, 50]: $delay", delay in 0L..50L)
            if (PublishPolicy.inUserWindow(now, lastEvent)) {
                assertTrue("User-window publish delay must be <= 16ms: $delay", delay <= 16L)
            } else {
                assertEquals(50L, delay)
            }
        }

        Prop.forAll("251d9729 DragPrediction", trials = 300) { rng, _ ->
            val millis = 1 + rng.nextInt(20)
            val pred = DragPrediction(millis)
            var t = 1_000L
            var pos = (rng.nextFloat() - 0.5f) * 400f
            // First sample must never project
            assertEquals(pos, pred.sample(pos, t, 1000f), 0f)
            repeat(20) {
                t += 1 + rng.nextInt(32)
                val step = (rng.nextFloat() - 0.5f) * 80f
                pos += step
                val vel = (rng.nextFloat() - 0.5f) * 2000f
                val out = pred.sample(pos, t, vel)
                assertTrue("Projected position must be finite", out.isFinite())
                // Never cross zero from pos's sign
                if (pos != 0f) {
                    assertTrue("Projected $out crossed zero from $pos", out == 0f || out.sign == pos.sign)
                }
            }
        }

        // Exhaustive over all 2^7 = 128 combinations of ImmediateClick.canClick
        var trueCount = 0
        for (mask in 0 until 128) {
            val pressed = (mask and 1) != 0
            val inside = (mask and 2) != 0
            val single = (mask and 4) != 0
            val cancelled = (mask and 8) != 0
            val longPressed = (mask and 16) != 0
            val enabled = (mask and 32) != 0
            val clickable = (mask and 64) != 0
            val result = ImmediateClick.canClick(pressed, inside, single, cancelled, longPressed, enabled, clickable)
            val expected = pressed && inside && single && !cancelled && !longPressed && enabled && clickable
            assertEquals(expected, result)
            if (result) trueCount++
        }
        assertEquals(1, trueCount)
    }

    // SettingTime 5-minute bijection + wraparound, SettingField idempotence, ModeSettings corrupt-lux recovery
    @Test fun settingsTimeFieldAndModeRecoveryProperties() {
        // Exhaustive over all 288 valid 5-minute grid points
        for (m in 0 until 1440 step 5) {
            val formatted = SettingTime.format(m)
            assertEquals(m, SettingTime.minutes(formatted))
            assertEquals(formatted, SettingTime.shift(SettingTime.shift(formatted, 35), -35))
            assertEquals(formatted, SettingTime.shift(formatted, 1440))
            assertEquals(formatted, SettingTime.shift(formatted, -1440))
        }
        // Edit single-commit / cancel guard
        Prop.forAll("SettingTime.Edit single commit", trials = 100) { rng, _ ->
            val start = SettingTime.format(rng.nextInt(288) * 5)
            val edit = SettingTime.Edit(start)
            val cancelled = rng.nextBoolean()
            edit.move((rng.nextInt(40) - 20) * 5)
            if (cancelled) {
                edit.cancel()
                val frozen = edit.value
                edit.move(15)
                assertEquals(frozen, edit.value)
                assertNull(edit.commit())
            } else {
                val committed = edit.commit()
                assertNotNull(committed)
                assertNull("Second commit must return null", edit.commit())
            }
        }

        // SettingField validate idempotence & non-finite / control-char rejection
        val numField = SettingField("n", FieldType.NUMBER, "N", 10L, min = 0.0, max = 100.0)
        val txtField = SettingField("t", FieldType.TEXT, "T", "", maxLength = 32)
        val choiceField = SettingField("c", FieldType.CHOICE, "C", "a", choices = listOf(Choice("a", "A"), Choice("b", "B")))
        Prop.forAll("SettingField validation idempotence", trials = 200) { rng, _ ->
            val v = rng.nextDouble() * 100.0
            val first = numField.validate(v)
            assertEquals(first, numField.validate(first))
            assertThrows(SettingError::class.java) { numField.validate(Double.NaN) }
            assertThrows(SettingError::class.java) { numField.validate(Double.POSITIVE_INFINITY) }
            assertThrows(SettingError::class.java) { numField.validate(-0.1) }
            assertThrows(SettingError::class.java) { numField.validate(100.1) }
            val s = "ok_${rng.nextInt(1000)}"
            assertEquals(s, txtField.validate(txtField.validate(s)))
            assertThrows(SettingError::class.java) { txtField.validate("bad\u0000text") }
            assertThrows(SettingError::class.java) { txtField.validate("x".repeat(33)) }
            assertEquals("b", choiceField.validate(choiceField.validate("b")))
            assertThrows(SettingError::class.java) { choiceField.validate("z") }
        }

        // ModeSettings recovers cleanly from corrupt numeric lux pairs on disk (no boot crash loop)
        val schema = File(TzTestSupport.dir.parentFile, "schema/settings/system.json").readText()
        val store = SettingsStore(object : SettingsPersistence {
            override fun read(name: String): ByteArray? = null
            override fun write(name: String, bytes: ByteArray) = Unit
        }).also { it.register(SystemSettings.parse(schema)) }
        val defaults = store.snapshot(SettingsStore.SYSTEM)
        val corrupt = defaults + mapOf(
            "theme.night_below_lux" to 50.0, "theme.night_above_lux" to 10.0,
            "theme.dark_below_lux" to 200.0, "theme.light_above_lux" to 200.0,
        )
        val parsed = ModeSettings.parse(corrupt, defaults)
        assertTrue(parsed.config.veryDarkExitLux > parsed.config.veryDarkEnterLux)
        assertTrue(parsed.config.windowExitLux > parsed.config.windowEnterLux)
        assertTrue("theme.night_below_lux" in parsed.fallbackWindows)
        assertTrue("theme.dark_below_lux" in parsed.fallbackWindows)
    }
}
