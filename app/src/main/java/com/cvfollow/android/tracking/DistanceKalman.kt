package com.cvfollow.android.tracking

import kotlin.math.sqrt

/** What happened to one measurement. */
enum class UpdateResult { INITIALIZED, ACCEPTED, REJECTED }

/**
 * 1-D constant-velocity Kalman filter on depth Z (metres) and its rate Ż (m/s).
 *
 * Measurements are depths from body-segment lengths. Foreshortening (turning sideways, bending a
 * knee) only makes a segment look SHORTER, so a bad measurement is almost always too FAR. The gate
 * is therefore asymmetric: a measurement farther than predicted must be closer to the prediction
 * ([gateFar]) than one nearer ([gateNear]). Both are Mahalanobis distance² (χ², 1 dof).
 *
 * Not thread-safe: use from one thread.
 */
class DistanceKalman(
    /** Random acceleration of the person, m/s². Higher = follows faster, noisier. */
    var accelSigma: Double = 1.5,
    /** No accepted measurement for this long → estimate is invalid and the filter restarts. */
    var maxCoastNs: Long = 1_000_000_000L,
    var gateNear: Double = 9.0, // 3σ
    var gateFar: Double = 4.0, // 2σ
    /** This many rejections in a row → assume the filter is wrong, restart from the measurement. */
    var maxConsecutiveRejects: Int = 10,
) {
    var z = 0.0; private set
    var v = 0.0; private set

    // Covariance [[p00, p01], [p01, p11]].
    private var p00 = 0.0
    private var p01 = 0.0
    private var p11 = 0.0

    private var initialized = false
    private var lastPredictNs = 0L
    private var lastAcceptNs = 0L
    private var rejectsInRow = 0

    /** Standard deviation of [z], metres. */
    val zSigma get() = sqrt(p00)

    /** Whether [z] can be used at time [tNs]. */
    fun isValid(tNs: Long) = initialized && tNs - lastAcceptNs <= maxCoastNs

    fun reset() {
        initialized = false
        rejectsInRow = 0
    }

    /** Moves the estimate forward to time [tNs] (camera timestamp, ns). Call once per frame. */
    fun predict(tNs: Long) {
        if (!initialized) return
        if (tNs - lastAcceptNs > maxCoastNs) {
            reset()
            return
        }
        if (tNs <= lastPredictNs) return // same or older frame: nothing to do (and never go back in time)
        val dt = ((tNs - lastPredictNs) / 1e9).coerceAtMost(0.5)
        lastPredictNs = tNs
        z += v * dt
        // P = F P Fᵀ + Q, F = [[1, dt], [0, 1]], Q = σa² [[dt⁴/4, dt³/2], [dt³/2, dt²]]
        val q = accelSigma * accelSigma
        val dt2 = dt * dt
        p00 += 2 * dt * p01 + dt2 * p11 + q * dt2 * dt2 / 4
        p01 += dt * p11 + q * dt2 * dt / 2
        p11 += q * dt2
    }

    /** Folds in a depth measurement [zMeas] with standard deviation [sigma] (metres). */
    fun update(zMeas: Double, sigma: Double, tNs: Long): UpdateResult {
        val r = sigma * sigma
        if (!initialized || rejectsInRow >= maxConsecutiveRejects) {
            z = zMeas
            v = 0.0
            p00 = r
            p01 = 0.0
            p11 = 1.0 // don't know the speed yet: ±1 m/s
            initialized = true
            lastPredictNs = tNs
            lastAcceptNs = tNs
            rejectsInRow = 0
            return UpdateResult.INITIALIZED
        }
        val innovation = zMeas - z
        val s = p00 + r
        val d2 = innovation * innovation / s
        if (d2 > (if (innovation > 0) gateFar else gateNear)) {
            rejectsInRow++
            return UpdateResult.REJECTED
        }
        val k0 = p00 / s
        val k1 = p01 / s
        z += k0 * innovation
        v += k1 * innovation
        // P = (I − K H) P, H = [1, 0]
        val n00 = (1 - k0) * p00
        val n01 = (1 - k0) * p01
        val n11 = p11 - k1 * p01
        p00 = n00; p01 = n01; p11 = n11
        lastAcceptNs = tNs
        rejectsInRow = 0
        return UpdateResult.ACCEPTED
    }
}
