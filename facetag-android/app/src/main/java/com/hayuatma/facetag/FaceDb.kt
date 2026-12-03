// FaceTag — penyimpanan wajah (format JSON sama dengan versi web, v2). dibuat oleh hayuatma
package com.hayuatma.facetag

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class Person(val name: String, var thumb: String, val samples: MutableList<FloatArray>)

class FaceDb(ctx: Context) {
    private val file = File(ctx.filesDir, "facetag.json")
    val people = mutableListOf<Person>()
    @Volatile var gallery: List<Person> = emptyList()
        private set

    init {
        try { if (file.exists()) people.addAll(parse(file.readText())) } catch (_: Exception) { }
        snapshot()
    }

    private fun snapshot() {
        gallery = people.map { Person(it.name, it.thumb, it.samples.toMutableList()) }
    }

    fun save() {
        file.writeText(toJson())
        snapshot()
    }

    fun find(name: String) = people.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun addSample(name: String, emb: FloatArray, thumb: String): Person {
        val p = find(name) ?: Person(name, thumb, mutableListOf()).also { people.add(it) }
        p.samples.add(emb)
        save()
        return p
    }

    fun toJson(): String {
        val arr = JSONArray()
        for (p in people) {
            val sm = JSONArray()
            for (s in p.samples) {
                val a = JSONArray()
                for (x in s) a.put(Math.round(x * 1e5) / 1e5)
                sm.put(a)
            }
            arr.put(JSONObject().put("name", p.name).put("thumb", p.thumb).put("samples", sm))
        }
        return JSONObject().put("app", "facetag").put("v", 2).put("model", "w600k_mbf").put("people", arr).toString()
    }

    /** Merge people from an exported JSON (web or Android). Returns count, or -1 if old/incompatible. */
    fun importJson(text: String): Int {
        val o = JSONObject(text)
        if (o.optInt("v") != 2) return -1
        var n = 0
        for (q in parse(text)) {
            val p = find(q.name)
            if (p != null) p.samples.addAll(q.samples) else people.add(q)
            n++
        }
        save()
        return n
    }

    private fun parse(text: String): List<Person> {
        val out = mutableListOf<Person>()
        val arr = JSONObject(text).optJSONArray("people") ?: return out
        for (i in 0 until arr.length()) {
            val q = arr.getJSONObject(i)
            val name = q.optString("name").trim()
            val sm = q.optJSONArray("samples") ?: continue
            val samples = mutableListOf<FloatArray>()
            for (j in 0 until sm.length()) {
                val a = sm.getJSONArray(j)
                if (a.length() != 512) continue
                samples.add(FloatArray(512) { a.getDouble(it).toFloat() })
            }
            if (name.isNotEmpty() && samples.isNotEmpty()) out.add(Person(name, q.optString("thumb"), samples))
        }
        return out
    }

    companion object {
        /** Best match: score = 0.75*top1 + 0.25*top2 of sample cosine similarities. */
        fun match(gal: List<Person>, e: FloatArray): Pair<String?, Float> {
            var bestName: String? = null
            var best = -1f
            for (p in gal) {
                val sims = p.samples.map { s ->
                    var d = 0f
                    for (i in 0 until 512) d += s[i] * e[i]
                    d
                }.sortedDescending()
                val sim = if (sims.size > 1) sims[0] * 0.75f + sims[1] * 0.25f else sims[0]
                if (sim > best) { best = sim; bestName = p.name }
            }
            return Pair(bestName, best)
        }
    }
}
