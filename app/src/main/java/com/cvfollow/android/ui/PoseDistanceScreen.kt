package com.cvfollow.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.calibration.BodyProfileStore
import com.cvfollow.android.calibration.CalibrationStore
import com.cvfollow.android.calibration.IntrinsicsResolver
import com.cvfollow.android.tracking.UpdateResult
import com.cvfollow.android.vision.DetectorSettings
import com.cvfollow.android.vision.Kp
import com.cvfollow.android.vision.PoseFrameResult
import com.cvfollow.android.vision.PosePipeline
import kotlin.math.min

@Composable
fun PoseDistanceScreen(onBack: () -> Unit) {
    CameraScreenFrame("Pose Distance", onBack) { PoseDistanceContent() }
}

@Composable
private fun ColumnScope.PoseDistanceContent() {
    val context = LocalContext.current
    val host = rememberCameraHost(withVideo = true)
    val calibrationStore = remember { CalibrationStore(context) }
    val profileStore = remember { BodyProfileStore(context) }
    val tagSettings = remember { TagSettingsStore(context).load() }
    var profile by remember { mutableStateOf(profileStore.load()) }
    var runTags by remember { mutableStateOf(true) }
    var logging by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val pipeline = remember { PosePipeline(context.applicationContext) }
    DisposableEffect(host.session) {
        host.session.frameListener = { image -> pipeline.process(image) }
        onDispose {
            host.session.frameListener = null
            pipeline.close()
        }
    }
    LaunchedEffect(Unit) {
        pipeline.tagSettings = DetectorSettings(family = tagSettings.family, decimate = tagSettings.decimate)
        pipeline.tagSizeMeters = tagSettings.tagSizeMeters
        pipeline.tagOffsetM = profileStore.tagOffsetM
    }
    LaunchedEffect(profile) { pipeline.profile = profile; pipeline.resetFilter() }
    LaunchedEffect(runTags) { pipeline.runTags = runTags }
    LaunchedEffect(logging) { pipeline.setLogging(logging) }
    LaunchedEffect(host.config, host.camera, host.openCameraId) {
        val config = host.config
        val camera = host.camera
        val id = host.openCameraId
        pipeline.intrinsicsProvider = { w, h ->
            IntrinsicsResolver.resolve(calibrationStore, id, config, camera, w, h).intrinsics
        }
    }

    val r by pipeline.result.collectAsStateWithLifecycle()
    val rec by host.session.recordingInfo.collectAsStateWithLifecycle()
    val recMessage by host.session.recordingMessage.collectAsStateWithLifecycle()
    LaunchedEffect(rec) { pipeline.video = rec?.let { it.name to it.startNs } }
    var recSeconds by remember { mutableStateOf(0L) }
    LaunchedEffect(rec) {
        while (rec != null) {
            recSeconds = (android.os.SystemClock.elapsedRealtimeNanos() - rec!!.startNs) / 1_000_000_000L
            kotlinx.coroutines.delay(500)
        }
    }
    val cal = r.calibration

    Row(Modifier.weight(1f).fillMaxWidth()) {
        Box(Modifier.fillMaxHeight().weight(0.58f).background(Color.Black)) {
            AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
            PoseOverlay(r, mirror = host.camera?.facing == "front", modifier = Modifier.matchParentSize())
            Column(
                Modifier.align(Alignment.TopStart).padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.6f)).padding(6.dp),
            ) {
                val white = MaterialTheme.typography.bodyMedium.copy(color = Color.White)
                if (rec != null) {
                    Text(
                        "● REC %d:%02d".format(recSeconds / 60, recSeconds % 60),
                        style = MaterialTheme.typography.titleMedium.copy(color = Color(0xFFFF5252)),
                    )
                }
                Text(
                    "%.1f Hz · pose %.0f ms · tag %.0f ms".format(r.rateHz, r.poseMs, r.tagMs),
                    style = MaterialTheme.typography.bodySmall.copy(color = Color.White),
                )
                Text("Tag Z: ${m(r.tagDepthM)}", style = white)
                Text("Hip Z: ${m(r.zHipM)} ${upd(r.hipUpdate)}", style = white)
                Text("Thigh Z: ${m(r.zThighM)} ${upd(r.thighUpdate)}", style = white)
                Text(
                    "Filtered: ${m(r.zFilteredM)}" +
                        (r.zSigmaM?.let { " ±%.2f".format(it) } ?: "") +
                        (r.vFilteredMps?.let { " · %+.2f m/s".format(it) } ?: ""),
                    style = MaterialTheme.typography.titleMedium.copy(color = Color(0xFF69F0AE)),
                )
                r.error?.let { Text(it, style = white.copy(color = Color(0xFFFF6B6B))) }
            }
        }

        Column(
            Modifier.weight(0.42f).fillMaxHeight().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            SettingHeader("Body profile")
            val p = profile
            if (p == null) {
                InfoLine("Not calibrated. Distance needs a calibration first.")
            } else {
                InfoLine("Hip width %.3f m (%d samples)".format(p.hipWidthM, p.hipSamples))
                InfoLine(
                    p.thighM?.let { "Thigh %.3f m (%d samples)".format(it, p.thighSamples) }
                        ?: "Thigh: not measured (knees/ankles not seen straight)",
                )
            }

            SettingHeader("Calibrate with the AprilTag")
            InfoLine("Wear the tag flat at the belt buckle, face the camera, stand straight.")
            InfoLine("Walk slowly between about 1.5 m and 3 m while samples are collected.")
            if (!cal.active) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { message = null; pipeline.calibrator.start() }) { Text("Start calibration") }
                    if (p != null) {
                        OutlinedButton(onClick = { profileStore.clear(); profile = null }) { Text("Clear") }
                    }
                }
            } else {
                InfoLine("Hip samples ${cal.hipSamples} (need 15) · thigh ${cal.thighSamples} (need 10)")
                InfoLine(
                    "Hip ${m(cal.hipMedianM, 3)} ±${pct(cal.hipSpread)} · thigh ${m(cal.thighMedianM, 3)} ±${pct(cal.thighSpread)}",
                )
                InfoLine("Depths covered: ${m(cal.minDepthM)} – ${m(cal.maxDepthM)}")
                InfoLine("Last frame: ${cal.lastReject ?: "sample taken"}")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val result = pipeline.calibrator.finish()
                        if (result == null) {
                            message = "Not enough samples; nothing saved."
                        } else {
                            profileStore.save(result)
                            profile = result
                            message = "Saved."
                        }
                    }) { Text("Finish & save") }
                    OutlinedButton(onClick = { pipeline.calibrator.cancel() }) { Text("Cancel") }
                }
            }
            message?.let { InfoLine(it) }
            OffsetField(profileStore.tagOffsetM) {
                profileStore.tagOffsetM = it
                pipeline.tagOffsetM = it
            }
            InfoLine("Tag ${tagSettings.family.label}, %.1f cm (change in Tag Detection).".format(tagSettings.tagSizeMeters * 100))

            SettingHeader("Run")
            SettingSwitch(
                "Record video", rec != null,
                { on ->
                    if (on) {
                        val name = "pose-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                            .format(java.util.Date())
                        host.session.startRecording(name)
                    } else {
                        host.session.stopRecording()
                    }
                },
                note = rec?.location?.let { "Recording to $it" } ?: recMessage
                    ?: "Camera video, no sound. Turn on Log CSV too: its video_t column lines up with the video.",
            )
            SettingSwitch(
                "Detect tags every frame", runTags, { runTags = it },
                note = "For comparing against the pose estimate. Always on while calibrating.",
            )
            SettingSwitch(
                "Log CSV", logging, { logging = it },
                note = r.logFile?.let { "Android/data/…/files/pose-logs/$it" } ?: "Writes one row per frame.",
            )
            OutlinedButton(onClick = { pipeline.resetFilter() }) { Text("Reset filter") }
            r.leg?.let { leg ->
                SettingHeader("This frame")
                InfoLine("Hip score %.2f · thigh score %.2f".format(leg.hipScore, leg.thighScore))
                InfoLine("Knee angle ${leg.kneeAngleDeg?.let { "%.0f°".format(it) } ?: "–"}")
                InfoLine("Tag yaw ${r.tagYawDeg?.let { "%.0f°".format(it) } ?: "–"}")
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun m(v: Double?, decimals: Int = 2) = v?.let { "%.${decimals}f m".format(it) } ?: "–"
private fun pct(v: Double?) = v?.let { "%.1f%%".format(it * 100) } ?: "–"
private fun upd(u: UpdateResult?) = when (u) {
    UpdateResult.REJECTED -> "(rejected)"
    UpdateResult.INITIALIZED -> "(init)"
    else -> ""
}

/** Text field for the tag-to-hip offset in centimetres. */
@Composable
private fun OffsetField(offsetM: Double, onChange: (Double) -> Unit) {
    var text by remember { mutableStateOf("%.1f".format(offsetM * 100)) }
    val valid = text.replace(',', '.').toDoubleOrNull()?.let { it in 0.0..30.0 } == true
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            it.replace(',', '.').toDoubleOrNull()?.takeIf { v -> v in 0.0..30.0 }?.let { v -> onChange(v / 100) }
        },
        label = { Text("Tag in front of hip joints (cm)") },
        isError = !valid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

/** Skeleton + tag outlines over the preview. Same frame→screen mapping as TagOverlay. */
@Composable
private fun PoseOverlay(r: PoseFrameResult, mirror: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val fw = r.frameWidth.toFloat()
        val fh = r.frameHeight.toFloat()
        if (fw == 0f) return@Canvas
        val rot = ((r.rotationDegrees % 360) + 360) % 360
        val (dw, dh) = if (rot == 90 || rot == 270) fh to fw else fw to fh
        val s = min(size.width / dw, size.height / dh)
        val ox = (size.width - dw * s) / 2
        val oy = (size.height - dh * s) / 2

        fun map(x: Float, y: Float): Offset {
            var (ux, uy) = when (rot) {
                90 -> (fh - y) to x
                180 -> (fw - x) to (fh - y)
                270 -> y to (fw - x)
                else -> x to y
            }
            if (mirror) ux = dw - ux
            return Offset(ox + ux * s, oy + uy * s)
        }

        r.tags.forEach { d ->
            val pts = (0 until 4).map { map(d.corners[2 * it], d.corners[2 * it + 1]) }
            val path = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                pts.drop(1).forEach { lineTo(it.x, it.y) }
                close()
            }
            drawPath(path, Color(0xFF00E676), style = Stroke(width = 4f))
        }

        val kp = r.keypoints
        if (kp.size < Kp.COUNT) return@Canvas
        val minScore = 0.3f
        Kp.EDGES.forEach { (a, b) ->
            if (kp[a].score >= minScore && kp[b].score >= minScore) {
                val leg = a >= Kp.L_HIP && b >= Kp.L_HIP
                drawLine(
                    if (leg) Color(0xFFFFD740) else Color(0xFF40C4FF),
                    map(kp[a].x, kp[a].y), map(kp[b].x, kp[b].y), strokeWidth = if (leg) 6f else 4f,
                )
            }
        }
        kp.forEach { k ->
            if (k.score >= minScore) drawCircle(Color.White, radius = 5f, center = map(k.x, k.y))
        }
    }
}
