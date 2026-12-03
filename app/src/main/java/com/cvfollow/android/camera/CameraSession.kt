package com.cvfollow.android.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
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
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import kotlin.math.abs

/** Measured from the frames analysis receives. */
data class FrameStats(
    val fps: Float = 0f,
    val width: Int = 0,
    val height: Int = 0,
    val rotationDegrees: Int = 0,
    /** Average brightness, 0-255. */
    val meanLuma: Float = 0f,
    /** Edge contrast in the centre of the frame. Higher = sharper; compare values, not absolutes. */
    val sharpness: Float = 0f,
)

/** What the camera reports it actually used for recent frames. */
data class CaptureStats(
    val focusDistanceDiopters: Float? = null,
    val afState: String? = null,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val aperture: Float? = null,
    val focalLengthMm: Float? = null,
    val zoomRatio: Float? = null,
    val activePhysicalId: String? = null,
    val oisOn: Boolean? = null,
    val videoStabilizationOn: Boolean? = null,
)

/** A video recording in progress. */
data class RecordingInfo(
    /** File name without extension, e.g. "pose-20261202-181500". */
    val name: String,
    /** Where it is saved, for the user. */
    val location: String,
    /** SystemClock.elapsedRealtimeNanos() when recording actually started (camera frames use this clock). */
    val startNs: Long,
)

/**
 * Opens the camera with a [CameraConfig] and streams frames to a preview and to analysis.
 * Changing the camera, lens or resolution reopens the camera; everything else is applied live.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraSession(
    private val context: Context,
    /** Also bind a video use case so [startRecording] works. Costs a third camera stream. */
    private val withVideo: Boolean = false,
) {

    private val _frameStats = MutableStateFlow(FrameStats())
    val frameStats: StateFlow<FrameStats> = _frameStats.asStateFlow()

    private val _captureStats = MutableStateFlow(CaptureStats())
    val captureStats: StateFlow<CaptureStats> = _captureStats.asStateFlow()

    /** Camera2 id of the camera that is actually open. */
    private val _openCameraId = MutableStateFlow<String?>(null)
    val openCameraId: StateFlow<String?> = _openCameraId.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private val _recordingInfo = MutableStateFlow<RecordingInfo?>(null)
    /** Non-null while a video is being recorded. */
    val recordingInfo: StateFlow<RecordingInfo?> = _recordingInfo.asStateFlow()

    /** Last recording problem (or where the last video was saved). */
    private val _recordingMessage = MutableStateFlow<String?>(null)
    val recordingMessage: StateFlow<String?> = _recordingMessage.asStateFlow()
    private var boundKey: BindKey? = null

    /** True once a focus lock has been started on the current camera (FocusMode.LOCK). */
    private var focusLocked = false

    /** Called on the analysis thread for every frame, after stats are measured. For later stages. */
    @Volatile
    var frameListener: ((ImageProxy) -> Unit)? = null

    private data class BindKey(val cameraId: String?, val physicalId: String?, val w: Int, val h: Int)

    suspend fun provider(): ProcessCameraProvider =
        provider ?: ProcessCameraProvider.awaitInstance(context).also { provider = it }

    /** Opens or reconfigures the camera to match [config]. Call from the main thread. */
    suspend fun apply(owner: LifecycleOwner, previewView: PreviewView, config: CameraConfig) {
        val key = BindKey(
            config.cameraId, config.physicalCameraId, config.analysisWidth, config.analysisHeight,
        )
        if (key != boundKey || camera == null) {
            bind(owner, previewView, config)
            boundKey = if (camera != null) key else null
        }
        camera?.let { applyControls(it, config) }
    }

    /** In FocusMode.LOCK: autofocus again on the centre of the frame, then hold. */
    fun refocus() {
        camera?.let { startFocusLock(it) }
    }

    private fun startFocusLock(cam: Camera) {
        val centre = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
        val action = FocusMeteringAction.Builder(centre, FocusMeteringAction.FLAG_AF)
            .disableAutoCancel() // keep the lens where autofocus put it until told otherwise
            .build()
        cam.cameraControl.startFocusAndMetering(action)
        focusLocked = true
    }

    /**
     * Starts recording camera video (no audio) to Movies/CVFollow (Android 10+) or to the app's
     * files/videos folder. Returns false if video isn't available. Call from the main thread.
     */
    fun startRecording(name: String): Boolean {
        val vc = videoCapture ?: run {
            _recordingMessage.value = "Video not available with this camera setup"
            return false
        }
        if (recording != null) return true
        val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CVFollow")
            }
            val opts = MediaStoreOutputOptions.Builder(
                context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            ).setContentValues(values).build()
            vc.output.prepareRecording(context, opts) to "Movies/CVFollow/$name.mp4"
        } else {
            val dir = java.io.File(context.getExternalFilesDir(null), "videos").apply { mkdirs() }
            val file = java.io.File(dir, "$name.mp4")
            vc.output.prepareRecording(context, FileOutputOptions.Builder(file).build()) to file.absolutePath
        }
        val (prepared, location) = pending
        _recordingMessage.value = null
        recording = prepared.start(ContextCompat.getMainExecutor(context)) { event ->
            when (event) {
                is VideoRecordEvent.Start ->
                    _recordingInfo.value = RecordingInfo(name, location, SystemClock.elapsedRealtimeNanos())
                is VideoRecordEvent.Finalize -> {
                    _recordingInfo.value = null
                    recording = null
                    _recordingMessage.value = if (event.hasError()) {
                        "Recording error ${event.error}: ${event.cause?.message ?: ""}"
                    } else {
                        "Saved $location"
                    }
                }
                else -> Unit
            }
        }
        return true
    }

    /** Stops the recording; the file is finished asynchronously (see [recordingMessage]). */
    fun stopRecording() {
        recording?.stop()
        recording = null
    }

    fun release() {
        stopRecording()
        provider?.unbindAll()
        camera = null
        boundKey = null
        analysisExecutor.shutdown()
    }

    private suspend fun bind(owner: LifecycleOwner, previewView: PreviewView, config: CameraConfig) {
        val p = provider()
        stopRecording()
        p.unbindAll()
        camera = null
        videoCapture = null
        focusLocked = false

        val selector = config.cameraId?.let { id ->
            CameraSelector.Builder()
                .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == id } }
                .build()
        } ?: CameraSelector.DEFAULT_BACK_CAMERA

        val target = Size(config.analysisWidth, config.analysisHeight)
        val aspect = if (abs(target.width.toFloat() / target.height - 16f / 9f) < 0.05f) {
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        } else {
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }
        val analysisResolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspect)
            .setResolutionStrategy(
                ResolutionStrategy(target, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
            )
            // Put the exact requested size first if the camera offers it.
            .setResolutionFilter { sizes, _ -> sizes.filter { it == target } + sizes.filter { it != target } }
            .build()
        val previewResolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspect)
            .setResolutionStrategy(
                ResolutionStrategy(Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
            )
            .build()

        val previewBuilder = Preview.Builder().setResolutionSelector(previewResolution)
        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(analysisResolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        config.physicalCameraId?.let { pid ->
            Camera2Interop.Extender(previewBuilder).setPhysicalCameraId(pid)
            Camera2Interop.Extender(analysisBuilder).setPhysicalCameraId(pid)
        }
        Camera2Interop.Extender(analysisBuilder).setSessionCaptureCallback(captureCallback)

        val preview = previewBuilder.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = analysisBuilder.build().also { it.setAnalyzer(analysisExecutor, analyzer) }

        if (withVideo) {
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)),
                )
                .build()
            val videoBuilder = VideoCapture.Builder(recorder)
            config.physicalCameraId?.let { pid -> Camera2Interop.Extender(videoBuilder).setPhysicalCameraId(pid) }
            val video = videoBuilder.build()
            try {
                val cam = p.bindToLifecycle(owner, selector, preview, analysis, video)
                camera = cam
                videoCapture = video
                _openCameraId.value = Camera2CameraInfo.from(cam.cameraInfo).cameraId
                _error.value = null
                return
            } catch (e: Exception) {
                // Some phones can't run preview + analysis + video together: carry on without video.
                p.unbindAll()
                _recordingMessage.value = "Video not supported together with analysis: ${e.message}"
            }
        }

        try {
            val cam = p.bindToLifecycle(owner, selector, preview, analysis)
            camera = cam
            _openCameraId.value = Camera2CameraInfo.from(cam.cameraInfo).cameraId
            _error.value = null
        } catch (e: Exception) {
            _error.value = "Could not open camera: ${e.message}"
        }
    }

    private fun applyControls(cam: Camera, config: CameraConfig) {
        cam.cameraControl.setZoomRatio(config.zoomRatio)
        if (!config.manualExposure) {
            cam.cameraControl.setExposureCompensationIndex(config.exposureCompensation)
        }

        if (config.focusMode != FocusMode.LOCK && focusLocked) {
            cam.cameraControl.cancelFocusAndMetering()
            focusLocked = false
        }

        val o = CaptureRequestOptions.Builder()
        when (config.focusMode) {
            FocusMode.AUTO -> o.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            )
            FocusMode.MANUAL -> {
                o.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                o.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, config.focusDistanceDiopters)
            }
            // LOCK: leave the AF mode to CameraX, whose focus-and-metering call does the locking.
            FocusMode.LOCK -> Unit
        }
        if (config.manualExposure) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, config.exposureTimeNs)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, config.iso)
            o.setCaptureRequestOption(
                CaptureRequest.SENSOR_FRAME_DURATION, maxOf(config.exposureTimeNs, 33_333_333L),
            )
        }
        config.aperture?.let { o.setCaptureRequestOption(CaptureRequest.LENS_APERTURE, it) }
        if (config.stabilizationOff) {
            o.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
            o.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(o.build())

        if (config.focusMode == FocusMode.LOCK && !focusLocked) startFocusLock(cam)
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        private var lastPublish = 0L

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastPublish < 200) return
            lastPublish = now
            _captureStats.value = CaptureStats(
                focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                afState = result.get(CaptureResult.CONTROL_AF_STATE)?.let(::afStateName),
                exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                aperture = result.get(CaptureResult.LENS_APERTURE),
                focalLengthMm = result.get(CaptureResult.LENS_FOCAL_LENGTH),
                zoomRatio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    result.get(CaptureResult.CONTROL_ZOOM_RATIO)
                } else {
                    null
                },
                activePhysicalId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                } else {
                    null
                },
                oisOn = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
                    ?.let { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON },
                videoStabilizationOn = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
                    ?.let { it != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF },
            )
        }
    }

    private val analyzer = object : ImageAnalysis.Analyzer {
        private var windowStart = 0L
        private var framesInWindow = 0
        private var fps = 0f
        private var lastPublish = 0L

        override fun analyze(image: ImageProxy) {
            image.use {
                val now = SystemClock.elapsedRealtime()
                if (windowStart == 0L) windowStart = now
                framesInWindow++
                if (now - windowStart >= 1000) {
                    fps = framesInWindow * 1000f / (now - windowStart)
                    framesInWindow = 0
                    windowStart = now
                }
                if (now - lastPublish >= 250) {
                    lastPublish = now
                    val (mean, sharp) = measureLuma(image)
                    _frameStats.value = FrameStats(
                        fps, image.width, image.height, image.imageInfo.rotationDegrees, mean, sharp,
                    )
                }
                frameListener?.invoke(image)
            }
        }
    }

    private companion object {
        fun afStateName(s: Int) = when (s) {
            CameraMetadata.CONTROL_AF_STATE_INACTIVE -> "inactive"
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN -> "scanning"
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "focused"
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "unfocused"
            CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN -> "scanning"
            CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED -> "locked"
            CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "locked, unfocused"
            else -> "?"
        }

        /** Mean brightness of the whole frame and Laplacian variance (sharpness) of its centre. */
        fun measureLuma(image: ImageProxy): Pair<Float, Float> {
            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = image.width
            val h = image.height
            fun px(x: Int, y: Int) = buf.get(y * rowStride + x * pixelStride).toInt() and 0xFF

            val step = 4
            var sum = 0L
            var n = 0
            var lapSum = 0.0
            var lapSq = 0.0
            var m = 0
            var y = step
            while (y < h - step) {
                var x = step
                while (x < w - step) {
                    val c = px(x, y)
                    sum += c
                    n++
                    if (x > w / 4 && x < w * 3 / 4 && y > h / 4 && y < h * 3 / 4) {
                        val lap = 4 * c - px(x - 1, y) - px(x + 1, y) - px(x, y - 1) - px(x, y + 1)
                        lapSum += lap
                        lapSq += lap.toDouble() * lap
                        m++
                    }
                    x += step
                }
                y += step
            }
            val mean = if (n > 0) sum.toFloat() / n else 0f
            val lapMean = if (m > 0) lapSum / m else 0.0
            val variance = if (m > 0) lapSq / m - lapMean * lapMean else 0.0
            return mean to variance.toFloat()
        }
    }
}
