package com.cvfollow.android.vision

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

/**
 * MoveNet works on the upright image; Intrinsics and AprilTag work in sensor orientation.
 * uprightToSensor must be the exact inverse of the sensor→upright map the overlays use
 * (TagOverlay / PoseOverlay map()), or every keypoint lands in the wrong place.
 */
class YuvFrameMappingTest {
    private val w = 1280
    private val h = 720

    private fun frame(rot: Int): YuvFrame {
        val b = ByteBuffer.allocate(1) // mapping never reads pixels
        return YuvFrame(w, h, rot, b, 1, 1, b, 1, 1, b, 1, 1)
    }

    /** Same formulas as map() in the overlays. */
    private fun sensorToUpright(rot: Int, x: Float, y: Float): Pair<Float, Float> = when (rot) {
        90 -> (h - y) to x
        180 -> (w - x) to (h - y)
        270 -> y to (w - x)
        else -> x to y
    }

    @Test
    fun roundTripAllRotations() {
        val samples = listOf(0f to 0f, 100f to 200f, 1279f to 719f, 640f to 360f, 1000.5f to 33.25f)
        for (rot in listOf(0, 90, 180, 270)) {
            val f = frame(rot)
            for ((sx, sy) in samples) {
                val (ux, uy) = sensorToUpright(rot, sx, sy)
                assertEquals("rot $rot x", sx, f.uprightToSensorX(ux, uy), 1e-3f)
                assertEquals("rot $rot y", sy, f.uprightToSensorY(ux, uy), 1e-3f)
            }
        }
    }

    @Test
    fun uprightSizeSwapsForPortraitRotations() {
        assertEquals(w, frame(0).uprightWidth)
        assertEquals(h, frame(90).uprightWidth)
        assertEquals(w, frame(90).uprightHeight)
        assertEquals(w, frame(180).uprightWidth)
        assertEquals(h, frame(270).uprightWidth)
    }

    @Test
    fun negativeAndLargeRotationsNormalised() {
        val a = frame(-90)
        val b = frame(270)
        assertEquals(b.uprightToSensorX(10f, 20f), a.uprightToSensorX(10f, 20f), 0f)
        assertEquals(frame(90).uprightToSensorY(10f, 20f), frame(450).uprightToSensorY(10f, 20f), 0f)
    }

    @Test
    fun sensorToUprightMatchesOverlayMap() {
        for (rot in listOf(0, 90, 180, 270)) {
            val f = frame(rot)
            val (ux, uy) = sensorToUpright(rot, 123f, 456f)
            assertEquals(ux, f.sensorToUprightX(123f, 456f), 1e-3f)
            assertEquals(uy, f.sensorToUprightY(123f, 456f), 1e-3f)
        }
    }
}
