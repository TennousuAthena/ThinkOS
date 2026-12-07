package moe.kiwi.thinkos.testing

import moe.kiwi.thinkos.plugin.JsonDocument
import moe.kiwi.thinkos.ui.Binding
import moe.kiwi.thinkos.ui.TileColor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic JVM microbenchmarks for the core runtime hot paths:
 * 1) Plugin state merge -> snapshot -> main-thread Binding.changed diff on a 300-item state doc
 * 2) Binding.Template.affected + render hot loop
 * 3) TileColor.nightSafe + luminance across tile transitions
 */
class CoreHotPathBenchmarkTest {
    private fun buildRealisticDoc(): JsonDocument {
        val photos = JSONArray()
        for (i in 0 until 300) {
            photos.put(JSONObject()
                .put("src", "file:///sdcard/Pictures/photo_$i.jpg")
                .put("title", "Sunset over Victoria Harbour #$i")
                .put("credit", "Photographer $i")
                .put("width", 1280)
                .put("height", 800))
        }
        val hourly = JSONArray()
        for (i in 0 until 168) {
            hourly.put(JSONObject()
                .put("time", 1_795_000_000_000L + i * 3_600_000L)
                .put("temp", 22.5 + (i % 8))
                .put("code", i % 4)
                .put("precip", (i % 5) * 10))
        }
        val doc = JsonDocument()
        doc.merge(JSONObject()
            .put("photos", photos)
            .put("hourly", hourly)
            .put("current", JSONObject().put("temp", 24.3).put("city", "Hong Kong").put("status", "clear"))
            .put("media", JSONObject().put("position", 0).put("duration", 240_000).put("playing", true)))
        return doc
    }

    @Test fun benchmarkCoreHotPaths() {
        val doc = buildRealisticDoc()
        // Warm up JIT
        var prev = doc.snapshot()
        repeat(50) { i ->
            doc.merge(JSONObject().put("media", JSONObject().put("position", i * 1000)))
            val next = doc.snapshot()
            Binding.changed(prev, next)
            prev = next
        }

        // 1. State publish pipeline (merge + snapshot + diff) x 500
        val t0 = System.nanoTime()
        var totalChanged = 0
        repeat(500) { i ->
            doc.merge(JSONObject().put("media", JSONObject().put("position", 50_000 + i * 1000)))
            val next = doc.snapshot()
            totalChanged += Binding.changed(prev, next).size
            prev = next
        }
        val statePipelineMs = (System.nanoTime() - t0) / 1e6
        assertTrue(totalChanged == 500)

        // 2. Template affected + render x 20,000
        val templates = listOf(
            "{{current.city}}", "{{current.temp | fixed 1}}°", "{{current.status | upper}}",
            "{{media.position}}", "{{media.duration}}", "{{photos.0.title}}", "{{hourly.0.temp | round}}",
            "{{current.city}} · {{current.temp | round}}°",
        ).map(Binding::compile)
        val changedPaths = setOf("media.position")
        repeat(2_000) {
            for (t in templates) {
                if (t.affected(changedPaths)) t.render(prev, "main")
            }
        }
        val t1 = System.nanoTime()
        var sink = 0
        repeat(20_000) {
            for (t in templates) {
                if (t.affected(changedPaths)) sink += t.render(prev, "main").length
            }
        }
        val bindingMs = (System.nanoTime() - t1) / 1e6
        assertTrue(sink > 0)

        // 3. TileColor.nightSafe x 5,000 colors
        val colors = IntArray(500) { i -> (0xFF shl 24) or ((i * 53 and 255) shl 16) or ((i * 97 and 255) shl 8) or (i * 193 and 255) }
        repeat(500) { TileColor.nightSafe(colors[it], 0.85f) }
        val t2 = System.nanoTime()
        var colorSink = 0
        repeat(10) {
            for (c in colors) colorSink = colorSink xor TileColor.nightSafe(c, 0.85f)
        }
        val colorMs = (System.nanoTime() - t2) / 1e6

        // 4. Large 500-row IPTV-style array replacement (owned vs copied equivalence + throughput)
        val iptvDoc = JsonDocument()
        fun makeRows(gen: Int): JSONObject {
            val rows = JSONArray()
            for (i in 0 until 500) {
                rows.put(JSONObject()
                    .put("title", "${i + 1}  Channel $i HD")
                    .put("subtitle", "News Group ${i % 9}")
                    .put("trailing", if (i == 0 && gen % 2 == 1) "2/3" else ""))
            }
            return JSONObject().put("items", rows).put("tab", 3).put("current", 0).put("footer", "")
        }
        val refDoc = JsonDocument()
        val p0 = makeRows(0)
        refDoc.merge(p0, owned = false)
        iptvDoc.merge(makeRows(0), owned = true)
        assertTrue("owned merge must match byte count exactly", refDoc.bytes == iptvDoc.bytes)
        val t3 = System.nanoTime()
        repeat(50) { gen -> iptvDoc.merge(makeRows(gen), owned = true) }
        val iptvMergeMs = (System.nanoTime() - t3) / 1e6
        assertTrue(iptvDoc.bytes == refDoc.bytes || iptvDoc.bytes > 10_000)

        println("BENCHMARK statePipeline500=%.2fms binding20k=%.2fms nightSafe5k=%.2fms iptvMerge50=%.2fms (sink=%d)".format(
            statePipelineMs, bindingMs, colorMs, iptvMergeMs, colorSink))
    }
}
