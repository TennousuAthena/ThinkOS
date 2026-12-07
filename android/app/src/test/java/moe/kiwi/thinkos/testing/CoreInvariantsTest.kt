package moe.kiwi.thinkos.testing

import moe.kiwi.thinkos.anim.ClockSchedule
import moe.kiwi.thinkos.anim.FrameGovernor
import moe.kiwi.thinkos.anim.Motion
import moe.kiwi.thinkos.core.Attention
import moe.kiwi.thinkos.core.AttentionPolicy
import moe.kiwi.thinkos.core.AttentionTimings
import moe.kiwi.thinkos.core.BackGate
import moe.kiwi.thinkos.core.BackGesture
import moe.kiwi.thinkos.core.Mode
import moe.kiwi.thinkos.core.ModeController
import moe.kiwi.thinkos.core.ModeSettings
import moe.kiwi.thinkos.core.NavStack
import moe.kiwi.thinkos.core.OnboardingPolicy
import moe.kiwi.thinkos.core.SleepTaps
import moe.kiwi.thinkos.core.Theme
import moe.kiwi.thinkos.core.ThemePolicy
import moe.kiwi.thinkos.core.ThemeThresholds
import moe.kiwi.thinkos.core.ThemeTimings
import moe.kiwi.thinkos.plugin.JsonDocument
import moe.kiwi.thinkos.plugin.PluginFiles
import moe.kiwi.thinkos.settings.FieldType
import moe.kiwi.thinkos.settings.SettingError
import moe.kiwi.thinkos.settings.SettingField
import moe.kiwi.thinkos.settings.SettingsPersistence
import moe.kiwi.thinkos.settings.SettingsScope
import moe.kiwi.thinkos.settings.SettingsStore
import moe.kiwi.thinkos.settings.SystemSettings
import moe.kiwi.thinkos.ui.Binding
import moe.kiwi.thinkos.ui.BurnIn
import moe.kiwi.thinkos.ui.DragPrediction
import moe.kiwi.thinkos.ui.ImmediateClick
import moe.kiwi.thinkos.ui.PageCacheKey
import moe.kiwi.thinkos.ui.PageCachePolicy
import moe.kiwi.thinkos.ui.RenderGeometry
import moe.kiwi.thinkos.ui.TileColor
import moe.kiwi.thinkos.ui.WarmSlot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

/**
 * Exhaustive model checking and property-based verification of implicit invariants across the
 * ThinkOS core runtime (core, anim, settings, plugin, ui).
 */
class CoreInvariantsTest {

    // ---- 1. FrameGovernor: exhaustive proof over all 64 input states ----

    @Test fun frameGovernorExhaustiveBoundsAndPriorities() {
        val allowedFps = setOf(1, 3, 5, 30, 60)
        var checked = 0
        for (attention in Attention.values()) {
            for (reduced in listOf(false, true)) {
                for (touching in listOf(false, true)) {
                    for (active in listOf(false, true)) {
                        for (ambient in listOf(false, true)) {
                            val gov = FrameGovernor().apply {
                                this.attention = attention
                                this.reducedMotion = reduced
                                this.touching = touching
                                this.activeAnimations = active
                                this.ambientAnimations = ambient
                            }
                            val fps = gov.fps
                            assertTrue("Unexpected fps=$fps", fps in allowedFps)
                            if (reduced) assertEquals("reducedMotion must cap at 5fps", 5, fps)
                            if (!reduced && attention == Attention.ASLEEP) assertTrue("ASLEEP must be <= 5fps", fps <= 5)
                            if (!reduced && attention != Attention.ASLEEP && touching) assertEquals("touching must run at 60fps", 60, fps)
                            checked++
                        }
                    }
                }
            }
        }
        assertEquals(64, checked)
    }

    // ---- 2. NavStack: exhaustive BFS model check over bounded state space ----

    @Test fun navStackExhaustiveModelCheck() {
        data class Snapshot(val base: NavStack.Frame?, val layers: List<NavStack.Layer>)
        val pages = listOf("home", "app1", "app2")
        val kinds = listOf(NavStack.Kind.APP, NavStack.Kind.TAKEOVER, NavStack.Kind.SETTINGS)
        val variants = listOf("v1", "v2")

        fun rebuild(s: Snapshot): NavStack {
            val nav = NavStack(maxLayers = 3)
            if (s.layers.isNotEmpty()) {
                var from = s.base!!
                for (layer in s.layers) {
                    assertTrue(nav.push(from, layer.kind, layer.frame))
                    from = layer.frame
                }
            }
            return nav
        }

        // Model-check concrete NavStack transitions by keeping parallel abstract state + executing on real NavStack.
        val actions = mutableListOf<String>()
        for (p in pages) for (k in kinds) actions += "push:$p:$k"
        for (p in pages) actions += "replace:$p"
        for (v in variants) actions += "variant:$v"
        actions += "pop"
        actions += "clear"
        for (p in pages) actions += "remove:$p"
        for (k in kinds) actions += "removeKind:$k"
        for (p in pages) actions += "unwind:$p"
        actions += "prune:no_app1"
        actions += "prune:none"

        fun applyAction(state: Snapshot, action: String): Pair<Snapshot, NavStack> {
            val nav = rebuild(state)
            val beforeDepth = nav.depth
            val parts = action.split(':')
            when (parts[0]) {
                "push" -> {
                    val from = state.layers.lastOrNull()?.frame ?: NavStack.Frame("home", "v1")
                    val ok = nav.push(from, NavStack.Kind.valueOf(parts[2]), NavStack.Frame(parts[1], "v1"))
                    assertEquals(beforeDepth < 3, ok)
                }
                "replace" -> {
                    val ok = nav.replaceTop(NavStack.Frame(parts[1], "v2"))
                    assertEquals(beforeDepth > 0, ok)
                }
                "variant" -> nav.variantChanged(parts[1])
                "pop" -> {
                    val belowBefore = nav.below
                    val popped = nav.pop()
                    assertEquals(belowBefore, popped)
                }
                "clear" -> nav.clear()
                "remove" -> nav.remove(parts[1])
                "removeKind" -> nav.removeKind(NavStack.Kind.valueOf(parts[1]))
                "unwind" -> nav.unwindTo(parts[1])
                "prune" -> when (parts[1]) {
                    "no_app1" -> nav.prune { it != "app1" }
                    "none" -> nav.prune { false }
                }
            }
            // Extract resulting Snapshot by popping a copy? Instead inspect via invariants and pop sequence.
            val depth = nav.depth
            val isEmpty = nav.isEmpty
            val below = nav.below
            val top = nav.top
            // Verify invariants on live NavStack BEFORE draining to read state
            assertEquals("isEmpty must match depth == 0", depth == 0, isEmpty)
            assertEquals("below must be null iff isEmpty", isEmpty, below == null)
            assertEquals("top must be null iff isEmpty", isEmpty, top == null)
            assertTrue("depth must not exceed maxLayers", depth in 0..3)

            // Drain nav to serialize exact canonical Snapshot (base + layers)
            val poppedLayers = ArrayList<NavStack.Layer>(depth)
            var baseFrame: NavStack.Frame? = null
            while (!nav.isEmpty) {
                poppedLayers += nav.top!!
                val under = nav.pop()
                if (nav.isEmpty) baseFrame = under
            }
            poppedLayers.reverse()
            val nextSnap = Snapshot(baseFrame, poppedLayers)
            return nextSnap to rebuild(nextSnap)
        }

        val result = Prop.modelCheck(
            initial = Snapshot(null, emptyList()),
            actions = { actions },
            step = { s, a -> applyAction(s, a).first },
            invariant = { s ->
                when {
                    s.layers.size > 3 -> "depth > maxLayers: ${s.layers.size}"
                    s.layers.isEmpty() != (s.base == null) -> "base/layers mismatch: $s"
                    else -> null
                }
            },
            maxStates = 10_000,
        )
        assertTrue("NavStack model check failed: $result", result is Prop.ModelCheckResult.Proved)
        val proved = result as Prop.ModelCheckResult.Proved
        assertTrue("Expected exhaustive proof, got ${proved.statesExplored}", proved.exhaustive)
    }

    // ---- 3. BackGate: exhaustive liveness proof (hung plugin can never trap user) ----

    @Test fun backGateNeverTrapsUserPastGracePeriod() {
        Prop.forAll("BackGate liveness", trials = 300) { rng, _ ->
            val grace = (1 + rng.nextInt(5_000)).toLong()
            val gate = BackGate(grace)
            val plugin = "hung.app"
            gate.intercept(plugin, true)
            var now = rng.nextInt(10_000).toLong()
            val firstPress = now
            assertEquals(BackGate.Verdict.DELIVER, gate.back(plugin, now))
            // Spam arbitrary number of back presses strictly before firstPress + grace
            val presses = rng.nextInt(20)
            for (i in 0 until presses) {
                val step = if (grace <= 1) 0L else rng.nextInt(grace.toInt()).toLong()
                val candidate = minOf(firstPress + grace - 1, now + step)
                if (candidate >= now) {
                    now = candidate
                    assertEquals(BackGate.Verdict.DELIVER, gate.back(plugin, now))
                }
            }
            // First press at or after firstPress + grace MUST escape and clear interception
            val escapeAt = firstPress + grace + rng.nextInt(5_000)
            assertEquals(BackGate.Verdict.LEAVE, gate.back(plugin, escapeAt))
            assertFalse("Hung plugin must forfeit interception on timeout", gate.intercepts(plugin))
        }
    }

    // ---- 4. SettingsStore: cross-field numeric constraints & secret isolation ----

    private fun memoryPersistence() = object : SettingsPersistence {
        val data = mutableMapOf<String, ByteArray>()
        override fun read(name: String): ByteArray? = data[name]
        override fun write(name: String, bytes: ByteArray) { data[name] = bytes }
    }

    private fun orderedNumericScope(): SettingsScope = SettingsScope(
        id = "test",
        name = "Test",
        fields = linkedMapOf(
            "low" to SettingField(key = "low", type = FieldType.NUMBER, label = "Low", default = 50.0, min = 0.0, max = 500.0),
            "high" to SettingField(key = "high", type = FieldType.NUMBER, label = "High", default = 120.0, min = 0.0, max = 500.0),
            "start" to SettingField(key = "start", type = FieldType.TIME, label = "Start", default = "23:00"),
            "end" to SettingField(key = "end", type = FieldType.TIME, label = "End", default = "07:00"),
            "token" to SettingField(key = "token", type = FieldType.TEXT, label = "Token", default = "", secret = true),
        ),
        constraints = listOf("low" to "high", "start" to "end"),
    )

    @Test fun settingsStorePreservesAllCrossFieldConstraintsAcrossResetAndServerApply() {
        Prop.forAll("SettingsStore constraints", trials = 250) { rng, _ ->
            val store = SettingsStore(memoryPersistence())
            val scope = orderedNumericScope()
            store.register(scope)
            val times = listOf("00:00", "07:00", "12:00", "19:00", "23:00")

            fun checkInvariant(op: String) {
                val low = (store.get("test", "low") as Number).toDouble()
                val high = (store.get("test", "high") as Number).toDouble()
                assertTrue("Numeric constraint violated after $op: low=$low >= high=$high", low < high)
                val start = store.get("test", "start") as String
                val end = store.get("test", "end") as String
                assertNotEquals("Time constraint violated after $op: start=$start == end=$end", start, end)
            }

            repeat(30) {
                when (rng.nextInt(6)) {
                    0 -> {
                        val k = if (rng.nextBoolean()) "low" else "high"
                        val v = rng.nextInt(501).toDouble()
                        runCatching { store.set("test", k, v) }
                        checkInvariant("set($k=$v)")
                    }
                    1 -> {
                        val l = rng.nextInt(501).toDouble()
                        val h = rng.nextInt(501).toDouble()
                        runCatching { store.setMany("test", mapOf("low" to l, "high" to h)) }
                        checkInvariant("setMany(low=$l, high=$h)")
                    }
                    2 -> {
                        val k = listOf("low", "high", "start", "end", null)[rng.nextInt(5)]
                        runCatching { store.reset("test", k) }
                        checkInvariant("reset($k)")
                    }
                    3 -> {
                        val s = times[rng.nextInt(times.size)]
                        val e = times[rng.nextInt(times.size)]
                        runCatching { store.setMany("test", mapOf("start" to s, "end" to e)) }
                        checkInvariant("setMany(start=$s, end=$e)")
                    }
                    4 -> {
                        val pluginObj = JSONObject()
                        if (rng.nextBoolean()) pluginObj.put("low", rng.nextInt(501))
                        if (rng.nextBoolean()) pluginObj.put("high", rng.nextInt(501))
                        if (rng.nextBoolean()) pluginObj.put("start", times[rng.nextInt(times.size)])
                        if (rng.nextBoolean()) pluginObj.put("end", times[rng.nextInt(times.size)])
                        store.applyServer(JSONObject().put("plugins", JSONObject().put("test", pluginObj)))
                        checkInvariant("applyServer($pluginObj)")
                    }
                    5 -> {
                        store.resetAll()
                        checkInvariant("resetAll()")
                    }
                }
            }
        }
    }

    @Test fun settingsStoreNeverLeaksSecretsWhenScopeUnregistered() {
        val persistence = memoryPersistence()
        val store1 = SettingsStore(persistence)
        store1.register(orderedNumericScope())
        store1.set("test", "token", "super-secret-api-key")
        store1.flush()

        // New process starts before plugin "test" has registered its scope
        val store2 = SettingsStore(persistence)
        val leaked = store2.overrides().optJSONObject("test")?.optString("token").orEmpty()
        assertEquals("Unregistered scope must fail closed and never leak secrets", "", leaked)
    }

    // ---- 5. Binding: diff completeness + non-finite time/date safety ----

    @Test fun bindingDiffCompletenessAndNonFiniteSafety() {
        // Non-finite numbers passed to | time or | date must not silently format epoch 0 / year 292M
        val nanState = JSONObject().put("ts", "NaN").put("inf", "Infinity")
        assertEquals("", Binding.render("{{ts | time}}", nanState, "main"))
        assertEquals("", Binding.render("{{inf | date}}", nanState, "main"))

        Prop.forAll("Binding diff completeness", trials = 200) { rng, _ ->
            fun randomJson(depth: Int): JSONObject {
                val obj = JSONObject()
                val keys = listOf("a", "b", "c", "items")
                for (k in keys) {
                    if (rng.nextInt(3) == 0) continue
                    val v: Any = when {
                        k == "items" && depth < 2 -> JSONArray().apply {
                            repeat(rng.nextInt(3)) { put(randomJson(depth + 1)) }
                        }
                        depth < 2 && rng.nextInt(3) == 0 -> randomJson(depth + 1)
                        rng.nextBoolean() -> rng.nextInt(5)
                        else -> "v${rng.nextInt(4)}"
                    }
                    obj.put(k, v)
                }
                return obj
            }
            val old = randomJson(0)
            val next = randomJson(0)
            val changed = Binding.changed(old, next)
            val templates = listOf(
                "{{a}}", "{{b}}", "{{a.b}}", "{{items.0.a}}", "{{items.1.b}}",
                "{{a | default 'x'}} - {{b | upper}}", "{{items}}",
            ).map(Binding::compile)
            for (t in templates) {
                val before = t.render(old, "v")
                val after = t.render(next, "v")
                if (before != after) {
                    assertTrue(
                        "Template output changed ('$before' -> '$after') but affected($changed) was false; old=$old next=$next",
                        t.affected(changed),
                    )
                }
            }
        }
    }

    // ---- 6. JsonDocument: exact byte accounting, rollback atomicity, snapshot immutability ----

    @Test fun jsonDocumentExactBytesAndSnapshotImmutability() {
        Prop.forAll("JsonDocument invariants", trials = 150) { rng, _ ->
            val doc = JsonDocument(limit = 512)
            val snapshots = mutableListOf<Pair<JSONObject, String>>()
            val keys = listOf("a", "b", "nested", "arr", "zh")
            repeat(25) {
                val patch = JSONObject()
                val k = keys[rng.nextInt(keys.size)]
                when (rng.nextInt(6)) {
                    0 -> patch.put(k, rng.nextInt(1000))
                    1 -> patch.put(k, "汉".repeat(rng.nextInt(20)) + "a/b\"\\")
                    2 -> patch.put(k, JSONObject().put(keys[rng.nextInt(keys.size)], rng.nextInt(100)))
                    3 -> patch.put(k, JSONArray().apply { repeat(rng.nextInt(5)) { put(rng.nextInt(10)) } })
                    4 -> patch.put(k, JSONObject.NULL)
                    5 -> patch.put(k, "x".repeat(600)) // exceed limit
                }
                val beforeJson = doc.value.toString()
                val beforeBytes = doc.bytes
                val ok = runCatching { doc.merge(patch) }.isSuccess
                if (!ok) {
                    assertEquals("Failed merge mutated value", beforeJson, doc.value.toString())
                    assertEquals("Failed merge mutated bytes", beforeBytes, doc.bytes)
                }
                val actualBytes = doc.value.toString().toByteArray(Charsets.UTF_8).size
                assertEquals("JsonDocument.bytes drifted from actual UTF-8 byte length", actualBytes, doc.bytes)
                assertTrue("JsonDocument exceeded limit: ${doc.bytes}", doc.bytes <= 512)
                if (rng.nextInt(3) == 0) {
                    val snap = doc.snapshot()
                    snapshots += snap to snap.toString()
                }
                for ((snap, expected) in snapshots) {
                    assertEquals("Previous snapshot was mutated by later merge!", expected, snap.toString())
                }
            }
        }
    }

    // ---- 7. PageCachePolicy: bounded size, unique keys, exact-once discard, no use-after-discard ----

    @Test fun pageCachePolicyLifecycleInvariants() {
        Prop.forAll("PageCachePolicy lifecycle", trials = 250) { rng, _ ->
            class FakeView(val id: Int) { var discarded = 0 }
            var nextId = 0
            val all = mutableListOf<FakeView>()
            val cache = PageCachePolicy<FakeView> { it.discarded++ }
            val slots = WarmSlot.values()
            val keys = listOf(
                PageCacheKey("clock", "digital"), PageCacheKey("clock", "analog"),
                PageCacheKey("weather", "main"), PageCacheKey("gallery", "main"),
                PageCacheKey("home", "main"),
            )
            repeat(40) {
                when (rng.nextInt(5)) {
                    0 -> {
                        val v = FakeView(nextId++).also { all += it }
                        cache.put(slots[rng.nextInt(slots.size)], keys[rng.nextInt(keys.size)], v)
                    }
                    1 -> {
                        // Re-putting an already cached view instance must never discard it while keeping it cached!
                        val existing = cache.views.firstOrNull()
                        if (existing != null) {
                            cache.put(slots[rng.nextInt(slots.size)], keys[rng.nextInt(keys.size)], existing)
                        }
                    }
                    2 -> cache.take(keys[rng.nextInt(keys.size)])
                    3 -> cache.drop(slots[rng.nextInt(slots.size)])
                    4 -> {
                        val map = linkedMapOf<WarmSlot, PageCacheKey>()
                        for (s in slots) if (rng.nextBoolean()) map[s] = keys[rng.nextInt(keys.size)]
                        cache.assign(map)
                    }
                }
                assertTrue("Cache exceeded MAX_WARM: ${cache.size}", cache.size <= PageCachePolicy.MAX_WARM)
                for (live in cache.views) {
                    assertEquals("Cached view ${live.id} was already discarded!", 0, live.discarded)
                }
                for (v in all) {
                    assertTrue("View ${v.id} discarded more than once (${v.discarded})", v.discarded <= 1)
                }
            }
        }
    }

    @Test fun motionSettleNeverOvershootsAndConverges() {
        Prop.forAll("Motion.settle zero overshoot", trials = 500) { rng, _ ->
            val from = (rng.nextDouble(-1280.0, 1280.0)).toFloat()
            val to = (rng.nextDouble(-1280.0, 1280.0)).toFloat()
            val velocity = (rng.nextDouble(-12000.0, 12000.0)).toFloat()
            assertEquals(from, Motion.settleValue(from, to, velocity, 0.0), 1e-4f)
            val durMs = Motion.settleDurationMs(from, to, velocity)
            assertTrue("Duration out of bounds: $durMs", durMs in 0L..420L)
            if (kotlin.math.abs(from - to) >= 0.5f) {
                var tMs = 0
                while (tMs <= durMs.toInt() + 100) {
                    val v = Motion.settleValue(from, to, velocity, tMs / 1000.0)
                    if (from < to) {
                        assertTrue("Overshot above to ($from -> $to, vel=$velocity, t=${tMs}ms): $v", v <= to + 1e-4f)
                    } else {
                        assertTrue("Overshot below to ($from -> $to, vel=$velocity, t=${tMs}ms): $v", v >= to - 1e-4f)
                    }
                    tMs += 8
                }
                val endVal = Motion.settleValue(from, to, velocity, durMs / 1000.0)
                if (durMs < 420L) {
                    assertTrue("Did not converge at dur=$durMs: end=$endVal vs to=$to", kotlin.math.abs(endVal - to) < 0.6f)
                }
            }
        }
    }

    // ---- 8. TileColor: WCAG contrast invariant across full sRGB lattice + night levels ----

    @Test fun tileColorNightSafeAlwaysMeetsContrastFloor() {
        val steps = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 255)
        val nights = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 0.9f, 1.0f)
        for (n in nights) {
            for (r in steps) for (g in steps) for (b in steps) {
                val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                val safe = TileColor.nightSafe(color, n)
                val fg = TileColor.nightForeground(safe, n)
                val ratio = TileColor.contrast(TileColor.filtered(safe, n), TileColor.filtered(fg, n))
                assertTrue(
                    "Contrast failed for color=#%06x night=$n -> safe=#%06x fg=#%06x ratio=$ratio".format(color and 0xFFFFFF, safe and 0xFFFFFF, fg and 0xFFFFFF),
                    ratio >= TileColor.WHITE_MIN,
                )
            }
        }
    }

    // ---- 9. RenderGeometry: tiles non-overlap, bounds, verticalHeights conservation, chart finiteness ----

    @Test fun renderGeometryInvariants() {
        Prop.forAll("RenderGeometry.verticalHeights", trials = 400) { rng, _ ->
            val avail = rng.nextInt(2500) - 50
            val count = rng.nextInt(12)
            val measured = List(count) { rng.nextInt(500) - 20 }
            val specialWeights = listOf(0.0, 1.0, 2.5, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE, 1e-300)
            val weights = List(count) { specialWeights[rng.nextInt(specialWeights.size)] }
            val gap = rng.nextInt(80) - 10
            val alloc = RenderGeometry.verticalHeights(avail, measured, weights, gap)
            val clampedAvail = avail.coerceAtLeast(0)
            assertEquals(count, alloc.heights.size)
            assertTrue(alloc.gap >= 0)
            assertTrue(alloc.offset >= 0)
            assertTrue(alloc.heights.all { it >= 0 })
            val used = alloc.heights.sumOf { it.toLong() } + alloc.gap.toLong() * (count - 1).coerceAtLeast(0)
            assertTrue("Used $used > available $clampedAvail", used <= clampedAvail.toLong())
            val hasPositiveWeight = weights.any { it.isFinite() && it > 0.0 }
            if (count > 0 && hasPositiveWeight) {
                assertEquals("Positive weights must fill available height without losing pixels", clampedAvail.toLong(), used)
                assertEquals(0, alloc.offset)
            }
        }

        Prop.forAll("RenderGeometry.tiles", trials = 200) { rng, _ ->
            val w = 300 + rng.nextInt(1200)
            val h = 300 + rng.nextInt(1200)
            val density = 1f + rng.nextFloat() * 2f
            val kinds = listOf("small", "medium", "wide", "large", "unknown")
            val sizes = List(1 + rng.nextInt(20)) { kinds[rng.nextInt(kinds.size)] }
            val ltr = RenderGeometry.tiles(sizes, w, h, density, rtl = false)
            val rtl = RenderGeometry.tiles(sizes, w, h, density, rtl = true)
            assertEquals(sizes.size, ltr.size)
            assertEquals(sizes.size, rtl.size)
            val placed = ltr.filterNotNull()
            for (i in placed.indices) {
                val a = placed[i]
                assertTrue("Box out of bounds: $a in ${w}x$h", a.left >= 0 && a.top >= 0 && a.right <= w && a.bottom <= h)
                assertTrue("Non-positive box: $a", a.width > 0 && a.height > 0)
                for (j in i + 1 until placed.size) {
                    val b = placed[j]
                    val overlap = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
                    assertFalse("Tiles overlapped: $a vs $b", overlap)
                }
            }
            for (i in sizes.indices) {
                val l = ltr[i]; val r = rtl[i]
                assertEquals(l == null, r == null)
                if (l != null && r != null) {
                    assertEquals(w - l.right, r.left)
                    assertEquals(w - l.left, r.right)
                    assertEquals(l.top, r.top)
                    assertEquals(l.bottom, r.bottom)
                }
            }
        }
    }

    // ---- 10. ClockSchedule & BurnIn & BackGesture invariants ----

    @Test fun clockScheduleAndBurnInAndBackGestureInvariants() {
        Prop.forAll("ClockSchedule exactness", trials = 500) { rng, _ ->
            val wall = rng.nextLong() / 1000L // avoid Long overflow at extremes
            val period = listOf(1L, 100L, 1_000L, 60_000L, 3_600_000L)[rng.nextInt(5)]
            val b = ClockSchedule.bucket(wall, period)
            val nextBoundary = ClockSchedule.boundary(b, period)
            assertEquals(b + 1, ClockSchedule.bucket(nextBoundary, period))
            assertEquals(b, ClockSchedule.bucket(nextBoundary - 1, period))
            assertTrue(ClockSchedule.armDelay(wall, nextBoundary) >= 0L)
        }

        Prop.forAll("BurnIn bounds", trials = 500) { rng, _ ->
            val (x, y) = BurnIn.offset(rng.nextLong())
            assertTrue("BurnIn x out of bounds: $x", abs(x) <= BurnIn.MAX_X)
            assertTrue("BurnIn y out of bounds: $y", abs(y) <= BurnIn.MAX_Y)
        }

        Prop.forAll("BackGesture.classify soundness", trials = 500) { rng, _ ->
            val specials = floatArrayOf(-200f, -20f, 0f, 20f, 200f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
            val dx = if (rng.nextBoolean()) specials[rng.nextInt(specials.size)] else (rng.nextFloat() - 0.5f) * 200f
            val dy = if (rng.nextBoolean()) specials[rng.nextInt(specials.size)] else (rng.nextFloat() - 0.5f) * 200f
            val slop = 1f + rng.nextFloat() * 32f
            val back = rng.nextBoolean(); val pull = rng.nextBoolean(); val up = rng.nextBoolean()
            val v = BackGesture.classify(dx, dy, slop, back, pull, up)
            if (!back) assertNotEquals(BackGesture.Verdict.BACK, v)
            if (!pull) assertNotEquals(BackGesture.Verdict.PULL, v)
            if (!up) assertNotEquals(BackGesture.Verdict.UP, v)
        }
    }

    // ---- 11. PluginFiles: file/directory prefix collision ----

    @Test fun pluginFilesRejectsFileDirectoryPrefixCollision() {
        val manifest = """{"id":"demo","name":"Demo","version":"1.0.0","api":10,"pages":[]}""".toByteArray()
        val luaA = "return {}".toByteArray()
        val luaB = "return {}".toByteArray()
        val entries = listOf(
            "a.lua" to luaA,
            "a.lua/b.lua" to luaB,
            "manifest.json" to manifest,
        ).sortedBy { it.first }
        val canonical = buildString {
            for ((path, bytes) in entries) {
                append(path).append('\u0000').append(PluginFiles.sha256(bytes)).append('\n')
            }
        }
        val files = JSONArray().apply {
            for ((path, bytes) in entries) {
                put(JSONObject().put("path", path).put("sha256", PluginFiles.sha256(bytes)).put("size", bytes.size))
            }
        }
        val index = JSONObject()
            .put("id", "demo")
            .put("version", "1.0.0")
            .put("digest", PluginFiles.sha256(canonical.toByteArray()))
            .put("files", files)
        assertThrows(IllegalArgumentException::class.java) { PluginFiles.parse(index) }
    }

    // ---- 12. ModeController: randomized safety & liveness invariants ----

    @Test fun modeControllerSafetyAndLivenessInvariants() {
        val dayMillis = 24 * 60 * 60_000L
        val utc = object : ModeController.CivilClock {
            override fun dayAt(wallMillis: Long) = Math.floorDiv(wallMillis, dayMillis)
            override fun atLocal(day: Long, minuteOfDay: Int) = day * dayMillis + minuteOfDay * 60_000L
        }
        val sun = ModeController.SolarClock { d ->
            ModeController.SunTimes(utc.atLocal(d, 6 * 60), utc.atLocal(d, 18 * 60))
        }
        Prop.forAll("ModeController safety & liveness", trials = 150) { rng, _ ->
            val triggers = ModeController.Trigger.values()
            val config = ModeController.Config(
                trigger = triggers[rng.nextInt(triggers.size)],
                fixedWindow = ModeController.LocalWindow(19 * 60, 7 * 60),
                polarWindow = ModeController.LocalWindow(19 * 60, 7 * 60),
                sleepEnabled = rng.nextBoolean(),
                sleepWindow = ModeController.LocalWindow(23 * 60, 7 * 60),
                veryDarkEnterLux = 5f,
                veryDarkExitLux = 15f,
                veryDarkDwellMillis = (rng.nextInt(3) * 5_000L),
                windowEnterLux = 50f,
                windowExitLux = 120f,
                windowDwellMillis = (rng.nextInt(3) * 10_000L),
                minimumSwitchMillis = (rng.nextInt(3) * 30_000L),
                engagedDelayMillis = (rng.nextInt(3) * 60_000L),
                sleepDelayMillis = (rng.nextInt(3) * 60_000L),
            )
            var sunConsultedWhenUntrusted = false
            var currentWallTrusted = true
            val guardedSun = ModeController.SolarClock { d ->
                if (!currentWallTrusted) sunConsultedWhenUntrusted = true
                sun.times(d)
            }
            val controller = ModeController({ config }, utc, guardedSun)
            var elapsed = 0L
            var wall = 20_000L * dayMillis + 12 * 3_600_000L
            repeat(40) {
                val dt = rng.nextInt(90_000).toLong()
                elapsed += dt
                wall += dt
                val trusted = rng.nextInt(5) != 0
                currentWallTrusted = trusted
                val lux: Float? = when (rng.nextInt(7)) {
                    0 -> null
                    1 -> -5f
                    2 -> Float.NaN
                    3 -> Float.POSITIVE_INFINITY
                    4 -> 2f
                    5 -> 30f
                    else -> 200f
                }
                val engaged = rng.nextBoolean()
                val touched = rng.nextBoolean()
                val manual: ModeController.ManualAction? = when (rng.nextInt(12)) {
                    0 -> ModeController.ManualAction.Set(Mode.values()[rng.nextInt(3)], ModeController.ManualHold.NEXT_BOUNDARY)
                    1 -> ModeController.ManualAction.Set(Mode.values()[rng.nextInt(3)], ModeController.ManualHold.UNTIL_CHANGED)
                    2 -> ModeController.ManualAction.Wake(ModeController.ManualHold.NEXT_BOUNDARY)
                    3 -> ModeController.ManualAction.Clear
                    else -> null
                }
                val before = controller.mode
                val decision = controller.evaluate(ModeController.Input(elapsed, if (trusted) wall else null, lux, engaged, touched, manual))
                assertFalse("Untrusted clock consulted SolarClock!", sunConsultedWhenUntrusted)
                assertEquals(before == Mode.SLEEP && decision.mode != Mode.SLEEP, decision.exitSleepViaRedshift)
                assertEquals(touched && before == Mode.SLEEP, decision.suppressTouch)
                decision.nextEvaluationElapsedMillis?.let { next ->
                    assertTrue("nextEvaluation ($next) must be strictly > elapsed ($elapsed)", next > elapsed)
                }
                if (decision.deferred) {
                    assertNotNull("Deferred decision MUST schedule a future nextEvaluation", decision.nextEvaluationElapsedMillis)
                }
                if (!trusted && decision.manual == null && before != Mode.SLEEP) {
                    assertNotEquals("Untrusted clock must never automatically enter SLEEP", Mode.SLEEP, decision.mode)
                }
            }
        }
    }

    // ---- 13. ThemePolicy non-oscillation under constant lux & AttentionPolicy monotonicity ----

    @Test fun themePolicyNonOscillationAndAttentionMonotonicity() {
        Prop.forAll("ThemePolicy non-oscillation", trials = 200) { rng, _ ->
            val darkBelow = 10f + rng.nextFloat() * 80f
            val lightAbove = darkBelow + 1f + rng.nextFloat() * 150f
            val policy = ThemePolicy(
                initial = if (rng.nextBoolean()) Theme.LIGHT else Theme.DARK,
                timings = { ThemeTimings(dwellMillis = 10_000, minimumSwitchMillis = 30_000) },
                thresholds = { ThemeThresholds(mode = "auto", darkBelow = darkBelow, lightAbove = lightAbove) },
            )
            val lux = rng.nextFloat() * 300f
            var switches = 0
            var prev = policy.theme
            for (step in 0..20) {
                val next = policy.sample(lux, step * 20_000L, engaged = false)
                assertNotEquals("ThemePolicy must never output NIGHT", Theme.NIGHT, next)
                if (next != prev) { switches++; prev = next }
            }
            assertTrue("ThemePolicy oscillated ($switches switches) at constant lux=$lux", switches <= 1)
        }

        Prop.forAll("AttentionPolicy monotonicity when idle", trials = 200) { rng, _ ->
            val e = (1 + rng.nextInt(30_000)).toLong()
            val a = e + rng.nextInt(60_000).toLong()
            val s = a + rng.nextInt(60_000).toLong()
            val policy = AttentionPolicy(started = 0L) { AttentionTimings(e, a, s) }
            policy.touch(0L)
            var prevRank = 3 // ENGAGED
            var now = 0L
            repeat(20) {
                now += rng.nextInt(30_000).toLong()
                val level = policy.level(now, interactionActive = false)
                val rank = level.ordinal // ASLEEP=0, AMBIENT=1, AWAKE=2, ENGAGED=3
                assertTrue("Attention increased while idle: $prevRank -> $rank at t=$now", rank <= prevRank)
                prevRank = rank
            }
        }
    }
}
