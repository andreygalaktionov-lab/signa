package uz.signa.tsd.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import uz.signa.tsd.R
import uz.signa.tsd.camera.CodeAccumulator
import uz.signa.tsd.camera.MlKitEngine
import uz.signa.tsd.camera.OverlayView
import uz.signa.tsd.camera.PreviewMapper
import uz.signa.tsd.domain.CodeInput
import uz.signa.tsd.scan.Gs
import uz.signa.tsd.scan.ScanCode
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Макет 5: камера — главным образом для смартфонов (на ТСД основной — аппаратный сканер). ML Kit 17.3.0 (bundled).
 * «Группа»: коды DataMatrix копятся по кадрам (CodeAccumulator), принимаются только прошедшие фильтр (зелёные рамки;
 * янтарные — прочитаны, но не код товара); «Принять N кодов» возвращает их экрану — он проводит их тем же путём
 * (фильтр → запись одной транзакцией → экран). «Один»: первый код сразу возвращается (и отклонённый — чтобы экран
 * объяснил причину, например QR со ссылкой).
 * Потоки: распознавание и состояние сессии — поток «cam-analyze»; экран получает снимки через runOnUiThread.
 */
class CameraActivity : BaseActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var counter: TextView
    private lateinit var hint: TextView
    private lateinit var progress: ProgressBar
    private lateinit var recent: TextView
    private lateinit var accept: Button
    private lateinit var noPermission: View
    private lateinit var feedback: Feedback

    private val analysis: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "cam-analyze") }
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var torchOn = false
    private var group = true
    private var target = 0
    private var lastTickMs = 0L
    private var done = false

    /** Окно видоискателя [l, t, r, b, w, h] — пишет главный поток, читает поток анализа. */
    @Volatile private var roiView: FloatArray? = null
    @Volatile private var groupMode = true

    // --- только поток анализа
    private var engine: MlKitEngine? = null
    private var acc = CodeAccumulator(null)
    private val formats = HashMap<String, String>()
    private val roiRect = android.graphics.Rect()
    private var startNs = SystemClock.elapsedRealtimeNanos()
    private var singleDone = false

    // --- главный поток: принятые коды по порядку
    private var accepted: List<Pair<String, String>> = emptyList()

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else noPermission.visibility = View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_camera)
        applyInsets(findViewById(R.id.root), null, lightStatusBar = false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        feedback = Feedback(this)
        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        counter = findViewById(R.id.counter)
        hint = findViewById(R.id.hint)
        progress = findViewById(R.id.progress)
        recent = findViewById(R.id.recent)
        accept = findViewById(R.id.accept)
        noPermission = findViewById(R.id.no_permission)
        group = intent.getBooleanExtra(EXTRA_GROUP, true)
        target = intent.getIntExtra(EXTRA_TARGET, 0).coerceAtLeast(0)
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        overlay.onWindowChanged = { r, w, h -> roiView = floatArrayOf(r.left, r.top, r.right, r.bottom, w.toFloat(), h.toFloat()) }
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.mode_single).setOnClickListener { setMode(false) }
        findViewById<View>(R.id.mode_group).setOnClickListener { setMode(true) }
        findViewById<ImageView>(R.id.torch).setOnClickListener { toggleTorch() }
        findViewById<View>(R.id.reset).setOnClickListener { reset() }
        accept.setOnClickListener { returnCodes(accepted) }
        findViewById<View>(R.id.grant).setOnClickListener { permission.launch(Manifest.permission.CAMERA) }
        setupTapFocus()
        setMode(group)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    override fun onStart() {
        super.onStart()
        if (provider != null) previewView.post { bind() }
    }

    override fun onStop() {
        provider?.unbindAll()
        camera = null
        torchOn = false
        super.onStop()
    }

    override fun onDestroy() {
        analysis.execute { try { engine?.close() } catch (_: Exception) {} ; engine = null }
        analysis.shutdown()
        if (::feedback.isInitialized) feedback.release()
        super.onDestroy()
    }

    /** Аппаратный сканер на экране камеры не используется. */
    override fun onScan(code: ScanCode) {}

    private fun setMode(g: Boolean) {
        group = g
        groupMode = g
        overlay.group = g
        val single = findViewById<TextView>(R.id.mode_single)
        val grp = findViewById<TextView>(R.id.mode_group)
        for ((v, on) in listOf(single to !g, grp to g)) {
            v.setBackgroundResource(if (on) R.drawable.seg_on_dark else 0)
            v.setTextColor(getColor(if (on) R.color.navy else R.color.white))
        }
        findViewById<View>(R.id.reset).visibility = if (g) View.VISIBLE else View.GONE
        accept.visibility = if (g) View.VISIBLE else View.GONE
        progress.visibility = if (g && target > 0) View.VISIBLE else View.GONE
        hint.setText(if (g) R.string.cam_hint_group else R.string.cam_hint_single)
        reset()
    }

    private fun reset() {
        accepted = emptyList()
        done = false
        overlay.clear()
        render()
        analysis.execute {
            acc = CodeAccumulator(target.takeIf { it > 0 })
            formats.clear()
            startNs = SystemClock.elapsedRealtimeNanos()
            singleDone = false
        }
    }

    private fun render() {
        val n = accepted.size
        counter.text = if (target > 0 && group) getString(R.string.cam_progress_fmt, n, target) else n.toString()
        counter.visibility = if (group) View.VISIBLE else View.GONE
        progress.progress = if (target > 0) (n * 1000 / target).coerceAtMost(1000) else 0
        accept.text = getString(R.string.cam_accept_fmt, n)
        accept.isEnabled = n > 0
        accept.alpha = if (n > 0) 1f else 0.5f
        recent.text = accepted.takeLast(4).reversed().joinToString("\n") { shortCode(it.first, 40) }
        recent.visibility = if (group && n > 0) View.VISIBLE else View.GONE
    }

    private fun toggleTorch() {
        val c = camera ?: return
        if (!c.cameraInfo.hasFlashUnit()) return
        torchOn = !torchOn
        c.cameraControl.enableTorch(torchOn)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapFocus() {
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val c = camera ?: return false
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                c.cameraControl.startFocusAndMetering(
                    FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                        .setAutoCancelDuration(3, TimeUnit.SECONDS).build(),
                )
                return true
            }
        })
        overlay.setOnTouchListener { _, e -> tap.onTouchEvent(e); true }
    }

    private fun startCamera() {
        noPermission.visibility = View.GONE
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            provider = try { f.get() } catch (e: Exception) {
                Log.e(TAG, "camera provider", e)
                showMessage(getString(R.string.cam_no_camera))
                return@addListener
            }
            previewView.post { bind() }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun showMessage(text: String) {
        noPermission.visibility = View.VISIBLE
        findViewById<TextView>(R.id.cam_message).text = text
        findViewById<View>(R.id.grant).visibility = View.GONE
    }

    private fun bind() {
        val p = provider ?: return
        if (isFinishing || isDestroyed) return
        val viewPort = previewView.viewPort ?: run { previewView.post { bind() }; return }
        val selector = try {
            when {
                p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                else -> null
            }
        } catch (e: Exception) { null }
        if (selector == null) { showMessage(getString(R.string.cam_no_camera)); return }
        // Слабое устройство (low-RAM или мало памяти на приложение) — 1280×720, иначе 1920×1080 (замеры пробника).
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val size = if (am.isLowRamDevice || am.memoryClass < 128) Size(1280, 720) else Size(1920, 1080)
        val sel = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()
        val preview = Preview.Builder().setResolutionSelector(sel).build()
        preview.setSurfaceProvider(previewView.surfaceProvider)
        val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(sel)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
        imageAnalysis.setAnalyzer(analysis) { analyze(it) }
        val useCases = UseCaseGroup.Builder().setViewPort(viewPort).addUseCase(preview).addUseCase(imageAnalysis).build()
        p.unbindAll()
        camera = try {
            p.bindToLifecycle(this, selector, useCases)
        } catch (e: Exception) {
            Log.e(TAG, "bind", e)
            showMessage(getString(R.string.cam_engine_failed_fmt, e.javaClass.simpleName))
            null
        }
        torchOn = false
    }

    // ---------------------------------------------------------------- поток анализа

    private fun analyze(image: ImageProxy) {
        try {
            val g = groupMode
            if (!g && singleDone) return
            val eng = engine ?: try { MlKitEngine().also { engine = it } } catch (t: Throwable) {
                Log.e(TAG, "engine", t)
                runOnUiThread { showMessage(getString(R.string.cam_engine_failed_fmt, t.javaClass.simpleName)) }
                return
            }
            val rot = image.imageInfo.rotationDegrees
            val w = image.width
            val h = image.height
            val cr = image.cropRect
            val cropBuf = floatArrayOf(cr.left.toFloat(), cr.top.toFloat(), cr.right.toFloat(), cr.bottom.toFloat())
            val crop = PreviewMapper.rotateRect(cropBuf, w, h, rot)
            val rv = roiView
            val roiBuf = if (rv != null) PreviewMapper.viewRoiToBuffer(rv, rv[4], rv[5], cropBuf, w, h, rot)
            else intArrayOf(cr.left and 1.inv(), cr.top and 1.inv(), cr.right and 1.inv(), cr.bottom and 1.inv())
            roiRect.set(roiBuf[0], roiBuf[1], roiBuf[2], roiBuf[3])
            val roiUp = PreviewMapper.rotateRect(floatArrayOf(roiBuf[0].toFloat(), roiBuf[1].toFloat(), roiBuf[2].toFloat(), roiBuf[3].toFloat()), w, h, rot)
            val hits = try { eng.decode(image, roiRect, roiUp, g) } catch (e: Exception) { Log.w(TAG, "decode", e); return }
            if (!g) {
                // Несколько кодов в окне — ближайший к центру окна.
                val cx = (roiUp[0] + roiUp[2]) / 2f
                val cy = (roiUp[1] + roiUp[3]) / 2f
                val hit = hits.minByOrNull { val dx = it.centerX() - cx; val dy = it.centerY() - cy; dx * dx + dy * dy } ?: return
                singleDone = true
                runOnUiThread { if (!isFinishing) returnCodes(listOf(hit.text to hit.format)) }
                return
            }
            // Групповой: фильтр решает, учитывать ли код (зелёный) или нет (янтарный).
            val ok = ArrayList<String>(hits.size)
            val markers = ArrayList<OverlayView.Marker>(hits.size)
            for (hit in hits) {
                val n = Gs.normalize(hit.text)
                val check = CodeInput.check(ScanCode(n.text, n.aim, n.gs1, hit.format, SOURCE, 0))
                if (check.ok) { ok += hit.text; formats[hit.text] = hit.format }
                hit.corners?.let { markers += OverlayView.Marker(it, check.ok) }
            }
            val fr = acc.addFrame(ok, SystemClock.elapsedRealtimeNanos() - startNs)
            val snapshot = if (fr.newCodes.isNotEmpty()) acc.codes.map { it to (formats[it] ?: "DATA_MATRIX") } else null
            val reached = fr.reachedNow
            runOnUiThread {
                if (isFinishing || !groupMode) return@runOnUiThread
                overlay.show(markers, crop)
                if (snapshot != null) {
                    accepted = snapshot
                    render()
                    val now = SystemClock.uptimeMillis()
                    if (reached && !done) { done = true; feedback.done() }
                    else if (now - lastTickMs >= TICK_MIN_MS) { lastTickMs = now; feedback.tick() }
                }
            }
        } finally {
            image.close()
        }
    }

    private fun returnCodes(codes: List<Pair<String, String>>) {
        if (codes.isEmpty()) return
        val data = Intent()
            .putStringArrayListExtra(EXTRA_CODES, ArrayList(codes.map { it.first }))
            .putStringArrayListExtra(EXTRA_FORMATS, ArrayList(codes.map { it.second }))
        setResult(RESULT_OK, data)
        finish()
    }

    companion object {
        private const val TAG = "signa-cam"
        private const val SOURCE = "camera"
        private const val EXTRA_GROUP = "uz.signa.tsd.cam.group"
        private const val EXTRA_TARGET = "uz.signa.tsd.cam.target"
        private const val EXTRA_CODES = "uz.signa.tsd.cam.codes"
        private const val EXTRA_FORMATS = "uz.signa.tsd.cam.formats"
        /** Сигнал нового кода — не чаще раза в 90 мс (иначе при 10 кодах в кадре — сплошной гул). */
        private const val TICK_MIN_MS = 90L

        fun intent(ctx: Context, group: Boolean, target: Int): Intent =
            Intent(ctx, CameraActivity::class.java).putExtra(EXTRA_GROUP, group).putExtra(EXTRA_TARGET, target)

        /** Коды из результата камеры — как сканы (нормализация GS та же, что у сканера). */
        fun codes(data: Intent): List<ScanCode> {
            val codes = data.getStringArrayListExtra(EXTRA_CODES) ?: return emptyList()
            val formats = data.getStringArrayListExtra(EXTRA_FORMATS) ?: arrayListOf()
            val t0 = SystemClock.elapsedRealtimeNanos()
            return codes.mapIndexed { i, raw ->
                val n = Gs.normalize(raw)
                ScanCode(n.text, n.aim, n.gs1, formats.getOrNull(i), SOURCE, t0)
            }
        }
    }
}
