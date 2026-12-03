// FaceTag Android — deteksi wajah + tag nama di viewfinder, multithread native. dibuat oleh hayuatma
package com.hayuatma.facetag

import android.Manifest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var stat: TextView
    private lateinit var prefs: SharedPreferences
    private lateinit var db: FaceDb
    private val exec: ExecutorService = Executors.newSingleThreadExecutor()
    private val tracker = Tracker()
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile private var engine: FaceEngine? = null
    @Volatile private var paused = false
    @Volatile private var lastFrame: Bitmap? = null
    @Volatile private var front = false

    private var frames = 0
    private var fpsT = SystemClock.elapsedRealtime()
    private var detSum = 0L
    private var recSum = 0L
    private var lastCount = 0

    private val thr: Float get() = prefs.getInt("thr", 40) / 100f
    private val detSize: Int get() = SIZES[prefs.getInt("sz", 0).coerceIn(0, 2)]
    private val threads: Int get() = prefs.getInt("threads", min(4, Runtime.getRuntime().availableProcessors()))
    private val useXnn: Boolean get() = prefs.getBoolean("xnn", false)
    private val showSim: Boolean get() = prefs.getBoolean("showSim", false)

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else stat.text = "Izin kamera ditolak. Buka Pengaturan aplikasi untuk mengizinkan."
    }
    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val b = decode(uri)
            if (b == null) toast("Foto tidak bisa dibuka") else { paused = true; enroll(b) }
        }
    }
    private val exportDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) try {
            contentResolver.openOutputStream(uri)?.use { it.write(db.toJson().toByteArray()) }
            toast("Data wajah diekspor")
        } catch (e: Exception) { toast("Gagal ekspor: ${e.message}") }
    }
    private val importDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            val n = db.importJson(text)
            tracker.reset()
            toast(if (n < 0) "File versi lama (model berbeda) — perlu daftar ulang" else "$n orang diimpor")
        } catch (e: Exception) { toast("File tidak valid") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        stat = findViewById(R.id.stat)
        prefs = getSharedPreferences("facetag", MODE_PRIVATE)
        db = FaceDb(this)

        findViewById<Button>(R.id.btnEnroll).setOnClickListener {
            val b = lastFrame
            if (b == null || engine == null) toast("Kamera/model belum siap") else { paused = true; enroll(b) }
        }
        findViewById<Button>(R.id.btnFlip).setOnClickListener { front = !front; bindCamera() }
        findViewById<Button>(R.id.btnPhoto).setOnClickListener { pickPhoto.launch("image/*") }
        findViewById<Button>(R.id.btnPeople).setOnClickListener { showPeople() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettings() }

        loadEngine()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else camPerm.launch(Manifest.permission.CAMERA)
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.execute { engine?.close(); engine = null }
        exec.shutdown()
    }

    private fun toast(m: String) = runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }

    // ---------------- engine ----------------
    private fun loadEngine() {
        stat.text = "Memuat model SCRFD + ArcFace…"
        val t = threads; val x = useXnn
        exec.execute {
            try {
                engine?.close()
                engine = null
                val e = FaceEngine(this, t, x)
                engine = e
                runOnUiThread { stat.text = "Model siap · ${e.info}" }
            } catch (ex: Throwable) {
                Log.e(TAG, "engine", ex)
                runOnUiThread { stat.text = "Gagal memuat model: ${ex.message}" }
            }
        }
    }

    // ---------------- camera ----------------
    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ cameraProvider = f.get(); bindCamera() }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val cp = cameraProvider ?: return
        val previewSel = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build()
        val analysisSel = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
            .build()
        val preview = Preview.Builder().setResolutionSelector(previewSel).build()
        preview.setSurfaceProvider(previewView.surfaceProvider)
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(analysisSel)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis.setAnalyzer(exec) { analyze(it) }
        val sel = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            cp.unbindAll()
            cp.bindToLifecycle(this, sel, preview, analysis)
        } catch (e: Exception) {
            toast("Kamera gagal: ${e.message}")
        }
        tracker.reset()
        overlay.clear()
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun analyze(proxy: ImageProxy) {
        try {
            val eng = engine
            if (paused || eng == null) return
            val bmp = rotate(proxy.toBitmap(), proxy.imageInfo.rotationDegrees)
            lastFrame = bmp
            val t0 = SystemClock.elapsedRealtime()
            val faces = eng.detect(bmp, detSize, 0.5f)
            val t1 = SystemClock.elapsedRealtime()
            val gal = db.gallery
            val th = thr
            for (f in faces) {
                if (f.box.width() < MIN_REC) { f.small = true; continue }
                val e = eng.embed(bmp, f.kps)
                val m = FaceDb.match(gal, e)
                f.name = m.first; f.sim = m.second; f.ok = m.first != null && m.second >= th
            }
            val t2 = SystemClock.elapsedRealtime()
            tracker.update(faces, th)
            if (!paused) overlay.update(faces, bmp.width, bmp.height, front, showSim)
            frames++; detSum += t1 - t0; recSum += t2 - t1; lastCount = faces.size
            val now = SystemClock.elapsedRealtime()
            if (now - fpsT >= 1000) {
                val fps = frames * 1000f / (now - fpsT)
                val txt = "%.1f fps · %d wajah · %d orang · deteksi %d ms · kenali %d ms · %s"
                    .format(fps, lastCount, db.gallery.size, detSum / frames, recSum / frames, eng.info)
                runOnUiThread { stat.text = txt }
                frames = 0; detSum = 0; recSum = 0; fpsT = now
            }
        } catch (e: Throwable) {
            Log.e(TAG, "analyze", e)
        } finally {
            proxy.close()
        }
    }

    // ---------------- enroll ----------------
    private fun enroll(src: Bitmap) {
        exec.execute {
            try {
                val eng = engine ?: run { toast("Model belum siap"); paused = false; return@execute }
                val faces = eng.detect(src, 640, 0.5f)
                if (faces.isEmpty()) { toast("Tidak ada wajah terdeteksi"); paused = false; return@execute }
                val f = faces.maxByOrNull { it.box.width() }!!
                val w = f.box.width()
                if (w < MIN_ENROLL) { toast("Wajah terlalu kecil (${w.toInt()} px). Dekatkan kamera."); paused = false; return@execute }
                val e = eng.embed(src, f.kps)
                val blur = eng.blurScore()
                val thumb = makeThumb(src, f.box)
                val m = FaceDb.match(db.gallery, e)
                runOnUiThread { showEnrollDialog(e, thumb, f.score, blur, m) }
            } catch (ex: Throwable) {
                Log.e(TAG, "enroll", ex); toast("Gagal: ${ex.message}"); paused = false
            }
        }
    }

    private fun showEnrollDialog(emb: FloatArray, thumb: Bitmap, score: Float, blur: Float, m: Pair<String?, Float>) {
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0) }
        box.addView(ImageView(this).apply { setImageBitmap(thumb); adjustViewBounds = true },
            LinearLayout.LayoutParams((140 * dp).toInt(), (140 * dp).toInt()).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val known = m.first != null && m.second >= thr
        val name = AutoCompleteTextView(this).apply {
            hint = "Nama (mis. Budi – Operator)"
            threshold = 1
            setSingleLine()
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, db.people.map { it.name }))
            if (known) setText(m.first)
        }
        box.addView(name)
        var warn = ""
        if (score < 0.7f) warn += "⚠️ Wajah kurang jelas/miring. "
        if (blur < 60f) warn += "⚠️ Gambar agak buram. "
        if (known) warn += "Mirip ${m.first} (%.2f).".format(m.second)
        if (warn.isNotEmpty()) box.addView(TextView(this).apply { text = warn; setTextColor(Color.rgb(255, 160, 0)) })
        box.addView(TextView(this).apply {
            text = "Nama yang sudah ada akan ditambah sampelnya. Daftarkan 3–5 sampel per orang (sudut & cahaya berbeda)."
            textSize = 12f
        })
        AlertDialog.Builder(this)
            .setTitle("Daftarkan wajah")
            .setView(box)
            .setPositiveButton("Simpan") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isEmpty()) toast("Nama kosong, tidak disimpan")
                else {
                    val p = db.addSample(n, emb, toDataUrl(thumb))
                    tracker.reset()
                    toast("${p.name}: ${p.samples.size} sampel tersimpan")
                }
            }
            .setNegativeButton("Batal", null)
            .setOnDismissListener { paused = false }
            .show()
    }

    private fun makeThumb(b: Bitmap, box: RectF): Bitmap {
        val s = max(box.width(), box.height()) * 1.4f
        val out = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        val m = Matrix()
        m.setTranslate(-(box.centerX() - s / 2), -(box.centerY() - s / 2))
        m.postScale(160f / s, 160f / s)
        c.drawBitmap(b, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun toDataUrl(b: Bitmap): String {
        val bos = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    private fun decode(uri: Uri): Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val mx = max(info.size.width, info.size.height)
                if (mx > 1600) {
                    val s = 1600f / mx
                    d.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
                }
            }
        } else {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }
    } catch (e: Exception) { null }

    // ---------------- people ----------------
    private fun showPeople() {
        val b = AlertDialog.Builder(this).setTitle("Orang terdaftar")
        if (db.people.isEmpty()) b.setMessage("Belum ada. Tekan “+ Daftar wajah”.")
        else b.setItems(db.people.map { "${it.name}  ·  ${it.samples.size} sampel" }.toTypedArray()) { _, i -> personMenu(i) }
        b.setNeutralButton("Ekspor") { _, _ -> exportDoc.launch("facetag-android.json") }
            .setPositiveButton("Impor") { _, _ -> importDoc.launch(arrayOf("application/json", "text/plain", "*/*")) }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun personMenu(i: Int) {
        val p = db.people[i]
        AlertDialog.Builder(this).setTitle(p.name)
            .setItems(arrayOf("Hapus sampel terakhir", "Hapus orang ini")) { _, w ->
                if (w == 0) { p.samples.removeAt(p.samples.size - 1); if (p.samples.isEmpty()) db.people.removeAt(i) }
                else db.people.removeAt(i)
                db.save(); tracker.reset(); showPeople()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // ---------------- settings ----------------
    private fun showSettings() {
        val dp = resources.displayMetrics.density
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (8 * dp).toInt()) }
        val cores = Runtime.getRuntime().availableProcessors()

        val thrLbl = TextView(this)
        val thrBar = SeekBar(this).apply { max = 40; progress = prefs.getInt("thr", 40) - 25 }
        fun thrTxt() { thrLbl.text = "Ambang kemiripan: %.2f (besar = lebih ketat)".format((thrBar.progress + 25) / 100f) }
        thrTxt()
        thrBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) = thrTxt()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        col.addView(thrLbl); col.addView(thrBar)

        col.addView(TextView(this).apply { text = "Ukuran input detektor (besar = wajah jauh terdeteksi, lebih lambat)" })
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        SIZES.forEachIndexed { i, s -> rg.addView(RadioButton(this).apply { id = View.generateViewId(); text = "$s"; tag = i; isChecked = prefs.getInt("sz", 0) == i }) }
        col.addView(rg)

        val thLbl = TextView(this)
        val maxT = max(0, cores - 1)
        val curT = (threads - 1).coerceIn(0, maxT)
        val thBar = SeekBar(this).apply { max = maxT; progress = curT }
        fun thTxt() { thLbl.text = "Thread CPU: ${thBar.progress + 1} (inti tersedia: $cores)" }
        thTxt()
        thBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) = thTxt()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        col.addView(thLbl); col.addView(thBar)

        val xnn = CheckBox(this).apply { text = "Pakai akselerator XNNPACK (eksperimen)"; isChecked = useXnn }
        val sim = CheckBox(this).apply { text = "Tampilkan nilai kemiripan"; isChecked = showSim }
        col.addView(xnn); col.addView(sim)
        col.addView(TextView(this).apply {
            text = "Mesin aktif: ${engine?.info ?: "-"}\nModel: SCRFD + ArcFace MobileFaceNet 512-D (InsightFace, lisensi riset non-komersial). Semua proses di HP.\n\ndibuat oleh hayuatma"
            textSize = 12f
            setPadding(0, (10 * dp).toInt(), 0, 0)
        })

        AlertDialog.Builder(this).setTitle("Pengaturan")
            .setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("Simpan") { _, _ ->
                val oldT = threads; val oldX = useXnn
                val szIdx = (rg.findViewById<RadioButton>(rg.checkedRadioButtonId)?.tag as? Int) ?: 0
                prefs.edit()
                    .putInt("thr", thrBar.progress + 25)
                    .putInt("sz", szIdx)
                    .putInt("threads", thBar.progress + 1)
                    .putBoolean("xnn", xnn.isChecked)
                    .putBoolean("showSim", sim.isChecked)
                    .apply()
                tracker.reset()
                if (oldT != thBar.progress + 1 || oldX != xnn.isChecked) loadEngine()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    companion object {
        private const val TAG = "FaceTag"
        val SIZES = intArrayOf(320, 480, 640)
        const val MIN_REC = 40f
        const val MIN_ENROLL = 80f
    }
}
