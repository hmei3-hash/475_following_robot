package com.cvfollow.android.calibration

import android.content.Context
import androidx.core.content.edit
import com.cvfollow.android.vision.LegMeasure
import kotlin.math.abs
import kotlin.math.hypot

/** One person's body lengths, measured once with the AprilTag, then used to get distance. */
data class BodyProfile(
    /** Left-hip to right-hip keypoint distance, metres (MoveNet's hip points, not the skin). */
    val hipWidthM: Double,
    /** Hip to knee keypoint distance, metres. null if the knees were never measured. */
    val thighM: Double?,
    val hipSamples: Int,
    val thighSamples: Int,
    val timestampMs: Long,
)

class BodyProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("body_profile", Context.MODE_PRIVATE)

    fun load(): BodyProfile? {
        val w = prefs.getFloat("hip_m", -1f)
        if (w <= 0f) return null
        return BodyProfile(
            hipWidthM = w.toDouble(),
            thighM = prefs.getFloat("thigh_m", -1f).takeIf { it > 0f }?.toDouble(),
            hipSamples = prefs.getInt("hip_n", 0),
            thighSamples = prefs.getInt("thigh_n", 0),
            timestampMs = prefs.getLong("time", 0L),
        )
    }

    fun save(p: BodyProfile) = prefs.edit {
        putFloat("hip_m", p.hipWidthM.toFloat())
        putFloat("thigh_m", p.thighM?.toFloat() ?: -1f)
        putInt("hip_n", p.hipSamples)
        putInt("thigh_n", p.thighSamples)
        putLong("time", p.timestampMs)
    }

    fun clear() = prefs.edit { clear() }

    /** How far in front of the hip joints the tag is worn; added to the tag's depth. */
    var tagOffsetM: Double
        get() = prefs.getFloat("tag_offset_m", 0.08f).toDouble()
        set(value) = prefs.edit { putFloat("tag_offset_m", value.toFloat()) }
}

/** What the tag looks like this frame, as far as calibration cares. */
data class TagObservation(
    /** Depth along the optical axis (tz), metres. NOT straight-line distance. */
    val depthM: Double,
    /** How far the tag (= the body) is turned from facing the camera, degrees. */
    val yawDeg: Double,
    val hamming: Int,
    val decisionMargin: Float,
    /** Tag centre in normalised camera coordinates (undistorted). */
    val centerX: Double,
    val centerY: Double,
)

/** Snapshot of a calibration in progress, for the UI. */
data class CalibrationStatus(
    val active: Boolean = false,
    val hipSamples: Int = 0,
    val thighSamples: Int = 0,
    val hipMedianM: Double? = null,
    val thighMedianM: Double? = null,
    /** Spread: median absolute deviation / median. Under ~5% is a good calibration. */
    val hipSpread: Double? = null,
    val thighSpread: Double? = null,
    val minDepthM: Double? = null,
    val maxDepthM: Double? = null,
    /** Why the last frame gave no sample; null = it did. */
    val lastReject: String? = null,
)

/**
 * Collects hip-width and thigh samples while the person wears the tag at the belt buckle,
 * facing the camera. Each sample: real length = normalised length × tag depth.
 * Thread-safe (UI starts/stops, analysis thread offers frames).
 */
class BodyCalibrator {
    private val hip = mutableListOf<Double>()
    private val thigh = mutableListOf<Double>()
    private val depths = mutableListOf<Double>()
    private var active = false
    private var lastReject: String? = null

    @Synchronized
    fun start() {
        hip.clear(); thigh.clear(); depths.clear()
        lastReject = null
        active = true
    }

    @Synchronized
    fun cancel() {
        active = false
    }

    /** Stops and returns the profile, or null with too few samples. */
    @Synchronized
    fun finish(): BodyProfile? {
        active = false
        if (hip.size < MIN_HIP_SAMPLES) return null
        return BodyProfile(
            hipWidthM = median(hip),
            thighM = if (thigh.size >= MIN_THIGH_SAMPLES) median(thigh) else null,
            hipSamples = hip.size,
            thighSamples = thigh.size,
            timestampMs = System.currentTimeMillis(),
        )
    }

    /** Offers one frame. [tag] null = no tag seen. */
    @Synchronized
    fun offer(tag: TagObservation?, leg: LegMeasure, tagOffsetM: Double) {
        if (!active) return
        lastReject = reject(tag, leg)
        if (lastReject != null) return
        val z = tag!!.depthM + tagOffsetM
        hip += leg.hipNorm!! * z
        depths += z
        val knee = leg.kneeAngleDeg
        if (leg.thighNorm != null && knee != null && knee >= STRAIGHT_KNEE_DEG) thigh += leg.thighNorm * z
    }

    @Synchronized
    fun status(): CalibrationStatus = CalibrationStatus(
        active = active,
        hipSamples = hip.size,
        thighSamples = thigh.size,
        hipMedianM = hip.takeIf { it.isNotEmpty() }?.let(::median),
        thighMedianM = thigh.takeIf { it.isNotEmpty() }?.let(::median),
        hipSpread = spread(hip),
        thighSpread = spread(thigh),
        minDepthM = depths.minOrNull(),
        maxDepthM = depths.maxOrNull(),
        lastReject = lastReject,
    )

    private fun reject(tag: TagObservation?, leg: LegMeasure): String? {
        if (tag == null) return "no tag"
        if (tag.hamming > 0) return "tag read with bit errors"
        if (tag.decisionMargin < MIN_MARGIN) return "tag too blurry / small"
        if (abs(tag.yawDeg) > MAX_YAW_DEG) return "turn to face the camera (%.0f°)".format(tag.yawDeg)
        if (tag.depthM !in MIN_DEPTH_M..MAX_DEPTH_M) return "stand 1–5 m away"
        val hipNorm = leg.hipNorm ?: return "hips not visible"
        val mid = leg.hipMid ?: return "hips not visible"
        // Tag must be on THIS person: near the middle of their hips.
        if (hypot(tag.centerX - mid.first, tag.centerY - mid.second) > TAG_TO_HIP_MAX * hipNorm) {
            return "tag not at the hips"
        }
        return null
    }

    private companion object {
        const val MIN_HIP_SAMPLES = 15
        const val MIN_THIGH_SAMPLES = 10
        const val MIN_MARGIN = 30f
        const val MAX_YAW_DEG = 15.0
        const val MIN_DEPTH_M = 1.0
        const val MAX_DEPTH_M = 5.0
        const val STRAIGHT_KNEE_DEG = 165.0
        /** Tag centre may be up to this many hip-widths from the hip midpoint (belt is above the joints). */
        const val TAG_TO_HIP_MAX = 1.5

        fun median(v: List<Double>): Double {
            val s = v.sorted()
            val n = s.size
            return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
        }

        fun spread(v: List<Double>): Double? {
            if (v.size < 3) return null
            val m = median(v)
            return median(v.map { abs(it - m) }) / m
        }
    }
}
