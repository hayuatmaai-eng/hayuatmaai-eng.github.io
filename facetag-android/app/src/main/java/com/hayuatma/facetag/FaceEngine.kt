// FaceTag — SCRFD (det_500m) + ArcFace MobileFaceNet 512-D via ONNX Runtime. dibuat oleh hayuatma
package com.hayuatma.facetag

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class Face(val box: RectF, val kps: Array<PointF>, val score: Float) {
    var name: String? = null
    var sim = 0f
    var ok = false
    var small = false
    var label: String? = null
    var labelSim = 0f
}

class FaceEngine(ctx: Context, val threads: Int, xnnpack: Boolean) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val det: OrtSession
    private val rec: OrtSession
    val info: String
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var lb: Bitmap? = null
    private val alignBmp = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
    private val alignPx = IntArray(112 * 112)

    init {
        val detBytes = ctx.assets.open("det_500m.onnx").use { it.readBytes() }
        val recBytes = ctx.assets.open("w600k_mbf.onnx").use { it.readBytes() }
        var fallback = false
        val pair = try {
            Pair(env.createSession(detBytes, opts(xnnpack)), env.createSession(recBytes, opts(xnnpack)))
        } catch (e: Exception) {
            if (!xnnpack) throw e
            fallback = true
            Pair(env.createSession(detBytes, opts(false)), env.createSession(recBytes, opts(false)))
        }
        det = pair.first
        rec = pair.second
        info = when {
            fallback -> "CPU $threads thread (XNNPACK gagal)"
            xnnpack -> "XNNPACK $threads thread"
            else -> "CPU $threads thread"
        }
    }

    private fun opts(useXnn: Boolean) = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        if (useXnn) {
            setIntraOpNumThreads(1)
            addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
        } else {
            setIntraOpNumThreads(threads)
        }
    }

    /** Detect faces. Returns boxes & 5 keypoints in source-bitmap pixels. */
    fun detect(src: Bitmap, size: Int, thr: Float): List<Face> {
        val sc = min(size.toFloat() / src.width, size.toFloat() / src.height)
        val bmp = lb?.takeIf { it.width == size }
            ?: Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { lb = it }
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        c.drawBitmap(src, Matrix().apply { setScale(sc, sc) }, paint)
        val n = size * size
        val px = IntArray(n)
        bmp.getPixels(px, 0, size, 0, 0, size, size)
        val f = FloatArray(3 * n)
        for (i in 0 until n) {
            val p = px[i]
            f[i] = ((p shr 16 and 0xFF) - 127.5f) / 128f
            f[i + n] = ((p shr 8 and 0xFF) - 127.5f) / 128f
            f[i + 2 * n] = ((p and 0xFF) - 127.5f) / 128f
        }
        val cand = ArrayList<Face>()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(f), longArrayOf(1, 3, size.toLong(), size.toLong())).use { t ->
            det.run(mapOf(det.inputNames.first() to t)).use { res ->
                val o = Array(9) { (res.get(it) as OnnxTensor).floatBuffer }
                val strides = intArrayOf(8, 16, 32)
                for (si in 0..2) {
                    val st = strides[si]
                    val g = size / st
                    val scs = o[si]
                    val bb = o[si + 3]
                    val kp = o[si + 6]
                    for (a in 0 until scs.limit()) {
                        val s = scs.get(a)
                        if (s < thr) continue
                        val cell = a shr 1
                        val cx = (cell % g) * st.toFloat()
                        val cy = (cell / g) * st.toFloat()
                        val box = RectF(
                            (cx - bb.get(a * 4) * st) / sc, (cy - bb.get(a * 4 + 1) * st) / sc,
                            (cx + bb.get(a * 4 + 2) * st) / sc, (cy + bb.get(a * 4 + 3) * st) / sc
                        )
                        val k = Array(5) { j ->
                            PointF((cx + kp.get(a * 10 + j * 2) * st) / sc, (cy + kp.get(a * 10 + j * 2 + 1) * st) / sc)
                        }
                        cand.add(Face(box, k, s))
                    }
                }
            }
        }
        cand.sortByDescending { it.score }
        val keep = ArrayList<Face>()
        for (cf in cand) {
            if (keep.none { iou(it.box, cf.box) > 0.4f }) {
                keep.add(cf)
                if (keep.size >= 8) break
            }
        }
        return keep
    }

    /** Align face to ArcFace 112x112 template and return L2-normalised 512-D embedding. */
    fun embed(src: Bitmap, kps: Array<PointF>): FloatArray {
        val t = simT(kps)
        val m = Matrix()
        m.setValues(floatArrayOf(t[0], -t[1], t[2], t[1], t[0], t[3], 0f, 0f, 1f))
        val c = Canvas(alignBmp)
        c.drawColor(Color.BLACK)
        c.drawBitmap(src, m, paint)
        alignBmp.getPixels(alignPx, 0, 112, 0, 0, 112, 112)
        val n = 112 * 112
        val f = FloatArray(3 * n)
        for (i in 0 until n) {
            val p = alignPx[i]
            f[i] = ((p shr 16 and 0xFF) - 127.5f) / 127.5f
            f[i + n] = ((p shr 8 and 0xFF) - 127.5f) / 127.5f
            f[i + 2 * n] = ((p and 0xFF) - 127.5f) / 127.5f
        }
        val e = OnnxTensor.createTensor(env, FloatBuffer.wrap(f), longArrayOf(1, 3, 112, 112)).use { ti ->
            rec.run(mapOf(rec.inputNames.first() to ti)).use { res ->
                val fb = (res.get(0) as OnnxTensor).floatBuffer
                FloatArray(fb.limit()) { fb.get(it) }
            }
        }
        var s = 0f
        for (x in e) s += x * x
        s = max(sqrt(s), 1e-6f)
        for (i in e.indices) e[i] /= s
        return e
    }

    /** Sharpness of the last aligned face (variance of Laplacian). */
    fun blurScore(): Float {
        val g = FloatArray(112 * 112) {
            val p = alignPx[it]
            (p shr 16 and 0xFF) * 0.299f + (p shr 8 and 0xFF) * 0.587f + (p and 0xFF) * 0.114f
        }
        var s = 0.0
        var s2 = 0.0
        var n = 0
        for (y in 1 until 111) for (x in 1 until 111) {
            val i = y * 112 + x
            val l = (g[i - 1] + g[i + 1] + g[i - 112] + g[i + 112] - 4 * g[i]).toDouble()
            s += l; s2 += l * l; n++
        }
        val mean = s / n
        return (s2 / n - mean * mean).toFloat()
    }

    override fun close() {
        det.close()
        rec.close()
    }

    companion object {
        private val ARC = arrayOf(
            floatArrayOf(38.2946f, 51.6963f), floatArrayOf(73.5318f, 51.5014f), floatArrayOf(56.0252f, 71.7366f),
            floatArrayOf(41.5493f, 92.3655f), floatArrayOf(70.7299f, 92.2041f)
        )

        fun iou(a: RectF, b: RectF): Float {
            val x1 = max(a.left, b.left); val y1 = max(a.top, b.top)
            val x2 = min(a.right, b.right); val y2 = min(a.bottom, b.bottom)
            val i = max(0f, x2 - x1) * max(0f, y2 - y1)
            return i / (a.width() * a.height() + b.width() * b.height() - i + 1e-6f)
        }

        /** Least-squares similarity transform: u = a x - b y + tx, v = b x + a y + ty. */
        fun simT(src: Array<PointF>): FloatArray {
            var mx = 0f; var my = 0f; var mu = 0f; var mv = 0f
            for (i in 0 until 5) { mx += src[i].x; my += src[i].y; mu += ARC[i][0]; mv += ARC[i][1] }
            mx /= 5; my /= 5; mu /= 5; mv /= 5
            var na = 0f; var nb = 0f; var d = 0f
            for (i in 0 until 5) {
                val x = src[i].x - mx; val y = src[i].y - my
                val u = ARC[i][0] - mu; val w = ARC[i][1] - mv
                na += x * u + y * w; nb += x * w - y * u; d += x * x + y * y
            }
            val a = na / d; val b = nb / d
            return floatArrayOf(a, b, mu - (a * mx - b * my), mv - (b * mx + a * my))
        }
    }
}
