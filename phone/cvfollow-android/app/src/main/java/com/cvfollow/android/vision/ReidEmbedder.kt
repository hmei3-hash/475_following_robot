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
import kotlin.math.sqrt

/** Person box in UPRIGHT pixels. */
data class PersonBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
}

/** How the model expects pixel values. */
enum class ReidNormalization(val label: String) {
    ZERO_ONE("0–1"),
    IMAGENET("ImageNet mean/std"),
}

/**
 * Person re-identification embedding (OSNet on TFLite). LIBRARY PART: TFLite runs the model.
 * OUR PART: the crop (from the MoveNet skeleton), resize/normalise, and L2-normalising the output
 * so that two embeddings compare with a plain dot product (cosine similarity).
 *
 * Input layout (NCHW or NHWC) and size are read from the model, so any OSNet export works.
 * Not thread-safe: call from the analysis thread.
 */
class ReidEmbedder(
    context: Context,
    assetName: String = "osnet.tflite",
    threads: Int = 4,
) : AutoCloseable {
    private val interpreter: Interpreter
    private val nchw: Boolean
    val inH: Int
    val inW: Int
    val dim: Int
    private val input: ByteBuffer
    private val output: Array<FloatArray>

    @Volatile var normalization = ReidNormalization.ZERO_ONE

    /** Shapes, for showing on screen when checking a new model. */
    val description: String

    init {
        interpreter = Interpreter(loadModel(context, assetName), Interpreter.Options().setNumThreads(threads))
        val t = interpreter.getInputTensor(0)
        val s = t.shape() // [1, 3, H, W] or [1, H, W, 3]
        require(t.dataType() == DataType.FLOAT32) { "ReID model input must be float32, is ${t.dataType()}" }
        nchw = s[1] == 3
        inH = if (nchw) s[2] else s[1]
        inW = if (nchw) s[3] else s[2]
        val o = interpreter.getOutputTensor(0)
        dim = o.shape().last()
        require(o.dataType() == DataType.FLOAT32) { "ReID model output must be float32, is ${o.dataType()}" }
        input = ByteBuffer.allocateDirect(4 * 3 * inH * inW).order(ByteOrder.nativeOrder())
        output = Array(1) { FloatArray(dim) }
        description = "in ${s.contentToString()} (${if (nchw) "NCHW" else "NHWC"}) → out ${o.shape().contentToString()}"
    }

    /** L2-normalised embedding of the person in [box] (upright pixels). */
    fun embed(frame: YuvFrame, box: PersonBox): FloatArray {
        fill(frame, box)
        interpreter.run(input, output)
        val e = output[0].copyOf()
        var n = 0.0
        for (v in e) n += v * v
        val inv = (1.0 / sqrt(max(n, 1e-12))).toFloat()
        for (i in e.indices) e[i] *= inv
        return e
    }

    private fun fill(f: YuvFrame, box: PersonBox) {
        input.rewind()
        val norm = normalization
        val plane = inH * inW
        val tmp = if (nchw) FloatArray(3 * plane) else null
        for (row in 0 until inH) {
            val uy = box.top + (row + 0.5f) * box.height / inH
            for (col in 0 until inW) {
                val ux = box.left + (col + 0.5f) * box.width / inW
                val rgb = f.rgbUpright(ux, uy)
                var r = ((rgb shr 16) and 0xFF) / 255f
                var g = ((rgb shr 8) and 0xFF) / 255f
                var b = (rgb and 0xFF) / 255f
                if (norm == ReidNormalization.IMAGENET) {
                    r = (r - 0.485f) / 0.229f
                    g = (g - 0.456f) / 0.224f
                    b = (b - 0.406f) / 0.225f
                }
                if (tmp != null) {
                    val i = row * inW + col
                    tmp[i] = r; tmp[plane + i] = g; tmp[2 * plane + i] = b
                } else {
                    input.putFloat(r); input.putFloat(g); input.putFloat(b)
                }
            }
        }
        if (tmp != null) for (v in tmp) input.putFloat(v)
        input.rewind()
    }

    override fun close() = interpreter.close()

    companion object {
        /**
         * Box around a person from MoveNet keypoints (sensor pixels), turned upright, padded for
         * head/feet/arms, and widened or heightened to the model's aspect (W:H = [aspect]).
         * null when too little of the body is visible to be worth comparing.
         */
        fun personBox(frame: YuvFrame, kps: List<Keypoint>, aspect: Float, minScore: Float = 0.3f): PersonBox? {
            if (kps.size < Kp.COUNT) return null
            val torso = intArrayOf(Kp.L_SHOULDER, Kp.R_SHOULDER, Kp.L_HIP, Kp.R_HIP)
            if (torso.count { kps[it].score >= minScore } < 3) return null
            if (kps.count { it.score >= minScore } < 6) return null
            var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
            for (k in kps) {
                if (k.score < minScore) continue
                val ux = frame.sensorToUprightX(k.x, k.y)
                val uy = frame.sensorToUprightY(k.x, k.y)
                x0 = min(x0, ux); x1 = max(x1, ux); y0 = min(y0, uy); y1 = max(y1, uy)
            }
            val h0 = y1 - y0
            var top = y0 - 0.12f * h0 // above the eyes: top of the head
            var bottom = y1 + 0.08f * h0 // below the ankles: the shoes
            var left = x0 - 0.15f * (x1 - x0)
            var right = x1 + 0.15f * (x1 - x0)
            val cx = (left + right) / 2
            val cy = (top + bottom) / 2
            var w = right - left
            var h = bottom - top
            if (w / h < aspect) w = h * aspect else h = w / aspect
            left = cx - w / 2; right = cx + w / 2; top = cy - h / 2; bottom = cy + h / 2
            return PersonBox(left, top, right, bottom)
        }

        private fun loadModel(context: Context, name: String): ByteBuffer = try {
            context.assets.openFd(name).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
        } catch (e: IOException) {
            val bytes = context.assets.open(name).use { it.readBytes() }
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { rewind() }
        }
    }
}
