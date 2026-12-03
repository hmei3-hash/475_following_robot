package com.cvfollow.android.vision

import android.content.Context
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/** MoveNet's 17 keypoints (COCO order). Only the leg points are used for distance. */
object Kp {
    const val NOSE = 0
    const val L_SHOULDER = 5
    const val R_SHOULDER = 6
    const val L_HIP = 11
    const val R_HIP = 12
    const val L_KNEE = 13
    const val R_KNEE = 14
    const val L_ANKLE = 15
    const val R_ANKLE = 16
    const val COUNT = 17

    /** Pairs drawn as the skeleton overlay. */
    val EDGES = listOf(
        5 to 6, 5 to 7, 7 to 9, 6 to 8, 8 to 10, 5 to 11, 6 to 12, 11 to 12,
        11 to 13, 13 to 15, 12 to 14, 14 to 16, 0 to 1, 0 to 2, 1 to 3, 2 to 4,
    )
}

/**
 * One keypoint in SENSOR-frame pixels (same orientation as the YUV buffer and as [Intrinsics]),
 * still lens-distorted, exactly where it is in the image.
 */
data class Keypoint(val x: Float, val y: Float, val score: Float)

/** Square region of the UPRIGHT image fed to the model. May extend past the image (padded black). */
data class CropRegion(val centerX: Float, val centerY: Float, val size: Float)

/** A YUV_420_888 frame as delivered by CameraX, in sensor orientation. */
class YuvFrame(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val y: ByteBuffer, val yRowStride: Int, val yPixelStride: Int,
    val u: ByteBuffer, val uRowStride: Int, val uPixelStride: Int,
    val v: ByteBuffer, val vRowStride: Int, val vPixelStride: Int,
) {
    private val rot = ((rotationDegrees % 360) + 360) % 360

    /** Size of the frame once rotated upright. */
    val uprightWidth get() = if (rot == 90 || rot == 270) height else width
    val uprightHeight get() = if (rot == 90 || rot == 270) width else height

    /**
     * Upright → sensor coordinates. CameraX's rotationDegrees is how far to turn the sensor image
     * clockwise to make it upright; this is the inverse of that (and matches TagOverlay's map()).
     */
    fun uprightToSensorX(ux: Float, uy: Float): Float = when (rot) {
        90 -> uy
        180 -> width - ux
        270 -> width - uy
        else -> ux
    }

    fun uprightToSensorY(ux: Float, uy: Float): Float = when (rot) {
        90 -> height - ux
        180 -> height - uy
        270 -> ux
        else -> uy
    }

    /** Sensor → upright (same map as the on-screen overlays). */
    fun sensorToUprightX(sx: Float, sy: Float): Float = when (rot) {
        90 -> height - sy
        180 -> width - sx
        270 -> sy
        else -> sx
    }

    fun sensorToUprightY(sx: Float, sy: Float): Float = when (rot) {
        90 -> sx
        180 -> height - sy
        270 -> width - sx
        else -> sy
    }

    /** RGB (0xRRGGBB) at an UPRIGHT pixel, nearest neighbour; black outside the image. */
    fun rgbUpright(ux: Float, uy: Float): Int {
        if (ux < 0 || uy < 0 || ux >= uprightWidth || uy >= uprightHeight) return 0
        val sx = uprightToSensorX(ux, uy).toInt().coerceIn(0, width - 1)
        val sy = uprightToSensorY(ux, uy).toInt().coerceIn(0, height - 1)
        val yy = y.get(sy * yRowStride + sx * yPixelStride).toInt() and 0xFF
        val cx = sx / 2
        val cy = sy / 2
        val uu = (u.get(cy * uRowStride + cx * uPixelStride).toInt() and 0xFF) - 128
        val vv = (v.get(cy * vRowStride + cx * vPixelStride).toInt() and 0xFF) - 128
        val r = (yy + 1.402f * vv).toInt().coerceIn(0, 255)
        val g = (yy - 0.344136f * uu - 0.714136f * vv).toInt().coerceIn(0, 255)
        val b = (yy + 1.772f * uu).toInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }
}

/**
 * MoveNet SinglePose (Lightning or Thunder) on TFLite. Not thread-safe: call [detect] from one
 * thread (the camera analysis thread). Keeps a crop around the person between frames, as the
 * MoveNet authors recommend, so a small, far-away person still fills the model's input.
 */
class MoveNet(
    context: Context,
    assetName: String = "movenet_lightning.tflite",
    threads: Int = 4,
) : AutoCloseable {
    private val interpreter: Interpreter
    val inputSize: Int
    private val inputType: DataType
    private val input: ByteBuffer
    private val output = Array(1) { Array(1) { Array(Kp.COUNT) { FloatArray(3) } } }

    /** Crop used for the NEXT frame. null = whole frame. */
    private var crop: CropRegion? = null

    init {
        interpreter = Interpreter(loadModel(context, assetName), Interpreter.Options().setNumThreads(threads))
        val t = interpreter.getInputTensor(0)
        inputSize = t.shape()[1] // [1, H, W, 3], H == W (192 Lightning, 256 Thunder)
        inputType = t.dataType()
        require(inputType == DataType.UINT8 || inputType == DataType.FLOAT32) {
            "Unsupported MoveNet input type $inputType"
        }
        val bytesPerValue = if (inputType == DataType.FLOAT32) 4 else 1
        input = ByteBuffer.allocateDirect(inputSize * inputSize * 3 * bytesPerValue).order(ByteOrder.nativeOrder())
    }

    /** Forget the person's position: next frame searches the whole image. */
    fun resetCrop() {
        crop = null
    }

    /** Runs the model on [frame]. Returns 17 keypoints in sensor-frame pixels, and the crop used. */
    fun detect(frame: YuvFrame): Pair<List<Keypoint>, CropRegion> {
        val uw = frame.uprightWidth.toFloat()
        val uh = frame.uprightHeight.toFloat()
        val used = crop ?: fullCrop(uw, uh)

        fillInput(frame, used)
        interpreter.run(input, output)

        // Output: [1][1][17][y, x, score], y/x normalised to the crop.
        val left = used.centerX - used.size / 2
        val top = used.centerY - used.size / 2
        val uprightPts = FloatArray(Kp.COUNT * 2)
        val scores = FloatArray(Kp.COUNT)
        val keypoints = (0 until Kp.COUNT).map { i ->
            val (ny, nx, s) = output[0][0][i]
            val ux = left + nx * used.size
            val uy = top + ny * used.size
            uprightPts[2 * i] = ux
            uprightPts[2 * i + 1] = uy
            scores[i] = s
            Keypoint(frame.uprightToSensorX(ux, uy), frame.uprightToSensorY(ux, uy), s)
        }

        crop = nextCrop(uprightPts, scores, uw, uh)
        return keypoints to used
    }

    override fun close() = interpreter.close()

    /**
     * Crop + rotate + resize + YUV→RGB in one pass: for every model input pixel, find the
     * matching sensor pixel (nearest neighbour) and convert it. Pixels outside the image are black.
     */
    private fun fillInput(f: YuvFrame, c: CropRegion) {
        input.rewind()
        val n = inputSize
        val step = c.size / n
        val left = c.centerX - c.size / 2
        val top = c.centerY - c.size / 2
        val uw = f.uprightWidth
        val uh = f.uprightHeight
        val asFloat = inputType == DataType.FLOAT32
        for (row in 0 until n) {
            val uy = top + (row + 0.5f) * step
            for (col in 0 until n) {
                val ux = left + (col + 0.5f) * step
                var r = 0
                var g = 0
                var b = 0
                if (ux >= 0 && uy >= 0 && ux < uw && uy < uh) {
                    val sx = f.uprightToSensorX(ux, uy).toInt().coerceIn(0, f.width - 1)
                    val sy = f.uprightToSensorY(ux, uy).toInt().coerceIn(0, f.height - 1)
                    val yy = f.y.get(sy * f.yRowStride + sx * f.yPixelStride).toInt() and 0xFF
                    val cx = sx / 2
                    val cy = sy / 2
                    val uu = (f.u.get(cy * f.uRowStride + cx * f.uPixelStride).toInt() and 0xFF) - 128
                    val vv = (f.v.get(cy * f.vRowStride + cx * f.vPixelStride).toInt() and 0xFF) - 128
                    // Full-range BT.601 (JFIF), which phone cameras use for YUV_420_888.
                    r = (yy + 1.402f * vv).toInt().coerceIn(0, 255)
                    g = (yy - 0.344136f * uu - 0.714136f * vv).toInt().coerceIn(0, 255)
                    b = (yy + 1.772f * uu).toInt().coerceIn(0, 255)
                }
                if (asFloat) {
                    // MoveNet takes raw 0-255 values, not 0-1.
                    input.putFloat(r.toFloat()); input.putFloat(g.toFloat()); input.putFloat(b.toFloat())
                } else {
                    input.put(r.toByte()); input.put(g.toByte()); input.put(b.toByte())
                }
            }
        }
        input.rewind()
    }

    private companion object {
        const val MIN_SCORE = 0.3f

        fun fullCrop(uw: Float, uh: Float) = CropRegion(uw / 2, uh / 2, max(uw, uh))

        /**
         * Square around the confident keypoints, enlarged so arms/feet that move next frame stay
         * inside. Falls back to the whole frame when the torso isn't found.
         */
        fun nextCrop(pts: FloatArray, scores: FloatArray, uw: Float, uh: Float): CropRegion? {
            val torso = intArrayOf(Kp.L_SHOULDER, Kp.R_SHOULDER, Kp.L_HIP, Kp.R_HIP)
            if (torso.count { scores[it] >= MIN_SCORE } < 2) return null
            var x0 = Float.MAX_VALUE
            var y0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE
            var y1 = -Float.MAX_VALUE
            for (i in 0 until Kp.COUNT) {
                if (scores[i] < MIN_SCORE) continue
                x0 = min(x0, pts[2 * i]); x1 = max(x1, pts[2 * i])
                y0 = min(y0, pts[2 * i + 1]); y1 = max(y1, pts[2 * i + 1])
            }
            val full = max(uw, uh)
            val size = (max(x1 - x0, y1 - y0) * 1.5f).coerceIn(0.25f * full, full)
            return CropRegion((x0 + x1) / 2, (y0 + y1) / 2, size)
        }

        fun loadModel(context: Context, name: String): ByteBuffer = try {
            // Fast path: memory-map the asset (needs it stored uncompressed, see build.gradle noCompress).
            context.assets.openFd(name).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
        } catch (e: IOException) {
            // Asset was compressed: copy it into a direct buffer instead.
            val bytes = context.assets.open(name).use { it.readBytes() }
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { rewind() }
        }
    }
}
