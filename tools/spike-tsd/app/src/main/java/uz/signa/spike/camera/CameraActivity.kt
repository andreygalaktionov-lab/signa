package uz.signa.spike.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.cameraCharacteristics
import androidx.camera.camera2.interop.cameraId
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
import uz.signa.spike.R
import uz.signa.spike.metrics.CamSession
import uz.signa.spike.metrics.Histogram
import uz.signa.spike.metrics.Metrics
import uz.signa.spike.scan.Gs
import uz.signa.spike.scan.Gs1
import uz.signa.spike.scan.LineIndex
import uz.signa.spike.ui.Feedback
import uz.signa.spike.ui.padForSystemBars
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Сканирование камерой: CameraX (Preview + ImageAnalysis, KEEP_ONLY_LATEST), два движка (ML Kit bundled, zxing-cpp),
 * режимы «Групповой» (уникальные коды копятся по кадрам, цель N) и «Одиночный» (первый код → сигнал).
 *
 * Потоки: распознавание и всё состояние сессии — только на потоке «cam-analyze» (туда же уходят команды с экрана);
 * экран получает готовые снимки через runOnUiThread. Лишние кадры выбрасывает CameraX, очереди нет.
 * Разрешение камеры запрашивается ДО обращения к списку камер (урок VTcloud: на Samsung S24 «нет камер»).
 */
class CameraActivity : AppCompatActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var progress: TextView
    private lateinit var stats: TextView
    private lateinit var singleResult: TextView
    private lateinit var noPermission: View
    private lateinit var resSpinner: Spinner
    private lateinit var targetEdit: EditText
    private lateinit var tryHarderBox: CheckBox
    private lateinit var torchBtn: Button
    private lateinit var zoomBar: SeekBar
    private lateinit var zoomLabel: TextView
    private lateinit var mainBtn: Button
    private lateinit var resetBtn: Button
    private lateinit var modeGroup: RadioGroup
    private lateinit var engineGroup: RadioGroup
    private lateinit var feedback: Feedback

    private val analysis: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "cam-analyze") }
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var torchOn = false
    private var lastTickMs = 0L

    // Настройки: пишутся на главном потоке, в сессию попадают при её создании.
    private var group = true
    private var engineId = ZxingEngine.ID
    private var tryHarder = false
    private var resIndex = 1
    /** Идёт групповая сессия (главный поток). */
    private var groupRunning = false
    /** Режим выбора кода для другого экрана (QR сервера отчётов): одиночный, первый код — результат, экран закрывается. */
    private var pick = false

    /** Окно видоискателя [l, t, r, b] и размер вида — пишет главный поток, читает поток анализа. */
    @Volatile private var roiView: FloatArray? = null

    // --- Только поток анализа ---
    private val engines = HashMap<String, DecodeEngine>()
    private val roiRect = android.graphics.Rect()
    private var session: Session? = null

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else noPermission.visibility = View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)
        findViewById<View>(R.id.root).padForSystemBars()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        feedback = Feedback(this)
        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        progress = findViewById(R.id.progress)
        stats = findViewById(R.id.stats)
        singleResult = findViewById(R.id.single_result)
        noPermission = findViewById(R.id.no_permission)
        resSpinner = findViewById(R.id.resolution)
        targetEdit = findViewById(R.id.target)
        tryHarderBox = findViewById(R.id.try_harder)
        torchBtn = findViewById(R.id.torch)
        zoomBar = findViewById(R.id.zoom)
        zoomLabel = findViewById(R.id.zoom_label)
        mainBtn = findViewById(R.id.main_action)
        resetBtn = findViewById(R.id.reset)
        modeGroup = findViewById(R.id.mode)
        engineGroup = findViewById(R.id.engine)

        // ImageAnalysis кадры видимой области сопоставляются с экраном через ViewPort — FILL_CENTER обязателен.
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        overlay.onWindowChanged = { r, w, h -> roiView = floatArrayOf(r.left, r.top, r.right, r.bottom, w.toFloat(), h.toFloat()) }
        pick = intent.getBooleanExtra(EXTRA_PICK, false)
        loadSettings()
        setupControls()
        setupGestures()
        renderIdle()

        findViewById<View>(R.id.grant).setOnClickListener { permission.launch(Manifest.permission.CAMERA) }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        if (provider != null) previewView.post { bind() }
    }

    override fun onStop() {
        // Сессия кончается вместе с экраном: одиночная — в отчёт, групповая — тоже (без экрана списка).
        endSession(openResults = false)
        provider?.unbindAll()
        camera = null
        torchOn = false
        super.onStop()
    }

    override fun onDestroy() {
        analysis.execute {
            for (e in engines.values) try { e.close() } catch (_: Exception) {}
            engines.clear()
        }
        analysis.shutdown()
        feedback.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- настройки и элементы

    private fun loadSettings() {
        val p = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        group = p.getBoolean(K_GROUP, true)
        engineId = p.getString(K_ENGINE, ZxingEngine.ID) ?: ZxingEngine.ID
        if (engineId == MlKitEngine.ID && MlKitEngine.unsupportedOnThisDevice()) engineId = ZxingEngine.ID
        tryHarder = p.getBoolean(K_TRY_HARDER, false)
        // Слабое устройство (low-RAM или мало памяти на приложение) — по умолчанию 1280×720.
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val weak = am.isLowRamDevice || am.memoryClass < 128
        resIndex = p.getInt(K_RES, if (weak) 0 else 1).coerceIn(0, RES.size - 1)
        Metrics.camInfo["device"] = "lowRam=${am.isLowRamDevice} memoryClass=${am.memoryClass}MB pageSize=${uz.signa.spike.ui.DeviceInfo.pageSize()} → default ${RES[if (weak) 0 else 1].label}"
        val t = p.getInt(K_TARGET, 0)
        if (t > 0) targetEdit.setText(t.toString())
        if (pick) group = false
    }

    private fun saveSettings() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .apply { if (!pick) putBoolean(K_GROUP, group) }.putString(K_ENGINE, engineId).putBoolean(K_TRY_HARDER, tryHarder)
            .putInt(K_RES, resIndex).putInt(K_TARGET, target() ?: 0).apply()
    }

    private fun target(): Int? = targetEdit.text.toString().toIntOrNull()?.takeIf { it > 0 }

    private fun setupControls() {
        modeGroup.check(if (group) R.id.mode_group else R.id.mode_single)
        if (pick) modeGroup.visibility = View.GONE
        overlay.group = group
        engineGroup.check(if (engineId == ZxingEngine.ID) R.id.engine_zxing else R.id.engine_mlkit)
        tryHarderBox.isChecked = tryHarder

        modeGroup.setOnCheckedChangeListener { _, id ->
            val g = id == R.id.mode_group
            if (g == group) return@setOnCheckedChangeListener
            endSession(openResults = false)
            group = g
            overlay.group = g
            overlay.clear()
            saveSettings()
            renderIdle()
            if (!group) startSingle(SystemClock.elapsedRealtimeNanos(), fromOpen = false)
        }
        engineGroup.setOnCheckedChangeListener { _, id ->
            val e = if (id == R.id.engine_zxing) ZxingEngine.ID else MlKitEngine.ID
            if (e == engineId) return@setOnCheckedChangeListener
            if (e == MlKitEngine.ID && MlKitEngine.unsupportedOnThisDevice()) {
                Toast.makeText(this, R.string.cam_mlkit_unsupported, Toast.LENGTH_LONG).show()
                engineGroup.check(R.id.engine_zxing)
                return@setOnCheckedChangeListener
            }
            endSession(openResults = false)
            engineId = e
            saveSettings()
            renderIdle()
            if (!group) startSingle(SystemClock.elapsedRealtimeNanos(), fromOpen = false)
        }
        tryHarderBox.setOnCheckedChangeListener { _, checked ->
            endSession(openResults = false)
            tryHarder = checked
            saveSettings()
            renderIdle()
            if (!group) startSingle(SystemClock.elapsedRealtimeNanos(), fromOpen = false)
        }

        resSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            RES.map { if (it.max) getString(R.string.cam_res_max) else it.label },
        )
        resSpinner.setSelection(resIndex, false)
        resSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (pos == resIndex) return
                endSession(openResults = false)
                resIndex = pos
                saveSettings()
                renderIdle()
                bind()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        torchBtn.setOnClickListener {
            val c = camera ?: return@setOnClickListener
            if (!c.cameraInfo.hasFlashUnit()) {
                Toast.makeText(this, R.string.cam_no_flash, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            torchOn = !torchOn
            c.cameraControl.enableTorch(torchOn)
        }

        zoomBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) camera?.cameraControl?.setLinearZoom(value / 100f)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        resetBtn.setOnClickListener { resetGroup() }
        mainBtn.setOnClickListener {
            if (group) {
                if (groupRunning) endSession(openResults = true) else startGroup()
            } else {
                singleResult.visibility = View.GONE
                val now = SystemClock.elapsedRealtimeNanos()
                analysis.execute { session?.rearm(now) }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val c = camera ?: return false
                val z = c.cameraInfo.zoomState.value ?: return false
                c.cameraControl.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio))
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val c = camera ?: return false
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                c.cameraControl.startFocusAndMetering(action)
                overlay.showFocus(e.x, e.y)
                return true
            }
        })
        overlay.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            if (!scale.isInProgress) tap.onTouchEvent(e)
            true
        }
    }

    // ---------------------------------------------------------------- камера

    private fun startCamera() {
        noPermission.visibility = View.GONE
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            provider = try { f.get() } catch (e: Exception) {
                Log.e(TAG, "camera provider", e)
                stats.text = getString(R.string.cam_no_camera)
                return@addListener
            }
            previewView.post { bind() }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bind() {
        val p = provider ?: return
        if (isFinishing || isDestroyed) return
        // ViewPort появляется, когда у PreviewView есть размер.
        val viewPort = previewView.viewPort ?: run { previewView.post { bind() }; return }
        val selector = try {
            when {
                p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                else -> null
            }
        } catch (e: Exception) { null }
        if (selector == null) {
            stats.text = getString(R.string.cam_no_camera)
            return
        }
        val opt = RES[resIndex]
        val aspect = if (opt.max) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        val analysisSel = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspect)
            .setResolutionStrategy(
                if (opt.max) ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
                else ResolutionStrategy(opt.size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .apply { if (opt.max) setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE) }
            .build()
        // Предпросмотру хватает 1080p; соотношение сторон — как у анализа (одно поле зрения).
        val previewSel = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspect)
            .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()
        val preview = Preview.Builder().setResolutionSelector(previewSel).build()
        preview.setSurfaceProvider(previewView.surfaceProvider)
        val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(analysisSel)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
        imageAnalysis.setAnalyzer(analysis, ImageAnalysis.Analyzer { analyze(it) })
        val useCases = UseCaseGroup.Builder().setViewPort(viewPort).addUseCase(preview).addUseCase(imageAnalysis).build()

        p.unbindAll()
        val openNs = SystemClock.elapsedRealtimeNanos()
        val cam = try {
            p.bindToLifecycle(this, selector, useCases)
        } catch (e: Exception) {
            Log.e(TAG, "bind", e)
            stats.text = getString(R.string.cam_bind_failed, e.javaClass.simpleName)
            return
        }
        camera = cam
        torchOn = false
        cam.cameraInfo.zoomState.observe(this) { z ->
            zoomLabel.text = getString(R.string.cam_zoom_format, z.zoomRatio)
            zoomBar.progress = (z.linearZoom * 100).toInt()
        }
        try {
            val ch = cam.cameraInfo.cameraCharacteristics
            val minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
            val level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val z = cam.cameraInfo.zoomState.value
            // Минимальная дистанция фокуса в диоптриях: 0 — фиксированный фокус (тап-фокус бесполезен).
            val focus = when {
                minFocus == null -> "?"
                minFocus <= 0f -> "fixed focus"
                else -> String.format(Locale.ROOT, "min focus %.1f cm", 100f / minFocus)
            }
            Metrics.camInfo["camera"] = "id=${cam.cameraInfo.cameraId} level=${levelName(level)} $focus flash=${cam.cameraInfo.hasFlashUnit()} " +
                "zoom=${z?.minZoomRatio}..${z?.maxZoomRatio}"
        } catch (e: Exception) {
            Log.w(TAG, "camera info", e)
        }
        if (!group) startSingle(openNs, fromOpen = true)
    }

    private fun levelName(l: Int?) = when (l) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "?"
    }

    // ---------------------------------------------------------------- сессии (команды уходят на поток анализа)

    private fun startGroup() {
        if (camera == null) return
        val t = target()
        saveSettings()
        groupRunning = true
        renderRunning()
        overlay.clear()
        val now = SystemClock.elapsedRealtimeNanos()
        val e = engineId
        val th = tryHarder
        analysis.execute {
            val eng = engine(e) ?: return@execute runOnUiThread { groupRunning = false; renderIdle() }
            session = Session(group = true, target = t, startNs = now, engine = eng, tryHarder = th, fromOpen = false)
        }
    }

    /** «Сброс»: текущая групповая сессия — в отчёт, тут же новая с теми же настройками (серия замеров подряд). */
    private fun resetGroup() {
        overlay.clear()
        progress.setTextColor(0xFFFFFFFF.toInt())
        if (!groupRunning) {
            renderIdle()
            return
        }
        val t = target()
        progress.text = t?.let { getString(R.string.cam_progress_target, 0, it) } ?: getString(R.string.cam_progress, 0)
        val now = SystemClock.elapsedRealtimeNanos()
        analysis.execute {
            val old = session ?: return@execute
            finish(old)
            session = Session(group = true, target = t, startNs = now, engine = old.engine, tryHarder = old.tryHarder, fromOpen = false)
        }
    }

    private fun startSingle(startNs: Long, fromOpen: Boolean) {
        singleResult.visibility = View.GONE
        val e = engineId
        val th = tryHarder
        analysis.execute {
            finish(session)
            val eng = engine(e) ?: return@execute
            session = Session(group = false, target = null, startNs = startNs, engine = eng, tryHarder = th, fromOpen = fromOpen)
        }
    }

    /** Закончить текущую сессию: в отчёт; групповую — по желанию на экран списка кодов. */
    private fun endSession(openResults: Boolean) {
        val wasGroup = groupRunning
        groupRunning = false
        renderIdle()
        if (analysis.isShutdown) return
        analysis.execute {
            val s = session ?: return@execute
            session = null
            val rec = finish(s) ?: return@execute
            if (openResults && wasGroup && s.group) {
                val codes = s.acc.codes
                runOnUiThread {
                    CameraResults.codes = codes
                    CameraResults.session = rec
                    overlay.clear()
                    startActivity(Intent(this, CameraResultActivity::class.java))
                }
            }
        }
    }

    /** Поток анализа: итог сессии в Metrics (если в ней был хоть один кадр). */
    private fun finish(s: Session?): CamSession? {
        if (s == null || s.frames == 0 || pick) return null
        val rec = s.summary(SystemClock.elapsedRealtimeNanos())
        runOnUiThread { Metrics.camSessions.add(rec) }
        return rec
    }

    /** Поток анализа: движок создаётся при первом выборе и живёт до закрытия экрана. */
    private fun engine(id: String): DecodeEngine? {
        engines[id]?.let { return it }
        val t0 = SystemClock.elapsedRealtimeNanos()
        // Сбой создания движка (Java-уровень: нет класса, нет конструктора, не загрузилась .so) — сообщение, а не падение.
        val e = try {
            if (id == ZxingEngine.ID) ZxingEngine() else MlKitEngine()
        } catch (t: Throwable) {
            Log.e(TAG, "engine $id", t)
            val msg = "${t.javaClass.simpleName}: ${t.message}"
            runOnUiThread {
                Metrics.camInfo["engine $id"] = "INIT FAILED $msg\n" + Log.getStackTraceString(t).take(4000)
                showError(getString(R.string.cam_engine_failed, id, msg))
            }
            return null
        }
        val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000
        runOnUiThread { Metrics.camInfo["engine ${e.label}"] = "init $ms ms" }
        engines[id] = e
        return e
    }

    private fun showError(text: String) {
        stats.setTextColor(0xFFFF5252.toInt())
        stats.maxLines = 6
        stats.text = text
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    /** Состояние сессии — только поток анализа. Времена — elapsedRealtimeNanos. */
    private inner class Session(
        val group: Boolean, val target: Int?, val startNs: Long, val engine: DecodeEngine, val tryHarder: Boolean,
        val fromOpen: Boolean,
    ) {
        val acc = CodeAccumulator(target)
        val decode = Histogram()
        var frames = 0
        var dmTotal = 0
        var dmWithGs = 0
        var dmGs1 = 0
        var unread = 0
        var resolution = "?"
        var roi = "?"
        var decodeErrors = 0
        // одиночный
        var armed = true
        var armedAtNs = startNs
        var firstFrameNs: Long? = null
        var firstCodeNs: Long? = null
        val rearm = Histogram()
        val singleCodes = LinkedHashSet<String>()

        fun rearm(now: Long) {
            if (group) return
            armed = true
            armedAtNs = now
        }

        fun summary(endNs: Long): CamSession {
            fun ms(ns: Long?) = ns?.let { it / 1_000_000 }
            return CamSession(
                mode = if (group) "group" else "single",
                engine = engine.label,
                resolution = "$resolution roi=$roi",
                options = "tryHarder=$tryHarder" + if (decodeErrors > 0) " decodeErrors=$decodeErrors" else "",
                target = target,
                unique = if (group) acc.size else singleCodes.size,
                frames = frames,
                totalMs = (endNs - startNs) / 1_000_000,
                firstCodeMs = ms(acc.firstCodeNs),
                targetMs = ms(acc.targetNs),
                lastNewMs = ms(acc.lastNewNs),
                decode = decode.summary(),
                perFrame = if (group) acc.perFrame.summary() else null,
                duplicates = acc.duplicates,
                dmTotal = dmTotal,
                dmWithGs = dmWithGs,
                dmGs1Flag = dmGs1,
                unread = unread,
                openToFirstFrameMs = if (fromOpen) ms(firstFrameNs?.minus(startNs)) else null,
                openToFirstCodeMs = ms(firstCodeNs?.minus(startNs)),
                rearm = rearm.summary(),
            )
        }
    }

    // ---------------------------------------------------------------- анализ кадра (поток cam-analyze)

    private fun analyze(image: ImageProxy) {
        try {
            val s = session ?: return
            if (!s.group && !s.armed) return
            val t0 = SystemClock.elapsedRealtimeNanos()
            if (s.firstFrameNs == null) {
                s.firstFrameNs = t0
                s.resolution = "${image.width}x${image.height}"
            }
            val rot = image.imageInfo.rotationDegrees
            val w = image.width
            val h = image.height
            // Видимая область (ViewPort) — до распознавания: zxing-cpp временно меняет cropRect.
            val cr = image.cropRect
            val cropBuf = floatArrayOf(cr.left.toFloat(), cr.top.toFloat(), cr.right.toFloat(), cr.bottom.toFloat())
            val crop = PreviewMapper.rotateRect(cropBuf, w, h, rot)
            val rv = roiView
            val roiBuf = if (rv != null) PreviewMapper.viewRoiToBuffer(rv, rv[4], rv[5], cropBuf, w, h, rot)
            else intArrayOf(cr.left and 1.inv(), cr.top and 1.inv(), cr.right and 1.inv(), cr.bottom and 1.inv())
            roiRect.set(roiBuf[0], roiBuf[1], roiBuf[2], roiBuf[3])
            val roiUp = PreviewMapper.rotateRect(
                floatArrayOf(roiBuf[0].toFloat(), roiBuf[1].toFloat(), roiBuf[2].toFloat(), roiBuf[3].toFloat()), w, h, rot,
            )
            s.roi = "${(roiUp[2] - roiUp[0]).toInt()}x${(roiUp[3] - roiUp[1]).toInt()}"
            val out = try {
                s.engine.decode(image, roiRect, roiUp, s.group, s.tryHarder)
            } catch (e: Throwable) {
                Log.e(TAG, "decode", e)
                if (s.decodeErrors++ == 0) {
                    val msg = "${e.javaClass.simpleName}: ${e.message}"
                    runOnUiThread { showError(getString(R.string.cam_engine_failed, s.engine.label, msg)) }
                }
                return
            }
            val t1 = SystemClock.elapsedRealtimeNanos()
            val frameNs = t1 - t0
            s.decode.add(frameNs)
            s.frames++
            for (hit in out.hits) if (hit.isDataMatrix) {
                s.dmTotal++
                if (hit.text.indexOf(Gs.GS) >= 0) s.dmWithGs++
                if (hit.gs1) s.dmGs1++
            }
            val fps = s.frames * 1e9 / (t1 - s.startNs).coerceAtLeast(1)
            val line = getString(
                R.string.cam_stats_format, s.engine.label, s.resolution, s.roi, frameNs / 1_000_000, out.hits.size, fps,
            )
            if (s.group) {
                val fr = s.acc.addFrame(out.hits.map { it.text }, t1 - s.startNs)
                s.unread += out.unread.size
                val markers = ArrayList<OverlayView.Marker>(out.hits.size + out.unread.size)
                for (h in out.hits) {
                    val c = h.corners ?: continue
                    markers += OverlayView.Marker(c, if (h.text in fr.newCodes) OverlayView.KIND_NEW else OverlayView.KIND_COUNTED)
                }
                for (u in out.unread) markers += OverlayView.Marker(u, OverlayView.KIND_UNREAD)
                val count = s.acc.size
                val target = s.target
                val fresh = fr.newCodes.size
                val reached = fr.reachedNow
                runOnUiThread {
                    if (!groupRunning) return@runOnUiThread
                    overlay.show(markers, crop)
                    progress.text = if (target != null) getString(R.string.cam_progress_target, count, target)
                    else getString(R.string.cam_progress, count)
                    stats.text = line
                    if (reached) {
                        progress.setTextColor(0xFF00E676.toInt())
                        feedback.done()
                    } else if (fresh > 0) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTickMs >= TICK_MIN_MS) {
                            lastTickMs = now
                            feedback.tick()
                        }
                    }
                }
            } else {
                // Несколько кодов в окне — берём ближайший к центру окна.
                val cx = (roiUp[0] + roiUp[2]) / 2f
                val cy = (roiUp[1] + roiUp[3]) / 2f
                val hit = out.hits.minByOrNull { val dx = it.centerX() - cx; val dy = it.centerY() - cy; dx * dx + dy * dy }
                if (hit == null) {
                    runOnUiThread { stats.text = line }
                    return
                }
                s.armed = false
                if (s.firstCodeNs == null) s.firstCodeNs = t1 else s.rearm.add(t1 - s.armedAtNs)
                s.singleCodes += hit.text
                val sinceArm = (t1 - s.armedAtNs) / 1_000_000
                val text = describeSingle(hit, sinceArm)
                val markers = hit.corners?.let { listOf(OverlayView.Marker(it, OverlayView.KIND_NEW)) } ?: emptyList()
                if (pick) {
                    val code = hit.text
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_CODE, code))
                        finish()
                    }
                    return
                }
                runOnUiThread {
                    stats.text = line
                    overlay.show(markers, crop)
                    singleResult.text = text
                    singleResult.visibility = View.VISIBLE
                    feedback.ok()
                }
            }
        } finally {
            image.close()
        }
    }

    private fun describeSingle(h: Hit, ms: Long): String {
        val b = StringBuilder()
        b.append(h.format).append(" · ").append(getString(R.string.cam_single_time, ms)).append('\n')
        b.append(Gs.visible(h.text, Gs.GS_MARK))
        if (LineIndex.isMarking(h.text)) b.append('\n').append(Gs1.describe(h.text))
        return b.toString()
    }

    // ---------------------------------------------------------------- отрисовка элементов

    private fun renderIdle() {
        for (i in 0 until modeGroup.childCount) modeGroup.getChildAt(i).isEnabled = true
        for (i in 0 until engineGroup.childCount) engineGroup.getChildAt(i).isEnabled = true
        resSpinner.isEnabled = true
        tryHarderBox.isEnabled = engineId == ZxingEngine.ID
        targetEdit.isEnabled = group
        targetEdit.visibility = if (group) View.VISIBLE else View.INVISIBLE
        progress.setTextColor(0xFFFFFFFF.toInt())
        resetBtn.visibility = if (group) View.VISIBLE else View.GONE
        stats.setTextColor(0xFFFFFFFF.toInt())
        stats.maxLines = 2
        if (group) {
            mainBtn.setText(R.string.cam_start)
            progress.setText(R.string.cam_hint_group)
        } else {
            mainBtn.setText(R.string.cam_next)
            progress.setText(R.string.cam_hint_single)
        }
        progress.textSize = 18f
    }

    private fun renderRunning() {
        for (i in 0 until modeGroup.childCount) modeGroup.getChildAt(i).isEnabled = false
        for (i in 0 until engineGroup.childCount) engineGroup.getChildAt(i).isEnabled = false
        resSpinner.isEnabled = false
        tryHarderBox.isEnabled = false
        targetEdit.isEnabled = false
        mainBtn.setText(R.string.cam_stop)
        progress.textSize = 40f
        progress.text = target()?.let { getString(R.string.cam_progress_target, 0, it) } ?: getString(R.string.cam_progress, 0)
    }

    private class Res(val label: String, val size: Size, val max: Boolean = false)

    companion object {
        /** true — режим выбора кода: результат в [EXTRA_CODE] (RESULT_OK). */
        const val EXTRA_PICK = "uz.signa.spike.PICK"
        const val EXTRA_CODE = "uz.signa.spike.CODE"
        private const val TAG = "signa-cam"
        private const val PREFS = "spike_camera"
        private const val K_GROUP = "group"
        private const val K_ENGINE = "engine"
        private const val K_TRY_HARDER = "tryHarder"
        private const val K_RES = "res"
        private const val K_TARGET = "target"
        /** Сигнал нового кода — не чаще раза в 90 мс (иначе при 10 кодах в кадре — сплошной гул). */
        private const val TICK_MIN_MS = 90L

        private val RES = listOf(
            Res("1280×720", Size(1280, 720)),
            Res("1920×1080", Size(1920, 1080)),
            Res("2560×1440", Size(2560, 1440)),
            Res("3840×2160", Size(3840, 2160)),
            Res("max 4:3", Size(4000, 3000), max = true),
        )
    }
}

/** Последняя групповая сессия для экрана списка кодов. Только главный поток. */
object CameraResults {
    var codes: List<String> = emptyList()
    var session: CamSession? = null
}
