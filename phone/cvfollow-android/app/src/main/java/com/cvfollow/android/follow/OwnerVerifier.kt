package com.cvfollow.android.follow

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

enum class OwnerState(val label: String) {
    NOT_ENROLLED("no owner enrolled"),
    UNKNOWN("checking…"),
    VERIFIED("OWNER"),
    REJECTED("not the owner"),
}

/**
 * Decides whether the tracked person is the enrolled owner, from ReID embeddings.
 * OUR LOGIC (no library): gallery of enrolment embeddings, top-k cosine similarity, and
 * hysteresis so one bad frame neither grants nor revokes "owner".
 *
 * - Enrol: [startEnroll], then [addEnroll] per frame while the owner turns slowly (front, side,
 *   back views), then [finishEnroll].
 * - Each check: [check] with the current person's embedding.
 *   UNKNOWN/REJECTED → VERIFIED after [confirmChecks] checks in a row ≥ [acceptSim].
 *   VERIFIED → REJECTED after [confirmChecks] checks in a row < [rejectSim]; in between it stays.
 * - [trackBroken] when the tracker may have jumped to someone else: back to UNKNOWN, re-check.
 *
 * Embeddings must be L2-normalised (dot product = cosine). Not thread-safe.
 */
class OwnerVerifier(
    var acceptSim: Double = 0.70,
    var rejectSim: Double = 0.55,
    var confirmChecks: Int = 2,
    private val topK: Int = 3,
    private val maxGallery: Int = 60,
) {
    private val gallery = mutableListOf<FloatArray>()
    private var enrolling = mutableListOf<FloatArray>()
    var isEnrolling = false; private set

    var state = OwnerState.NOT_ENROLLED; private set
    /** Similarity at the last check; null if none yet. */
    var lastSimilarity: Double? = null; private set
    private var above = 0
    private var below = 0

    val gallerySize get() = gallery.size
    val enrollCount get() = enrolling.size

    fun startEnroll() {
        enrolling = mutableListOf()
        isEnrolling = true
    }

    fun addEnroll(e: FloatArray) {
        if (isEnrolling && enrolling.size < maxGallery) enrolling += e
    }

    /** Ends enrolment. Keeps it (replacing the old owner) only with ≥ [minSamples] embeddings. */
    fun finishEnroll(minSamples: Int = 10): Boolean {
        isEnrolling = false
        if (enrolling.size < minSamples) return false
        gallery.clear()
        gallery += enrolling
        resetDecision()
        return true
    }

    fun cancelEnroll() {
        isEnrolling = false
        enrolling = mutableListOf()
    }

    fun clear() {
        gallery.clear()
        cancelEnroll()
        state = OwnerState.NOT_ENROLLED
        lastSimilarity = null
    }

    /** Mean of the [topK] best cosine similarities against the gallery. */
    fun similarity(e: FloatArray): Double {
        if (gallery.isEmpty()) return 0.0
        val sims = gallery.map { dot(it, e) }.sortedDescending()
        val k = minOf(topK, sims.size)
        return sims.take(k).average()
    }

    fun check(e: FloatArray): OwnerState {
        if (gallery.isEmpty()) return OwnerState.NOT_ENROLLED.also { state = it }
        val s = similarity(e)
        lastSimilarity = s
        if (s >= acceptSim) { above++; below = 0 } else if (s < rejectSim) { below++; above = 0 } else { above = 0; below = 0 }
        state = when (state) {
            OwnerState.VERIFIED -> if (below >= confirmChecks) OwnerState.REJECTED else OwnerState.VERIFIED
            else -> when {
                above >= confirmChecks -> OwnerState.VERIFIED
                below >= confirmChecks -> OwnerState.REJECTED
                else -> state
            }
        }
        return state
    }

    /** The tracker may now be on a different person: forget the decision, check again. */
    fun trackBroken() {
        if (gallery.isEmpty()) return
        resetDecision()
    }

    private fun resetDecision() {
        state = if (gallery.isEmpty()) OwnerState.NOT_ENROLLED else OwnerState.UNKNOWN
        above = 0
        below = 0
    }

    fun save(file: File) {
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeInt(gallery.size)
            out.writeInt(gallery.firstOrNull()?.size ?: 0)
            for (e in gallery) for (v in e) out.writeFloat(v)
        }
    }

    fun load(file: File) {
        if (!file.exists()) return
        DataInputStream(file.inputStream().buffered()).use { inp ->
            val n = inp.readInt()
            val d = inp.readInt()
            gallery.clear()
            repeat(n) { gallery += FloatArray(d) { inp.readFloat() } }
        }
        resetDecision()
    }

    private companion object {
        fun dot(a: FloatArray, b: FloatArray): Double {
            if (a.size != b.size) return 0.0
            var s = 0.0
            for (i in a.indices) s += a[i] * b[i]
            return s
        }
    }
}
