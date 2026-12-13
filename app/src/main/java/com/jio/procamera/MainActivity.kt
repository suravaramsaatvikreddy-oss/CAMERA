package com.jio.procamera

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.ImageCapture
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.jio.procamera.databinding.ActivityMainBinding
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var b: ActivityMainBinding
    private lateinit var cam: ProCameraController
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    // sensor
    private var sm: SensorManager? = null
    private var gx = 0f
    private var gy = 9.8f
    private var gz = 0f
    private var lastRoll = 999f

    // top-bar state
    private val flashIcons = intArrayOf(R.drawable.ic_flash_off, R.drawable.ic_flash, R.drawable.ic_flash_auto, R.drawable.ic_torch)
    private val flashText = arrayOf("OFF", "ON", "AUTO", "TORCH")
    private val gridText = arrayOf("GRID", "THIRDS", "GOLDEN")
    private val timerVals = intArrayOf(0, 3, 10)
    private var flashIdx = 0
    private var gridIdx = 0
    private var timerIdx = 0

    // effects
    private var filter = FilterProcessor.Filter.NATURAL
    private var bokeh = false
    private var grain = false
    private var vignette = false
    private var stamp = false
    private var busy = false
    private var lastUri: Uri? = null
    private var thumb: Bitmap? = null

    // pro lists
    private var isoList = listOf<Int>()
    private var shutList = listOf<Long>()
    private var wbList = listOf<ProCameraController.Wb>()
    private var focusLabels = listOf<String>()
    private var curIso = 0
    private var curShut = 0
    private var curFocus = 0
    private var curWb = 0
    private var param = 0
    private val filterChips = mutableListOf<TextView>()

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show(); finish()
        }
    }

    private fun dpi(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun haptic(v: View) { v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val s = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            b.topBar.setPadding(dpi(6), s.top, dpi(6), 0)
            b.bottomPanel.setPadding(dpi(12), dpi(8), dpi(12), s.bottom + dpi(8))
            insets
        }

        cam = ProCameraController(this)
        cam.onHistogram = { b.overlay.setHistogram(it) }
        cam.onTelemetry = { b.tvTelemetry.text = it }

        b.overlay.onTap = { x, y -> cam.tapFocus(x, y, b.previewView) }
        b.overlay.onZoom = { cam.zoom(it) }
        b.overlay.onEv = { cam.setEv(it) }
        b.dial.onChange = { onDial(it) }

        b.thumbClip()
        setupTopBar()
        setupFilters()
        setupEffects()
        setupModes()
        b.btnShutter.setOnClickListener { onShutter() }
        b.imgThumb.setOnClickListener { openGallery() }
        loadLatestThumb()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera() else permLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun ActivityMainBinding.thumbClip() { imgThumb.clipToOutline = true }

    private fun startCamera() {
        cam.bind(this, b.previewView) { onCameraReady() }
    }

    // ------------------------------------------------------------ top bar
    private fun setTop(tv: TextView, icon: Int, text: String) {
        tv.setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
        tv.text = text
    }

    private fun setupTopBar() {
        applyFlash()
        setTop(b.tvGrid, R.drawable.ic_grid, gridText[0])
        setTop(b.tvRatio, R.drawable.ic_aspect, "4:3")
        setTop(b.tvTimer, R.drawable.ic_timer, "OFF")

        b.tvFlash.setOnClickListener { haptic(it); flashIdx = (flashIdx + 1) % 4; applyFlash() }
        b.tvGrid.setOnClickListener {
            haptic(it); gridIdx = (gridIdx + 1) % 3
            b.overlay.gridMode = gridIdx
            setTop(b.tvGrid, R.drawable.ic_grid, gridText[gridIdx])
        }
        b.tvRatio.setOnClickListener {
            haptic(it)
            cam.aspect43 = !cam.aspect43
            setTop(b.tvRatio, R.drawable.ic_aspect, if (cam.aspect43) "4:3" else "16:9")
            val lp = b.viewfinder.layoutParams as ConstraintLayout.LayoutParams
            lp.dimensionRatio = if (cam.aspect43) "H,3:4" else "H,9:16"
            b.viewfinder.layoutParams = lp
            startCamera()
        }
        b.tvTimer.setOnClickListener {
            haptic(it); timerIdx = (timerIdx + 1) % 3
            setTop(b.tvTimer, R.drawable.ic_timer, if (timerIdx == 0) "OFF" else "${timerVals[timerIdx]}s")
        }
    }

    private fun applyFlash() {
        setTop(b.tvFlash, flashIcons[flashIdx], flashText[flashIdx])
        val mode = when (flashIdx) {
            1 -> ImageCapture.FLASH_MODE_ON
            2 -> ImageCapture.FLASH_MODE_AUTO
            else -> ImageCapture.FLASH_MODE_OFF
        }
        cam.setFlash(mode, flashIdx == 3)
    }

    // ------------------------------------------------------------ filters & effects
    private fun setupFilters() {
        for (f in FilterProcessor.Filter.values()) {
            val tv = TextView(this, null, 0, R.style.Chip)
            tv.text = f.label.uppercase()
            tv.layoutParams = LinearLayout.LayoutParams(-2, dpi(30)).apply { marginEnd = dpi(6) }
            tv.isSelected = f == filter
            tv.setOnClickListener {
                haptic(it)
                filter = f
                filterChips.forEach { c -> c.isSelected = c === tv }
                applyPreviewTint()
            }
            filterChips.add(tv)
            b.filterRow.addView(tv)
        }
    }

    /** Live LUT preview: colour matrix applied to the preview layer (GPU, zero extra memory). */
    private fun applyPreviewTint() {
        val cf = FilterProcessor.filterFor(filter)
        if (cf == null) b.previewView.setLayerType(View.LAYER_TYPE_NONE, null)
        else b.previewView.setLayerType(View.LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = cf })
    }

    private fun setupEffects() {
        fun bind(tv: TextView, set: (Boolean) -> Unit) = tv.setOnClickListener {
            haptic(it); tv.isSelected = !tv.isSelected; set(tv.isSelected)
        }
        bind(b.tvBokeh) { bokeh = it; if (it) toast("Bokeh: tap subject to set focus centre") }
        bind(b.tvGrain) { grain = it }
        bind(b.tvVignette) { vignette = it }
        bind(b.tvMark) { stamp = it }
    }

    // ------------------------------------------------------------ AUTO / PRO
    private fun setupModes() {
        b.tvModeAuto.setOnClickListener { setPro(false) }
        b.tvModePro.setOnClickListener { setPro(true) }
        b.tvModeAuto.isSelected = true
        for ((i, tv) in listOf(b.tvParamIso, b.tvParamShutter, b.tvParamFocus, b.tvParamWb).withIndex())
            tv.setOnClickListener { haptic(it); showParam(i) }
    }

    private fun nearest(list: List<Long>, v: Long): Int =
        list.indices.minByOrNull { abs(list[it] - v) } ?: 0

    private fun onCameraReady() {
        val c = cam.caps
        c.isoRange?.let { r ->
            isoList = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400).filter { it in r.lower..r.upper }
            if (isoList.isEmpty()) isoList = listOf(r.lower)
        }
        c.expRange?.let { r ->
            shutList = listOf(
                250_000L, 500_000L, 1_000_000L, 2_000_000L, 4_000_000L, 8_000_000L, 16_666_667L,
                33_333_333L, 66_666_667L, 125_000_000L, 250_000_000L, 500_000_000L, 1_000_000_000L
            ).filter { it in r.lower..r.upper }
            if (shutList.isEmpty()) shutList = listOf(r.lower)
        }
        wbList = ProCameraController.Wb.values().filter { it == ProCameraController.Wb.AUTO || c.awbModes.contains(it.mode) }
        focusLabels = List(11) { i ->
            if (i == 0) "∞" else {
                val diopter = i / 10f * c.minFocusDiopter
                String.format(java.util.Locale.US, "%.2fm", 1f / diopter)
            }
        }
        b.tvParamIso.visibility = if (c.manualSensor) View.VISIBLE else View.GONE
        b.tvParamShutter.visibility = if (c.manualSensor) View.VISIBLE else View.GONE
        b.tvParamFocus.visibility = if (c.minFocusDiopter > 0f) View.VISIBLE else View.GONE   // auto-hide fixed focus
        b.tvParamWb.visibility = if (wbList.size > 1) View.VISIBLE else View.GONE
        if (cam.proMode) showParam(param)
    }

    private fun firstParam(): Int = listOf(b.tvParamIso, b.tvParamShutter, b.tvParamFocus, b.tvParamWb)
        .indexOfFirst { it.visibility == View.VISIBLE }

    private fun setPro(on: Boolean) {
        if (on == cam.proMode) return
        haptic(if (on) b.tvModePro else b.tvModeAuto)
        if (on) {
            val first = firstParam()
            if (first < 0) { toast("Manual controls not supported by this camera"); return }
            if (cam.caps.manualSensor) {          // seed from what auto-exposure was using
                curIso = isoList.indices.minByOrNull { abs(isoList[it] - cam.lastIso) } ?: 0
                curShut = nearest(shutList, cam.lastExpNs)
                cam.setIso(isoList[curIso]); cam.setExposureNs(shutList[curShut])
            }
            cam.setProMode(true)
            showParam(first)
        } else {
            cam.setProMode(false)
        }
        b.tvModeAuto.isSelected = !on
        b.tvModePro.isSelected = on
        b.proPanel.visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun showParam(p: Int) {
        param = p
        listOf(b.tvParamIso, b.tvParamShutter, b.tvParamFocus, b.tvParamWb).forEachIndexed { i, v -> v.isSelected = i == p }
        when (p) {
            0 -> b.dial.setItems(isoList.map { it.toString() }, curIso)
            1 -> b.dial.setItems(shutList.map { ProCameraController.fmtShutter(it) }, curShut)
            2 -> b.dial.setItems(focusLabels, curFocus)
            3 -> b.dial.setItems(wbList.map { it.label }, curWb)
        }
    }

    private fun onDial(i: Int) {
        when (param) {
            0 -> { curIso = i; cam.setIso(isoList[i]) }
            1 -> { curShut = i; cam.setExposureNs(shutList[i]) }
            2 -> { curFocus = i; cam.setFocusDiopter(i / 10f * cam.caps.minFocusDiopter) }
            3 -> { curWb = i; cam.setWb(wbList[i]) }
        }
        b.tvTelemetry.text = cam.telemetry()
    }

    // ------------------------------------------------------------ capture
    private fun onShutter() {
        if (busy) return
        val sec = timerVals[timerIdx]
        if (sec == 0) { doCapture(); return }
        busy = true
        var left = sec
        b.tvCountdown.visibility = View.VISIBLE
        handler.post(object : Runnable {
            override fun run() {
                if (left > 0) {
                    b.tvCountdown.text = left.toString(); left--
                    haptic(b.tvCountdown)
                    handler.postDelayed(this, 1000)
                } else {
                    b.tvCountdown.visibility = View.GONE
                    busy = false
                    doCapture()
                }
            }
        })
    }

    private fun doCapture() {
        busy = true
        haptic(b.btnShutter)
        b.flashView.alpha = 0.8f
        b.flashView.animate().alpha(0f).setDuration(160).start()
        val tmp = File(cacheDir, "cap_${System.currentTimeMillis()}.jpg")
        val tele = "ISO ${cam.lastIso} / ${ProCameraController.fmtShutter(cam.lastExpNs)}"
        val opts = FilterProcessor.Options(
            filter, bokeh, b.overlay.focusX, b.overlay.focusY, grain, vignette,
            if (stamp) "SHOT ON JIO PRO DSLR  •  $tele" else null
        )
        cam.capture(tmp) { ok ->
            if (!ok) { busy = false; tmp.delete(); toast("Capture failed"); return@capture }
            io.execute {
                var uri: Uri? = null
                try {
                    if (FilterProcessor.needsProcessing(opts)) {
                        var bmp: Bitmap? = null
                        try {
                            bmp = FilterProcessor.process(tmp, opts)
                            uri = FilterProcessor.saveJpeg(this, bmp)
                        } catch (oom: OutOfMemoryError) {
                            bmp?.recycle(); bmp = null
                            uri = FilterProcessor.saveFile(this, tmp)   // safe fallback: save the untouched JPEG
                        } finally {
                            bmp?.recycle()
                        }
                    } else {
                        uri = FilterProcessor.saveFile(this, tmp)
                    }
                } catch (e: Exception) {
                    uri = null
                } finally {
                    tmp.delete()
                }
                val t = uri?.let { loadThumb(it) }
                runOnUiThread {
                    busy = false
                    if (uri == null) { toast("Save failed"); return@runOnUiThread }
                    lastUri = uri
                    setThumb(t)
                    toast("Saved to Pictures/JioProCamera")
                }
            }
        }
    }

    // ------------------------------------------------------------ gallery thumbnail
    private fun loadThumb(uri: Uri): Bitmap? = try {
        contentResolver.loadThumbnail(uri, Size(160, 160), null)
    } catch (e: Exception) { null }

    private fun setThumb(bm: Bitmap?) {
        if (bm == null) return
        b.imgThumb.setPadding(0, 0, 0, 0)
        b.imgThumb.setImageBitmap(bm)
        thumb?.recycle()
        thumb = bm
    }

    private fun loadLatestThumb() {
        io.execute {
            try {
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Images.Media._ID),
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("Pictures/JioProCamera%"),
                    "${MediaStore.Images.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                        val t = loadThumb(uri)
                        runOnUiThread { lastUri = uri; setThumb(t) }
                    }
                }
            } catch (e: Exception) { /* ignore */ }
        }
    }

    private fun openGallery() {
        val i = Intent(Intent.ACTION_VIEW).apply {
            if (lastUri != null) {
                setDataAndType(lastUri, "image/jpeg"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                data = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
        }
        try { startActivity(i) } catch (e: Exception) { toast("No gallery app found") }
    }

    // ------------------------------------------------------------ horizon sensor
    override fun onResume() {
        super.onResume()
        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        val s = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (s == null) b.overlay.setLevel(0f, false)
        else sm?.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
    }

    override fun onPause() {
        super.onPause()
        sm?.unregisterListener(this)
        handler.removeCallbacksAndMessages(null)
        b.tvCountdown.visibility = View.GONE
        busy = false
    }

    override fun onSensorChanged(e: SensorEvent) {
        gx = 0.85f * gx + 0.15f * e.values[0]
        gy = 0.85f * gy + 0.15f * e.values[1]
        gz = 0.85f * gz + 0.15f * e.values[2]
        val roll = Math.toDegrees(atan2(-gx.toDouble(), gy.toDouble())).toFloat()
        if (abs(roll - lastRoll) > 0.2f) {
            lastRoll = roll
            b.overlay.setLevel(roll, abs(gz) < 8f)   // hide when phone is flat
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        super.onDestroy()
        cam.release()
        io.shutdown()
        thumb?.recycle()
    }
}
