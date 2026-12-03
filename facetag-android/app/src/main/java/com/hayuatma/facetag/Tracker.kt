// FaceTag — pelacakan wajah antar-frame + voting label. dibuat oleh hayuatma
package com.hayuatma.facetag

import android.graphics.RectF

class Tracker {
    private class Vote(val name: String?, val sim: Float, val ok: Boolean)
    private class Track {
        var box = RectF()
        val hist = ArrayDeque<Vote>()
        var miss = 0
    }

    private var tracks = mutableListOf<Track>()

    @Synchronized fun reset() { tracks = mutableListOf() }

    @Synchronized fun update(faces: List<Face>, thr: Float) {
        val used = HashSet<Track>()
        for (f in faces) {
            var bt: Track? = null
            var bi = 0.3f
            for (t in tracks) {
                if (t in used) continue
                val i = FaceEngine.iou(t.box, f.box)
                if (i > bi) { bi = i; bt = t }
            }
            val tr = bt ?: Track().also { tracks.add(it) }
            used.add(tr)
            tr.box = RectF(f.box)
            tr.miss = 0
            if (f.small) continue
            tr.hist.addLast(Vote(f.name, f.sim, f.ok))
            if (tr.hist.size > HIST) tr.hist.removeFirst()
            val votes = HashMap<String, Float>()
            for (h in tr.hist) {
                val k = if (h.ok) h.name ?: "" else ""
                votes[k] = (votes[k] ?: 0f) + (if (h.ok) h.sim else thr)
            }
            val k = votes.maxByOrNull { it.value }?.key ?: ""
            val sims = tr.hist.filter { it.ok && it.name == k }.map { it.sim }
            f.label = k.ifEmpty { null }
            f.labelSim = if (sims.isNotEmpty()) sims.average().toFloat() else f.sim
        }
        tracks.removeAll { it !in used && ++it.miss >= 3 }
    }

    companion object { const val HIST = 7 }
}
