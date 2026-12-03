package com.cvfollow.android.record

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import com.cvfollow.android.calibration.BodyProfile
import com.cvfollow.android.tracking.UpdateResult
import com.cvfollow.android.vision.Kp
import com.cvfollow.android.vision.PoseFrameResult
import java.io.File
import java.util.Locale

/**
 * Records what the app sees AND what it computed: each analysed camera frame, turned upright,
 * with the skeleton, tag outlines and a panel of numbers drawn on top, encoded to H.264 MP4.
 *
 * Frames are drawn on a Canvas from the encoder's input Surface on a background thread. If that
 * thread is still busy with the previous frame, the new one is dropped (analysis never waits).
 * Saved to Movies/CVFollow/<name>.mp4 (Android 10+) or the app's files/videos folder.
 */
class OverlayVideoRecorder(
    private val context: Context,
    val name: String,
    /** Called once on the recorder thread when the file is finished: where it went, or the error. */
    private val onFinished: (String) -> Unit,
) {
    private val thread = HandlerThread("overlay-video").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var busy = false
    @Volatile private var finishing = false

    @Volatile var framesWritten = 0; private set
    @Volatile var framesDropped = 0; private set

    // Recorder-thread state.
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxerStarted = false
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var location = ""
    private var error: String? = null
    private val info = MediaCodec.BufferInfo()

    /**
     * Hands over one frame. [bitmap] is the camera frame in SENSOR orientation (ImageProxy.toBitmap());
     * the recorder owns and recycles it. [videoT] = seconds since the first recorded frame (also in CSV).
     */
    fun offer(bitmap: Bitmap, r: PoseFrameResult, profile: BodyProfile?, tNs: Long, videoT: Double) {
        if (finishing || busy || error != null) {
            bitmap.recycle()
            framesDropped++
            return
        }
        busy = true
        handler.post {
            try {
                drawFrame(bitmap, r, profile, tNs, videoT)
                framesWritten++
            } catch (e: Exception) {
                error = "Recording failed: ${e.message}"
            } finally {
                bitmap.recycle()
                busy = false
            }
        }
    }

    /** Stops: finishes the file on the recorder thread, then [onFinished] is called. */
    fun finish() {
        if (finishing) return
        finishing = true
        handler.post {
            val msg = try {
                finishFile()
            } catch (e: Exception) {
                "Recording failed while saving: ${e.message}"
            }
            onFinished(error ?: msg)
            thread.quitSafely()
        }
    }

    // ---------------------------------------------------------------- encoder

    private fun start(width: Int, height: Int) {
        val w = width and 1.inv() // H.264 wants even sizes
        val h = height and 1.inv()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30) // nominal; real timing comes from the Surface
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = c.createInputSurface()
        c.start()
        codec = c
        muxer = openMuxer()
    }

    private fun openMuxer(): MediaMuxer {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CVFollow")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val u = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Couldn't create the video in Movies/CVFollow")
            uri = u
            val fd = context.contentResolver.openFileDescriptor(u, "rw")
                ?: throw IllegalStateException("Couldn't open the video file")
            pfd = fd
            location = "Movies/CVFollow/$name.mp4"
            return MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        val dir = File(context.getExternalFilesDir(null), "videos").apply { mkdirs() }
        val file = File(dir, "$name.mp4")
        location = file.absolutePath
        return MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    /** Moves encoded data from the codec to the file. [endOfStream]: wait until everything is out. */
    private fun drain(endOfStream: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return
        if (endOfStream) c.signalEndOfInputStream()
        var idle = 0
        while (true) {
            val idx = c.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++idle > 200) return // ~2 s max wait at the end
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = m.addTrack(c.outputFormat)
                    m.start()
                    muxerStarted = true
                }
                idx >= 0 -> {
                    val buf = c.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (buf != null && info.size > 0 && muxerStarted) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        m.writeSampleData(track, buf, info)
                    }
                    c.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun finishFile(): String {
        if (codec == null) {
            return "No frames recorded"
        }
        drain(endOfStream = true)
        codec?.stop()
        codec?.release()
        surface?.release()
        val wrote = muxerStarted && framesWritten > 0
        if (muxerStarted) muxer?.stop()
        muxer?.release()
        pfd?.close()
        uri?.let { u ->
            if (wrote) {
                context.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } else {
                context.contentResolver.delete(u, null, null)
            }
        }
        return if (wrote) "Saved $location ($framesWritten frames, $framesDropped dropped)" else "No frames recorded"
    }

    // ---------------------------------------------------------------- drawing

    private val bgPaint = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 230, 118); style = Paint.Style.STROKE; strokeWidth = 4f
    }
    private val legPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 215, 64); strokeWidth = 6f }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(64, 196, 255); strokeWidth = 4f }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private fun drawFrame(bmp: Bitmap, r: PoseFrameResult, prof: BodyProfile?, tNs: Long, videoT: Double) {
        val rot = ((r.rotationDegrees % 360) + 360) % 360
        val upW = if (rot == 90 || rot == 270) bmp.height else bmp.width
        val upH = if (rot == 90 || rot == 270) bmp.width else bmp.height
        if (codec == null) start(upW, upH)
        val s = surface ?: return

        val c = s.lockHardwareCanvas()
        try {
            c.drawColor(Color.BLACK)
            // Everything camera-related is drawn in SENSOR coordinates through this matrix
            // (same sensor→upright map as the on-screen overlays).
            c.save()
            c.concat(sensorToUpright(rot, bmp.width.toFloat(), bmp.height.toFloat()))
            c.drawBitmap(bmp, 0f, 0f, null)
            drawTags(c, r)
            drawSkeleton(c, r)
            c.restore()
            drawPanel(c, r, prof, tNs, videoT, upH)
        } finally {
            s.unlockCanvasAndPost(c)
        }
        drain(endOfStream = false)
    }

    private fun drawTags(c: Canvas, r: PoseFrameResult) {
        r.tags.forEach { d ->
            val p = Path().apply {
                moveTo(d.corners[0], d.corners[1])
                for (i in 1 until 4) lineTo(d.corners[2 * i], d.corners[2 * i + 1])
                close()
            }
            c.drawPath(p, tagPaint)
        }
    }

    private fun drawSkeleton(c: Canvas, r: PoseFrameResult) {
        val kp = r.keypoints
        if (kp.size < Kp.COUNT) return
        val minScore = 0.3f
        Kp.EDGES.forEach { (a, b) ->
            if (kp[a].score >= minScore && kp[b].score >= minScore) {
                val leg = a >= Kp.L_HIP && b >= Kp.L_HIP
                c.drawLine(kp[a].x, kp[a].y, kp[b].x, kp[b].y, if (leg) legPaint else bodyPaint)
            }
        }
        kp.forEach { if (it.score >= minScore) c.drawCircle(it.x, it.y, 5f, dotPaint) }
    }

    private fun drawPanel(c: Canvas, r: PoseFrameResult, prof: BodyProfile?, tNs: Long, videoT: Double, h: Int) {
        fun m(v: Double?) = v?.let { "%.2f m".format(Locale.US, it) } ?: "–"
        fun tag(u: UpdateResult?) = when (u) {
            UpdateResult.REJECTED -> "  REJECTED"
            UpdateResult.INITIALIZED -> "  init"
            else -> ""
        }
        val cal = r.calibration
        val lines = buildList {
            add("video %.2f s   t_ns %d   %.1f Hz".format(Locale.US, videoT, tNs, r.rateHz))
            add(
                "FILTERED ${m(r.zFilteredM)}" +
                    (r.zSigmaM?.let { " ±%.2f".format(Locale.US, it) } ?: "") +
                    (r.vFilteredMps?.let { "  %+.2f m/s".format(Locale.US, it) } ?: ""),
            )
            add("hip Z ${m(r.zHipM)}${tag(r.hipUpdate)}   thigh Z ${m(r.zThighM)}${tag(r.thighUpdate)}")
            add(
                "tag Z ${m(r.tagDepthM)}" + (r.tagYawDeg?.let { "  yaw %.0f°".format(Locale.US, it) } ?: ""),
            )
            r.leg?.let { leg ->
                add(
                    "score hip %.2f thigh %.2f   knee %s".format(
                        Locale.US, leg.hipScore, leg.thighScore,
                        leg.kneeAngleDeg?.let { "%.0f°".format(Locale.US, it) } ?: "–",
                    ),
                )
            }
            add(
                prof?.let { p ->
                    "profile hip %.3f m  thigh %s".format(
                        Locale.US, p.hipWidthM, p.thighM?.let { "%.3f m".format(Locale.US, it) } ?: "–",
                    )
                } ?: "profile: not calibrated",
            )
            r.ownerState?.let { os ->
                add(
                    "owner ${os.name}" + (r.ownerSimilarity?.let { " %.2f".format(Locale.US, it) } ?: "") +
                        "   bearing " + (r.bearingDeg?.let { "%+.0f°".format(Locale.US, it) } ?: "–"),
                )
                add(
                    "${r.followState?.name ?: "–"}  v %+.2f  w %+.2f  %s".format(
                        Locale.US, r.cmdV, r.cmdW, if (r.armed) "MOTORS" else "shadow",
                    ),
                )
            }
            if (cal.active) {
                add("CALIBRATING hip ${cal.hipSamples} thigh ${cal.thighSamples} · ${cal.lastReject ?: "sample taken"}")
            }
        }
        val size = (h / 26f).coerceAtLeast(16f)
        textPaint.textSize = size
        val pad = size * 0.4f
        val width = lines.maxOf { textPaint.measureText(it) } + 2 * pad
        val height = lines.size * size * 1.2f + 2 * pad
        c.drawRect(0f, 0f, width, height, bgPaint)
        lines.forEachIndexed { i, line ->
            textPaint.color = if (line.startsWith("FILTERED")) Color.rgb(105, 240, 174) else Color.WHITE
            c.drawText(line, pad, pad + (i + 1) * size * 1.2f - size * 0.25f, textPaint)
        }
    }

    private companion object {
        /** Sensor → upright as a Matrix: rotate clockwise by [rot], then shift back into view. */
        fun sensorToUpright(rot: Int, w: Float, h: Float) = Matrix().apply {
            when (rot) {
                90 -> { postRotate(90f); postTranslate(h, 0f) }
                180 -> { postRotate(180f); postTranslate(w, h) }
                270 -> { postRotate(270f); postTranslate(0f, w) }
            }
        }
    }
}
