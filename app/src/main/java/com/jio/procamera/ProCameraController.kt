package com.jio.procamera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Owns CameraX use-cases. Preview is capped at 720p, analysis at 320x240,
 * stills at ~5 MP / JPEG quality 92 so a 2 GB phone never runs out of memory.
 */
@OptIn(ExperimentalCamera2Interop::class)
class ProCameraController(private val ctx: Context) {

    enum class Wb(val label: String, val mode: Int, val kelvin: Int) {
        AUTO("Auto", CameraMetadata.CONTROL_AWB_MODE_AUTO, 0),
        DAYLIGHT("Daylight", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT, 5500),
        CLOUDY("Cloudy", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT, 6500),
        TUNGSTEN("Tungsten", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT, 3200),
        FLUORESCENT("Fluorescent", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT, 4200)
    }

    class Caps(
        val manualSensor: Boolean,
        val isoRange: Range<Int>?,
        val expRange: Range<Long>?,
        val minFocusDiopter: Float,
        val awbModes: Set<Int>,
        val aperture: Float?
    )

    var caps = Caps(false, null, null, 0f, emptySet(), null)
        private set
    var camera: Camera? = null
        private set
    var aspect43 = true
    var proMode = false
        private set
    var wb = Wb.AUTO
        private set
    @Volatile var lastIso = 0
    @Volatile var lastExpNs = 0L

    var onHistogram: ((Array<IntArray>) -> Unit)? = null
    var onTelemetry: ((String) -> Unit)? = null

    private var imageCapture: ImageCapture? = null
    private var flashMode = ImageCapture.FLASH_MODE_OFF
    private val main = Handler(Looper.getMainLooper())
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var iso = 200
    private var expNs = 8_000_000L
    private var focusDiopter = 0f
    private var manualFocus = false
    private var lastTele = 0L
    private var lastHist = 0L

    fun bind(owner: LifecycleOwner, view: PreviewView, onReady: (Caps) -> Unit) {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            val provider = future.get()
            val ratio = if (aspect43) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY

            fun sel(size: Size) = ResolutionSelector.Builder()
                .setAspectRatioStrategy(ratio)
                .setResolutionStrategy(
                    ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                ).build()

            // Preview hard-capped at 720p
            val pb = Preview.Builder()
                .setResolutionSelector(sel(if (aspect43) Size(960, 720) else Size(1280, 720)))
            Camera2Interop.Extender(pb).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
                ) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastTele < 250) return
                    val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                    val sens = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                    lastTele = now
                    lastExpNs = exp
                    lastIso = sens
                    val t = telemetry()
                    main.post { onTelemetry?.invoke(t) }
                }
            })
            val preview = pb.build().also { it.setSurfaceProvider(view.surfaceProvider) }

            val ic = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setJpegQuality(92)
                .setFlashMode(flashMode)
                .setResolutionSelector(sel(if (aspect43) Size(2560, 1920) else Size(2560, 1440)))
                .build()
            imageCapture = ic

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(320, 240), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build().also { it.setAnalyzer(analysisExecutor, ::analyze) }

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, ic, analysis
                )
            } catch (e: Exception) {
                return@addListener
            }
            readCaps()
            applyManual()
            onReady(caps)
        }, ContextCompat.getMainExecutor(ctx))
    }

    private fun readCaps() {
        val c = camera ?: return
        val i = Camera2CameraInfo.from(c.cameraInfo)
        val capArr = i.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val isoR = i.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expR = i.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val manual = capArr?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true &&
            isoR != null && expR != null
        caps = Caps(
            manual, isoR, expR,
            i.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            i.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet() ?: emptySet(),
            i.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
        )
    }

    // ---------- analysis: 64-bin RGB + luma histogram, ~5 fps ----------
    private fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastHist < 200) return
            lastHist = now
            val plane = image.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val r = IntArray(64); val g = IntArray(64); val b = IntArray(64); val l = IntArray(64)
            var y = 0
            while (y < image.height) {
                var x = 0
                while (x < image.width) {
                    val o = y * rs + x * ps
                    val rr = buf.get(o).toInt() and 255
                    val gg = buf.get(o + 1).toInt() and 255
                    val bb = buf.get(o + 2).toInt() and 255
                    r[rr shr 2]++; g[gg shr 2]++; b[bb shr 2]++
                    l[(rr * 77 + gg * 150 + bb * 29) shr 10]++
                    x += 4
                }
                y += 4
            }
            main.post { onHistogram?.invoke(arrayOf(r, g, b, l)) }
        } finally {
            image.close()
        }
    }

    // ---------- AUTO controls ----------
    fun setFlash(mode: Int, torch: Boolean) {
        flashMode = mode
        imageCapture?.flashMode = mode
        camera?.cameraControl?.enableTorch(torch)
    }

    fun zoom(scale: Float) {
        val c = camera ?: return
        val z = c.cameraInfo.zoomState.value ?: return
        c.cameraControl.setZoomRatio((z.zoomRatio * scale).coerceIn(z.minZoomRatio, z.maxZoomRatio))
    }

    fun tapFocus(x: Float, y: Float, view: PreviewView) {
        val c = camera ?: return
        val p = view.meteringPointFactory.createPoint(x, y)
        val a = FocusMeteringAction.Builder(p, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS).build()
        c.cameraControl.startFocusAndMetering(a)
        if (manualFocus) { manualFocus = false; applyManual() }
    }

    /** fraction in [-1,1] -> EV index. Returns label. */
    fun setEv(f: Float): String {
        val c = camera ?: return "EV 0.0"
        val st = c.cameraInfo.exposureState
        if (!st.isExposureCompensationSupported) return "EV 0.0"
        val r = st.exposureCompensationRange
        val idx = (if (f >= 0) f * r.upper else f * -r.lower).roundToInt()
        c.cameraControl.setExposureCompensationIndex(idx)
        return String.format(Locale.US, "EV %+.1f", idx * st.exposureCompensationStep.toFloat())
    }

    // ---------- PRO controls (Camera2Interop) ----------
    fun setProMode(on: Boolean) { proMode = on; applyManual() }
    fun setIso(v: Int) { iso = v; applyManual() }
    fun setExposureNs(v: Long) { expNs = v; applyManual() }
    fun setFocusDiopter(v: Float) { focusDiopter = v; manualFocus = true; applyManual() }
    fun setWb(w: Wb) { wb = w; applyManual() }

    private fun applyManual() {
        val c = camera ?: return
        val cc = Camera2CameraControl.from(c.cameraControl)
        if (!proMode) { cc.clearCaptureRequestOptions(); return }
        val b = CaptureRequestOptions.Builder()
        if (caps.manualSensor) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(expNs, 33_333_333L))
        }
        if (caps.minFocusDiopter > 0f && manualFocus) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopter)
        }
        if (caps.awbModes.contains(wb.mode)) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wb.mode)
        }
        cc.setCaptureRequestOptions(b.build())
    }

    // ---------- capture ----------
    fun capture(file: File, done: (Boolean) -> Unit) {
        val ic = imageCapture ?: return done(false)
        ic.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(ctx),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) = done(true)
                override fun onError(e: ImageCaptureException) = done(false)
            })
    }

    fun telemetry(): String {
        val ap = caps.aperture?.let { String.format(Locale.US, "F/%.1f", it) } ?: "F/--"
        val k = if (proMode && wb != Wb.AUTO) "${wb.kelvin}K" else "AWB"
        val i = if (lastIso > 0) lastIso.toString() else "--"
        return "$ap  •  ${fmtShutter(lastExpNs)}  •  ISO $i  •  $k"
    }

    fun release() { analysisExecutor.shutdown() }

    companion object {
        fun fmtShutter(ns: Long): String = when {
            ns <= 0L -> "--"
            ns >= 900_000_000L -> String.format(Locale.US, "%.1fs", ns / 1e9)
            else -> "1/${(1e9 / ns).roundToInt()}s"
        }
    }
}
