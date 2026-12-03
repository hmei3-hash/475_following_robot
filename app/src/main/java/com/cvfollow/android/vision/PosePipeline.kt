package com.cvfollow.android.vision

import android.content.Context
import androidx.camera.core.ImageProxy
import com.cvfollow.android.calibration.BodyCalibrator
import com.cvfollow.android.calibration.BodyProfile
import com.cvfollow.android.calibration.CalibrationStatus
import com.cvfollow.android.calibration.TagObservation
import com.cvfollow.android.record.OverlayVideoRecorder
import com.cvfollow.android.tracking.DistanceKalman
import com.cvfollow.android.tracking.UpdateResult
import com.cvfollow.android.follow.FollowController
import com.cvfollow.android.follow.FollowInput
import com.cvfollow.android.follow.FollowParams
import com.cvfollow.android.follow.FollowState
import com.cvfollow.android.follow.OwnerState
import com.cvfollow.android.follow.OwnerVerifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything known after one frame. Depths are along the optical axis, metres. */
data class PoseFrameResult(
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val rotationDegrees: Int = 0,
    /** Sensor-frame pixels, as in the image (distorted), for drawing. */
    val keypoints: List<Keypoint> = emptyList(),
    val tags: List<TagDetection> = emptyList(),
    val leg: LegMeasure? = null,
    /** The tag used as ground truth this frame (best one), and its depth/yaw. */
    val tagDepthM: Double? = null,
    val tagYawDeg: Double? = null,
    /** Depth from hip width / thigh length using the saved profile. */
    val zHipM: Double? = null,
    val zThighM: Double? = null,
    val hipUpdate: UpdateResult? = null,
    val thighUpdate: UpdateResult? = null,
    /** Kalman output; null when not valid. */
    val zFilteredM: Double? = null,
    val zSigmaM: Double? = null,
    val vFilteredMps: Double? = null,
    val calibration: CalibrationStatus = CalibrationStatus(),
    val poseMs: Float = 0f,
    val tagMs: Float = 0f,
    val rateHz: Float = 0f,
    val logFile: String? = null,
    val error: String? = null,
    // ---- Follow mode (null/empty when it's off)
    val ownerState: OwnerState? = null,
    val ownerSimilarity: Double? = null,
    val enrollCount: Int = 0,
    val gallerySize: Int = 0,
    val reidMs: Float = 0f,
    /** Model shapes, or why ReID isn't available. */
    val reidInfo: String? = null,
    /** + = person right of centre, degrees. */
    val bearingDeg: Double? = null,
    val followState: FollowState? = null,
    val cmdV: Double = 0.0,
    val cmdW: Double = 0.0,
    /** Commands are going to the motors (not shadow mode). */
    val armed: Boolean = false,
)

/**
 * Per frame: AprilTag (optional) + MoveNet → undistort leg keypoints → hip width / thigh in
 * normalised units → (calibrating) samples against the tag depth, or (calibrated) depth via the
 * profile → Kalman. Call [process] on the camera analysis thread; settings from any thread.
 */
class PosePipeline(private val context: Context) : AutoCloseable {
    private val _result = MutableStateFlow(PoseFrameResult())
    val result: StateFlow<PoseFrameResult> = _result.asStateFlow()

    private val tagDetector = AprilTagDetector()
    private var moveNet: MoveNet? = null
    private var moveNetError: String? = null
    private val kalman = DistanceKalman()
    val calibrator = BodyCalibrator()

    @Volatile var intrinsicsProvider: (Int, Int) -> Intrinsics = { w, h ->
        val f = w / 2.0 / kotlin.math.tan(Math.toRadians(35.0))
        Intrinsics(f, f, w / 2.0, h / 2.0)
    }
    var tagSettings: DetectorSettings
        get() = tagDetector.settings
        set(value) { tagDetector.settings = value }
    @Volatile var tagSizeMeters = 0.15
    @Volatile var tagOffsetM = 0.08
    @Volatile var profile: BodyProfile? = null
    /** Run AprilTag every frame (always on while calibrating). Costs ~10-30 ms/frame. */
    @Volatile var runTags = true
    @Volatile var minKeypointScore = 0.4f
    /** Measurement noise, as a fraction of depth, at keypoint score 1. */
    @Volatile var hipRelSigma = 0.06
    @Volatile var thighRelSigma = 0.08
    private var recorder: OverlayVideoRecorder? = null
    /** Camera timestamp of the first recorded frame; -1 = none yet. */
    private var videoStartNs = -1L

    /** Name of the video being recorded, or null. */
    private val _recording = MutableStateFlow<String?>(null)
    val recording: StateFlow<String?> = _recording.asStateFlow()

    /** Where the last video was saved, or what went wrong. */
    private val _recordingMessage = MutableStateFlow<String?>(null)
    val recordingMessage: StateFlow<String?> = _recordingMessage.asStateFlow()

    @Volatile private var closed = false
    @Volatile private var wantLog = false
    private var log: BufferedWriter? = null
    private var logName: String? = null
    /** Video the open CSV was created for (null = opened by the Log CSV switch). */
    private var logForVideo: String? = null

    private var windowStartNs = 0L
    private var framesInWindow = 0
    private var rateHz = 0f

    fun setLogging(on: Boolean) {
        wantLog = on
    }

    fun resetFilter() = synchronized(kalman) { kalman.reset() }

    /**
     * Starts recording the camera view WITH the skeleton and numbers drawn in. A CSV with the
     * same name is written alongside (its video_t column = time in the video), unless Log CSV
     * already has one open, in which case that file gets the video columns.
     */
    fun startRecording() {
        synchronized(frameLock) {
            if (recorder != null || closed) return
            val name = "pose-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            recorder = OverlayVideoRecorder(context, name) { msg -> _recordingMessage.value = msg }
            videoStartNs = -1L
            _recordingMessage.value = null
            _recording.value = name
        }
    }

    fun stopRecording() {
        synchronized(frameLock) {
            recorder?.finish()
            recorder = null
            _recording.value = null
        }
    }

    /** Held for a whole frame, and by [close], so the models are never closed mid-frame. */
    private val frameLock = Any()

    // ------------------------------------------------------------------ follow mode
    /** Load ReID and check the owner every frame or few. Set by the Follow screen. */
    @Volatile var followMode = false
    /** Controller may produce motion (otherwise it outputs OFF / zeros). */
    @Volatile var followEnabled = false
    /** Where commands go. null = shadow mode: computed and shown, never sent. */
    @Volatile var commandSink: ((Float, Float) -> Unit)? = null
    /** Re-check the owner every this many frames while the track is unbroken. */
    @Volatile var reidEvery = 3
    @Volatile var followParams: FollowParams = FollowParams()

    private val owner = OwnerVerifier()
    private val follow = FollowController()
    private var reid: ReidEmbedder? = null
    private var reidError: String? = null
    private var framesSinceCheck = 0
    private var missingFrames = 0
    private var lastBox: PersonBox? = null

    fun startEnroll() = synchronized(frameLock) { owner.startEnroll() }
    fun cancelEnroll() = synchronized(frameLock) { owner.cancelEnroll() }

    /** Ends enrolment; saves the gallery to [file] if it was kept. */
    fun finishEnroll(file: java.io.File): Boolean = synchronized(frameLock) {
        owner.finishEnroll().also { if (it) owner.save(file) }
    }

    fun loadOwner(file: java.io.File) = synchronized(frameLock) {
        try { owner.load(file) } catch (_: Exception) { owner.clear() }
    }

    fun clearOwner(file: java.io.File) = synchronized(frameLock) {
        owner.clear()
        file.delete()
    }

    fun setOwnerThresholds(accept: Double, reject: Double) = synchronized(frameLock) {
        owner.acceptSim = accept
        owner.rejectSim = reject
    }

    fun setReidNormalization(n: ReidNormalization) {
        reid?.normalization = n
        pendingNormalization = n
    }

    @Volatile private var pendingNormalization = ReidNormalization.ZERO_ONE

    /**
     * Track continuity (OUR LOGIC): has the crop jumped to what may be another person?
     * Missing for ≥3 frames, a centre jump > half the box height, or a size change beyond
     * 0.7–1.4× all count as broken, after which the owner must be re-verified.
     */
    private fun trackBroken(box: PersonBox?): Boolean {
        if (box == null) {
            missingFrames++
            if (missingFrames >= 3) lastBox = null
            return missingFrames == 3
        }
        val prev = lastBox
        lastBox = box
        missingFrames = 0
        if (prev == null) return true // (re)appeared: could be anyone
        val dx = (box.left + box.right) / 2 - (prev.left + prev.right) / 2
        val dy = (box.top + box.bottom) / 2 - (prev.top + prev.bottom) / 2
        val jump = kotlin.math.hypot(dx, dy) > 0.5f * prev.height
        val ratio = box.height / prev.height
        return jump || ratio < 0.7f || ratio > 1.4f
    }

    fun process(image: ImageProxy) {
        synchronized(frameLock) { processLocked(image) }
    }

    private fun processLocked(image: ImageProxy) {
        if (closed) return
        val net = moveNet ?: try {
            MoveNet(context).also { moveNet = it }
        } catch (e: Exception) {
            moveNetError = "MoveNet failed to load: ${e.message}"
            _result.value = PoseFrameResult(error = moveNetError)
            return
        }
        val tNs = image.imageInfo.timestamp
        val p = image.planes
        val frame = YuvFrame(
            image.width, image.height, image.imageInfo.rotationDegrees,
            p[0].buffer, p[0].rowStride, p[0].pixelStride,
            p[1].buffer, p[1].rowStride, p[1].pixelStride,
            p[2].buffer, p[2].rowStride, p[2].pixelStride,
        )
        val k = intrinsicsProvider(image.width, image.height)

        // 1. AprilTag (ground truth for calibration and for checking the estimate).
        val t0 = System.nanoTime()
        val calibrating = calibrator.status().active
        val tags = if ((runTags || calibrating) && p[0].pixelStride == 1) {
            try {
                tagDetector.detect(p[0].buffer, image.width, image.height, p[0].rowStride, k, tagSizeMeters)
            } catch (e: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val best = tags.filter { it.tz.isFinite() }.maxByOrNull { it.decisionMargin }

        // 2. MoveNet.
        val t1 = System.nanoTime()
        val (keypoints, _) = net.detect(frame)
        val t2 = System.nanoTime()

        // 3. Undistort all keypoints, then normalise.
        val norm = undistortAndNormalize(keypoints, k)
        val leg = BodyGeometry.measure(norm, minKeypointScore)

        // 4. Calibration sample.
        val tagObs = best?.let {
            TagObservation(
                depthM = it.tz.toDouble(),
                yawDeg = it.bearing(image.imageInfo.rotationDegrees).tagYawDeg.toDouble(),
                hamming = it.hamming,
                decisionMargin = it.decisionMargin,
                // Tag centre is already undistorted by the native detector.
                centerX = (it.centerX - k.cx) / k.fx,
                centerY = (it.centerY - k.cy) / k.fy,
            )
        }
        calibrator.offer(tagObs, leg, tagOffsetM)

        // 5. Depth from the profile, then Kalman.
        val prof = profile
        val zHip = prof?.let { leg.hipNorm?.let { n -> BodyGeometry.depthFrom(it.hipWidthM, n) } }
        val zThigh = prof?.thighM?.let { t -> leg.thighNorm?.let { n -> BodyGeometry.depthFrom(t, n) } }
        var hipUpd: UpdateResult? = null
        var thighUpd: UpdateResult? = null
        var filtered: Triple<Double, Double, Double>? = null
        synchronized(kalman) {
            kalman.predict(tNs)
            // Nearer estimate first: it's the more trustworthy one (see DistanceKalman doc).
            val meas = listOfNotNull(
                zHip?.let { Triple(it, hipRelSigma * it / leg.hipScore, true) },
                zThigh?.let { Triple(it, thighRelSigma * it / leg.thighScore, false) },
            ).sortedBy { it.first }
            for ((z, sigma, isHip) in meas) {
                val r = kalman.update(z, sigma, tNs)
                if (isHip) hipUpd = r else thighUpd = r
            }
            filtered = if (kalman.isValid(tNs)) Triple(kalman.z, kalman.zSigma, kalman.v) else null
        }

        // 6. Follow mode: owner check + control.
        var reidMs = 0f
        var bearing: Double? = null
        var followOut: com.cvfollow.android.follow.FollowOutput? = null
        val sink = commandSink
        if (followMode) {
            val emb = reid ?: if (reidError == null) {
                try {
                    ReidEmbedder(context).also { it.normalization = pendingNormalization; reid = it }
                } catch (e: Exception) {
                    reidError = "ReID model not loaded: ${e.message}"
                    null
                }
            } else {
                null
            }
            val box = ReidEmbedder.personBox(frame, keypoints, emb?.let { it.inW.toFloat() / it.inH } ?: 0.5f)
            if (trackBroken(box)) owner.trackBroken()
            if (emb != null && box != null) {
                val due = owner.isEnrolling || owner.state != OwnerState.VERIFIED || ++framesSinceCheck >= reidEvery
                if (due) {
                    val r0 = System.nanoTime()
                    val e = emb.embed(frame, box)
                    reidMs = (System.nanoTime() - r0) / 1e6f
                    framesSinceCheck = 0
                    if (owner.isEnrolling) owner.addEnroll(e) else owner.check(e)
                }
            }
            bearing = BodyGeometry.bodyCenter(norm, minKeypointScore)
                ?.let { BodyGeometry.horizontalBearingDeg(it.x, it.y, image.imageInfo.rotationDegrees) }
            follow.params = followParams
            followOut = follow.update(
                FollowInput(
                    tNs = tNs,
                    enabled = followEnabled && !owner.isEnrolling,
                    ownerVerified = owner.state == OwnerState.VERIFIED,
                    distanceM = filtered?.first,
                    bearingDeg = bearing,
                ),
            )
            sink?.invoke(followOut.v.toFloat(), followOut.w.toFloat())
        }

        // 7. Rate.
        val end = System.nanoTime()
        if (windowStartNs == 0L) windowStartNs = end
        framesInWindow++
        if (end - windowStartNs >= 1_000_000_000L) {
            rateHz = framesInWindow * 1e9f / (end - windowStartNs)
            framesInWindow = 0
            windowStartNs = end
        }

        val result = PoseFrameResult(
            frameWidth = image.width,
            frameHeight = image.height,
            rotationDegrees = image.imageInfo.rotationDegrees,
            keypoints = keypoints,
            tags = tags,
            leg = leg,
            tagDepthM = tagObs?.depthM,
            tagYawDeg = tagObs?.yawDeg,
            zHipM = zHip,
            zThighM = zThigh,
            hipUpdate = hipUpd,
            thighUpdate = thighUpd,
            zFilteredM = filtered?.first,
            zSigmaM = filtered?.second,
            vFilteredMps = filtered?.third,
            calibration = calibrator.status(),
            poseMs = (t2 - t1) / 1e6f,
            tagMs = (t1 - t0) / 1e6f,
            rateHz = rateHz,
            logFile = logName,
            ownerState = if (followMode) owner.state else null,
            ownerSimilarity = if (followMode) owner.lastSimilarity else null,
            enrollCount = owner.enrollCount,
            gallerySize = owner.gallerySize,
            reidMs = reidMs,
            reidInfo = reidError ?: reid?.description,
            bearingDeg = bearing,
            followState = followOut?.state,
            cmdV = followOut?.v ?: 0.0,
            cmdW = followOut?.w ?: 0.0,
            armed = followMode && sink != null,
        )
        writeLog(tNs, result)
        recorder?.let { rec ->
            // Convert while the ImageProxy is still open; drawing/encoding happens on the recorder thread.
            rec.offer(image.toBitmap(), result, prof, tNs, videoT(tNs))
        }
        _result.value = result
    }

    private fun undistortAndNormalize(kps: List<Keypoint>, k: Intrinsics): List<NormPoint> {
        val xy = FloatArray(kps.size * 2)
        kps.forEachIndexed { i, p -> xy[2 * i] = p.x; xy[2 * i + 1] = p.y }
        val und = if (k.distortion.any { it != 0.0 }) {
            AprilTagNative.undistortPoints(xy, k.fx, k.fy, k.cx, k.cy, k.distortion)
        } else {
            xy
        }
        return kps.mapIndexed { i, p -> BodyGeometry.normalize(und[2 * i], und[2 * i + 1], p.score, k) }
    }

    /** CSV in Android/data/<app>/files/pose-logs/. Opened/closed on the analysis thread. */
    /** Seconds since the first recorded frame (the first call while recording starts the clock). */
    private fun videoT(tNs: Long): Double {
        if (videoStartNs < 0) videoStartNs = tNs
        return (tNs - videoStartNs) / 1e9
    }

    private fun writeLog(tNs: Long, r: PoseFrameResult) {
        val rec = recorder
        val want = wantLog || rec != null
        // A CSV opened only for an earlier recording must not continue into a new one.
        if (log != null && !wantLog && logForVideo != rec?.name) {
            log?.close()
            log = null
            logName = null
        }
        if (want && log == null) {
            logForVideo = if (wantLog) null else rec?.name
            val dir = File(context.getExternalFilesDir(null), "pose-logs").apply { mkdirs() }
            val name = (rec?.name ?: "pose-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())) + ".csv"
            log = File(dir, name).bufferedWriter().also {
                it.write(
                    "t_ns,rot,tag_z,tag_yaw,hip_norm,hip_score,thigh_norm,thigh_score,knee_deg," +
                        "z_hip,z_thigh,hip_upd,thigh_upd,kf_z,kf_sigma,kf_v,pose_ms,tag_ms," +
                        "profile_hip_m,profile_thigh_m,tag_offset_m,video,video_t," +
                        "owner_state,owner_sim,bearing_deg,follow_state,v_cmd,w_cmd,armed\n",
                )
            }
            logName = name
        } else if (!want && log != null) {
            log?.close()
            log = null
            logName = null
        }
        val w = log ?: return
        fun f(v: Double?) = v?.let { "%.4f".format(Locale.US, it) } ?: ""
        val leg = r.leg
        val prof = profile
        w.write(
            listOf(
                tNs.toString(), r.rotationDegrees.toString(), f(r.tagDepthM), f(r.tagYawDeg),
                f(leg?.hipNorm), "%.3f".format(Locale.US, leg?.hipScore ?: 0f),
                f(leg?.thighNorm), "%.3f".format(Locale.US, leg?.thighScore ?: 0f), f(leg?.kneeAngleDeg),
                f(r.zHipM), f(r.zThighM), r.hipUpdate?.name ?: "", r.thighUpdate?.name ?: "",
                f(r.zFilteredM), f(r.zSigmaM), f(r.vFilteredMps),
                "%.1f".format(Locale.US, r.poseMs), "%.1f".format(Locale.US, r.tagMs),
                f(prof?.hipWidthM), f(prof?.thighM), f(tagOffsetM),
                // video_t: seconds into the video; also printed on every video frame.
                rec?.name ?: "", if (rec != null) f(videoT(tNs)) else "",
                r.ownerState?.name ?: "", f(r.ownerSimilarity), f(r.bearingDeg), r.followState?.name ?: "",
                f(r.cmdV), f(r.cmdW), if (r.armed) "1" else "0",
            ).joinToString(",") + "\n",
        )
    }

    /** Call when the camera stops (screen closed). Safe to call from any thread after frames stop. */
    override fun close() {
        synchronized(frameLock) {
            closed = true
            commandSink = null
            reid?.close()
            reid = null
            recorder?.finish()
            recorder = null
            _recording.value = null
            tagDetector.close()
            moveNet?.close()
            moveNet = null
            log?.close()
            log = null
        }
    }
}
