package pe.agip.pianoaire

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var sampler: Sampler
    private lateinit var hands: Hands
    private lateinit var overlay: Overlay
    private lateinit var preview: PreviewView
    private lateinit var menu: LinearLayout
    private lateinit var msg: TextView
    private val camExec: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var landmarker: HandLandmarker? = null
    private var provider: ProcessCameraProvider? = null
    private val prefs by lazy { getSharedPreferences("aire", MODE_PRIVATE) }

    private val nom = arrayOf("Do", "Do#", "Re", "Re#", "Mi", "Fa", "Fa#", "Sol", "Sol#", "La", "La#", "Si")
    private val timbres = listOf(0 to "Piano", 30 to "Guitarra distorsión", 4 to "Piano eléctrico", 16 to "Órgano", 80 to "Sintetizador")
    private var timbre = 0
    private var front = true
    private var gpu = true
    private var detMs = 0.0
    private var fpsN = 0
    private var fpsT = 0L
    private var fps = 0
    private var nHands = 0
    private var gpuEmpty = 0

    private val askCam = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else msg.text = "Sin permiso de cámara no puedo ver tus manos. Dale permiso en Ajustes > Apps > Piano en el aire."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        timbre = prefs.getInt("timbre", 0).coerceIn(0, timbres.size - 1)
        front = prefs.getBoolean("front", true)
        gpu = prefs.getBoolean("gpu", true)

        sampler = Sampler(this)
        sampler.load(timbres[timbre].first)
        hands = Hands(sampler)
        hands.ton = prefs.getInt("ton", 0)
        hands.base = prefs.getInt("base", 60)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        overlay = Overlay(this, hands)
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        msg = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; setPadding(40, 30, 40, 30)
            background = GradientDrawable().apply { setColor(Color.argb(235, 15, 18, 40)); cornerRadius = 30f }
            text = "Piano en el aire (app)\n\nPon el celular en horizontal frente a ti.\nMano izquierda, del meñique al pulgar: Do Re Mi Fa Sol.\nMano derecha, del pulgar al meñique: La Si Do Re Mi.\nDobla un dedo para que suene. Sube la mano y sus notas suben por la escala.\n\nToca ☰ para cambiar timbre, tónica, octava o cámara."
        }
        root.addView(msg, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { leftMargin = 60; rightMargin = 60 })
        msg.setOnClickListener { msg.visibility = View.GONE }

        menu = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(8, 8, 8, 8); setBackgroundColor(Color.argb(230, 23, 27, 51)); visibility = View.GONE }
        val scroll = HorizontalScrollView(this).apply { addView(menu) }
        root.addView(scroll, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { rightMargin = 150 })
        buildMenu()

        val bMenu = Button(this).apply {
            text = "☰"; textSize = 20f; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(200, 23, 27, 51)); setStroke(2, Color.argb(80, 255, 255, 255)) }
            setOnClickListener { val show = menu.visibility != View.VISIBLE; menu.visibility = if (show) View.VISIBLE else View.GONE; text = if (show) "✕" else "☰" }
        }
        root.addView(bMenu, FrameLayout.LayoutParams(130, 130, Gravity.TOP or Gravity.END).apply { topMargin = 16; rightMargin = 16 })
        setContentView(root)

        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCam.launch(Manifest.permission.CAMERA)
    }

    private fun btn(label: String, onClick: (Button) -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(Color.WHITE); textSize = 14f
        background = GradientDrawable().apply { setColor(Color.rgb(38, 45, 82)); cornerRadius = 18f; setStroke(2, Color.rgb(58, 66, 112)) }
        setPadding(28, 10, 28, 10)
        setOnClickListener { onClick(this) }
        menu.addView(this, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = 10 })
    }

    private fun octName() = "Do" + (hands.base / 12 - 1)

    private fun buildMenu() {
        btn("🎸 " + timbres[timbre].second) { b ->
            timbre = (timbre + 1) % timbres.size; prefs.edit().putInt("timbre", timbre).apply()
            hands.releaseAll(); sampler.load(timbres[timbre].first); b.text = "🎸 " + timbres[timbre].second
        }
        btn("Tónica: " + nom[hands.ton]) { b ->
            hands.ton = (hands.ton + 1) % 12; prefs.edit().putInt("ton", hands.ton).apply(); hands.releaseAll(); b.text = "Tónica: " + nom[hands.ton]
        }
        var oct: Button? = null
        btn("Oct −") { hands.base = maxOf(36, hands.base - 12); prefs.edit().putInt("base", hands.base).apply(); hands.releaseAll(); oct?.text = octName() }
        oct = btn(octName()) {}
        btn("Oct +") { hands.base = minOf(84, hands.base + 12); prefs.edit().putInt("base", hands.base).apply(); hands.releaseAll(); oct?.text = octName() }
        btn("🔄 Cámara") { front = !front; prefs.edit().putBoolean("front", front).apply(); hands.releaseAll(); bindCamera() }
        btn(if (gpu) "⚙ GPU" else "⚙ CPU") { b ->
            gpu = !gpu; prefs.edit().putBoolean("gpu", gpu).apply(); b.text = if (gpu) "⚙ GPU" else "⚙ CPU"; camExec.execute { makeLandmarker() }
        }
    }

    private fun makeLandmarker() {
        landmarker?.close(); landmarker = null
        fun build(d: Delegate): HandLandmarker {
            val base = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(d).build()
            val opts = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base).setRunningMode(RunningMode.LIVE_STREAM).setNumHands(2)
                .setMinHandDetectionConfidence(0.35f).setMinHandPresenceConfidence(0.35f).setMinTrackingConfidence(0.35f)
                .setResultListener { r: HandLandmarkerResult, _ -> onResult(r) }
                .setErrorListener { e -> runOnUiThread { overlay.hud = "error: " + e.message } }
                .build()
            return HandLandmarker.createFromOptions(this, opts)
        }
        gpuEmpty = 0
        landmarker = try { if (gpu) build(Delegate.GPU) else build(Delegate.CPU) } catch (e: Exception) {
            gpu = false; runOnUiThread { overlay.hud = "GPU no disponible: uso CPU" }; build(Delegate.CPU)
        }
    }

    private fun startCamera() {
        sampler.start()
        camExec.execute { makeLandmarker() }
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ provider = f.get(); bindCamera() }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val p = provider ?: return
        p.unbindAll()
        val sel = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val res = ResolutionSelector.Builder().setResolutionStrategy(
            ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        val pv = Preview.Builder().setResolutionSelector(res).build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val an = ImageAnalysis.Builder().setResolutionSelector(res)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
        an.setAnalyzer(camExec) { proxy ->
            try {
                val lmk = landmarker
                if (lmk != null) {
                    val bmp = proxy.toBitmap()
                    val rot = proxy.imageInfo.rotationDegrees
                    val up = if (rot != 0) Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, false) else bmp
                    overlay.imgW = up.width.toFloat(); overlay.imgH = up.height.toFloat()
                    lmk.detectAsync(BitmapImageBuilder(up).build(), SystemClock.uptimeMillis())
                }
            } catch (_: Exception) {
            } finally { proxy.close() }
        }
        try { p.bindToLifecycle(this, sel, pv, an) } catch (e: Exception) { overlay.hud = "No pude abrir la cámara: " + e.message }
    }

    private fun onResult(r: HandLandmarkerResult) {
        val now = SystemClock.uptimeMillis()
        val d = (now - r.timestampMs()).toDouble()
        detMs = if (detMs == 0.0) d else detMs * 0.8 + d * 0.2
        val mir = front
        val hs = r.landmarks().map { lm -> lm.map { P(if (mir) 1f - it.x() else it.x(), it.y()) } }
        nHands = hs.size
        hands.process(hs)
        fpsN++
        if (now - fpsT > 1000) {
            fps = fpsN; fpsN = 0; fpsT = now
            overlay.hud = "$fps cuadros/s · $nHands " + (if (nHands == 1) "mano" else "manos") + " · " + (if (gpu) "GPU" else "CPU") +
                " · detección ${detMs.toInt()} ms · audio ${sampler.latencyMs} ms"
        }
        runOnUiThread { overlay.invalidate(); if (hs.isNotEmpty() && msg.visibility == View.VISIBLE) msg.visibility = View.GONE }
    }

    override fun onPause() { super.onPause(); hands.releaseAll() }
    override fun onDestroy() {
        super.onDestroy()
        sampler.stop()
        camExec.execute { landmarker?.close() }
        camExec.shutdown()
    }
}
