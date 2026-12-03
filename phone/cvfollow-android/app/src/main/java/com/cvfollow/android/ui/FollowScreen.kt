package com.cvfollow.android.ui

import android.content.Context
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cvfollow.android.calibration.BodyProfileStore
import com.cvfollow.android.calibration.CalibrationStore
import com.cvfollow.android.calibration.IntrinsicsResolver
import com.cvfollow.android.follow.FollowParams
import com.cvfollow.android.follow.OwnerState
import com.cvfollow.android.vision.DetectorSettings
import com.cvfollow.android.vision.PosePipeline
import com.cvfollow.android.vision.ReidNormalization
import java.io.File
import kotlin.math.roundToInt

/** Follow-mode choices saved on the phone. */
data class FollowSettings(
    val targetDistM: Float = 1.8f,
    val vMax: Float = 0.25f,
    val wMax: Float = 0.8f,
    val acceptSim: Float = 0.70f,
    val rejectSim: Float = 0.55f,
    val normalization: ReidNormalization = ReidNormalization.ZERO_ONE,
)

class FollowSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("follow_settings", Context.MODE_PRIVATE)

    fun load(): FollowSettings {
        val d = FollowSettings()
        return FollowSettings(
            targetDistM = prefs.getFloat("target", d.targetDistM),
            vMax = prefs.getFloat("v_max", d.vMax),
            wMax = prefs.getFloat("w_max", d.wMax),
            acceptSim = prefs.getFloat("accept", d.acceptSim),
            rejectSim = prefs.getFloat("reject", d.rejectSim),
            normalization = prefs.getString("norm", null)
                ?.let { n -> ReidNormalization.entries.firstOrNull { it.name == n } } ?: d.normalization,
        )
    }

    fun save(s: FollowSettings) = prefs.edit {
        putFloat("target", s.targetDistM)
        putFloat("v_max", s.vMax)
        putFloat("w_max", s.wMax)
        putFloat("accept", s.acceptSim)
        putFloat("reject", s.rejectSim)
        putString("norm", s.normalization.name)
    }
}

private const val ENROLL_TARGET = 40

@Composable
fun FollowScreen(onBack: () -> Unit) {
    CameraScreenFrame("Follow Mode", onBack) { FollowContent() }
}

@Composable
private fun ColumnScope.FollowContent() {
    val context = LocalContext.current
    val host = rememberCameraHost()
    val calibrationStore = remember { CalibrationStore(context) }
    val profileStore = remember { BodyProfileStore(context) }
    val robotStore = remember { RobotSettingsStore(context) }
    val followStore = remember { FollowSettingsStore(context) }
    val tagSettings = remember { TagSettingsStore(context).load() }
    val galleryFile = remember { File(context.filesDir, "owner_gallery.bin") }
    val profile = remember { profileStore.load() }
    var robotSettings by remember { mutableStateOf(robotStore.load()) }
    var settings by remember { mutableStateOf(followStore.load()) }
    var followOn by remember { mutableStateOf(false) }
    var armed by remember { mutableStateOf(false) }
    var enrolling by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val robot = rememberRobotLink(robotSettings.baud, commandTimeoutMs = 300)

    val pipeline = remember { PosePipeline(context.applicationContext) }
    DisposableEffect(host.session) {
        pipeline.followMode = true
        pipeline.runTags = false
        pipeline.loadOwner(galleryFile)
        host.session.frameListener = { image -> pipeline.process(image) }
        onDispose {
            host.session.frameListener = null
            pipeline.close()
        }
    }
    LaunchedEffect(Unit) {
        pipeline.tagSettings = DetectorSettings(family = tagSettings.family, decimate = tagSettings.decimate)
        pipeline.tagSizeMeters = tagSettings.tagSizeMeters
        pipeline.profile = profile
    }
    LaunchedEffect(host.config, host.camera, host.openCameraId) {
        val config = host.config
        val camera = host.camera
        val id = host.openCameraId
        pipeline.intrinsicsProvider = { w, h ->
            IntrinsicsResolver.resolve(calibrationStore, id, config, camera, w, h).intrinsics
        }
    }
    LaunchedEffect(settings, robotSettings.invertTurn) {
        pipeline.followParams = FollowParams(
            targetDistM = settings.targetDistM.toDouble(),
            vMax = settings.vMax.toDouble(),
            wMax = settings.wMax.toDouble(),
            invertTurn = robotSettings.invertTurn,
        )
        pipeline.setOwnerThresholds(settings.acceptSim.toDouble(), settings.rejectSim.toDouble())
        pipeline.setReidNormalization(settings.normalization)
    }
    LaunchedEffect(followOn) { pipeline.followEnabled = followOn }

    // Motors get commands only when connected AND armed. Anything else: shadow mode, robot stopped.
    val controller = robot.controller
    LaunchedEffect(armed, controller) {
        if (controller == null) armed = false
        pipeline.commandSink = if (armed && controller != null) {
            { v, w -> controller.setCommand(v, w) }
        } else {
            null
        }
        if (!armed) controller?.stop()
    }

    fun stopAll() {
        followOn = false
        armed = false
        pipeline.followEnabled = false
        pipeline.commandSink = null
        controller?.stop()
    }

    val r by pipeline.result.collectAsStateWithLifecycle()
    val rec by pipeline.recording.collectAsStateWithLifecycle()

    // Enrolment finishes by itself once enough views are collected.
    LaunchedEffect(r.enrollCount, enrolling) {
        if (enrolling && r.enrollCount >= ENROLL_TARGET) {
            enrolling = false
            message = if (pipeline.finishEnroll(galleryFile)) "Owner saved (${r.enrollCount} views)." else "Not enough views."
        }
    }

    Row(Modifier.weight(1f).fillMaxWidth()) {
        Box(Modifier.fillMaxHeight().weight(0.58f).background(Color.Black)) {
            AndroidView(factory = { host.previewView }, modifier = Modifier.fillMaxSize())
            val skeleton = when (r.ownerState) {
                OwnerState.VERIFIED -> Color(0xFF00E676)
                OwnerState.REJECTED -> Color(0xFFFF5252)
                OwnerState.UNKNOWN -> Color(0xFFBDBDBD)
                else -> null
            }
            PoseOverlay(r, mirror = host.camera?.facing == "front", modifier = Modifier.matchParentSize(), skeletonColor = skeleton)
            Column(
                Modifier.align(Alignment.TopStart).padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.6f)).padding(6.dp),
            ) {
                val white = MaterialTheme.typography.bodyMedium.copy(color = Color.White)
                Text(
                    "%.1f Hz · pose %.0f ms · reid %.0f ms".format(r.rateHz, r.poseMs, r.reidMs),
                    style = MaterialTheme.typography.bodySmall.copy(color = Color.White),
                )
                Text(
                    "Owner: ${r.ownerState?.label ?: "–"}" +
                        (r.ownerSimilarity?.let { "  (sim %.2f)".format(it) } ?: ""),
                    style = MaterialTheme.typography.titleMedium.copy(color = skeleton ?: Color.White),
                )
                Text(
                    "Distance ${r.zFilteredM?.let { "%.2f m".format(it) } ?: "–"} · bearing " +
                        (r.bearingDeg?.let { "%+.0f°".format(it) } ?: "–"),
                    style = white,
                )
                Text(
                    "${r.followState?.label ?: "–"} · v %+.2f  w %+.2f".format(r.cmdV, r.cmdW) +
                        if (r.armed) "  [MOTORS]" else "  [shadow]",
                    style = white.copy(color = if (r.armed) Color(0xFFFFD740) else Color.White),
                )
                if (rec != null) Text("● REC", style = white.copy(color = Color(0xFFFF5252)))
                r.error?.let { Text(it, style = white.copy(color = Color(0xFFFF6B6B))) }
            }
            // Big STOP: disarms and switches follow off.
            Button(
                onClick = { stopAll() },
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD50000)),
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).size(110.dp),
            ) { Text("STOP", fontSize = 24.sp, color = Color.White) }
        }

        Column(
            Modifier.weight(0.42f).fillMaxHeight().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            if (profile == null) {
                SettingHeader("⚠ No body profile")
                InfoLine("Calibrate in Pose Distance first: distance (and so following) needs it.")
            }

            SettingHeader("1. Robot")
            if (robot.devices.isEmpty()) {
                InfoLine("No USB serial device. Plug the robot in (OTG), then Refresh.")
            } else {
                SettingPicker(
                    "USB device",
                    robot.devices.firstOrNull { it.device.deviceName == robot.selectedName }?.label ?: "Choose…",
                    robot.devices.map { d -> d.label to { robot.select(d.device.deviceName) } },
                    enabled = controller == null,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (controller != null) {
                    Button(onClick = { stopAll(); robot.disconnect() }) { Text("Disconnect") }
                } else {
                    Button(onClick = robot.connect, enabled = robot.selectedName != null) { Text("Connect") }
                    OutlinedButton(onClick = robot.refresh) { Text("Refresh") }
                }
            }
            InfoLine(robot.status)
            SettingSwitch(
                "Invert turning", robotSettings.invertTurn,
                { robotSettings = robotSettings.copy(invertTurn = it).also(robotStore::save) },
                note = "Shared with Robot Control. Turn on if the robot turns away from you.",
            )

            SettingHeader("2. Owner")
            InfoLine(
                if (r.gallerySize > 0) "Owner enrolled (${r.gallerySize} views)." else "No owner enrolled.",
            )
            if (!enrolling) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { stopAll(); message = null; enrolling = true; pipeline.startEnroll() }) {
                        Text("Enroll owner")
                    }
                    if (r.gallerySize > 0) {
                        OutlinedButton(onClick = { stopAll(); pipeline.clearOwner(galleryFile) }) { Text("Clear") }
                    }
                }
            } else {
                InfoLine("Stand 2–3 m away, alone in view, and turn slowly through a full circle.")
                InfoLine("Views: ${r.enrollCount} / $ENROLL_TARGET")
                OutlinedButton(onClick = { enrolling = false; pipeline.cancelEnroll() }) { Text("Cancel") }
            }
            message?.let { InfoLine(it) }
            SettingSlider(
                "Accept as owner at similarity ≥", "%.2f".format(settings.acceptSim), settings.acceptSim, 0.40f..0.95f,
                { settings = settings.copy(acceptSim = round2(it)).also(followStore::save) },
            )
            SettingSlider(
                "Reject below", "%.2f".format(settings.rejectSim), settings.rejectSim, 0.20f..0.90f,
                { settings = settings.copy(rejectSim = round2(minOf(it, settings.acceptSim))).also(followStore::save) },
            )
            SettingPicker(
                "ReID input scaling",
                settings.normalization.label,
                ReidNormalization.entries.map { n -> n.label to { settings = settings.copy(normalization = n).also(followStore::save) } },
            )
            InfoLine("ReID model: ${r.reidInfo ?: "loading…"}")

            SettingHeader("3. Follow")
            SettingSwitch(
                "Follow", followOn, { followOn = it },
                enabled = r.gallerySize > 0 && profile != null,
                note = "Needs an enrolled owner and a body profile.",
            )
            SettingSwitch(
                "Drive motors", armed, { armed = it },
                enabled = controller != null,
                note = "Off = shadow mode: commands are worked out and shown, never sent. Test this way first.",
            )
            SettingSlider(
                "Keep distance", "%.2f m".format(settings.targetDistM), settings.targetDistM, 1.3f..3.0f,
                { settings = settings.copy(targetDistM = round2(it)).also(followStore::save) },
            )
            SettingSlider(
                "Max speed", "%.2f m/s".format(settings.vMax), settings.vMax, 0.05f..0.6f,
                { settings = settings.copy(vMax = round2(it)).also(followStore::save) },
            )
            SettingSlider(
                "Max turn rate", "%.2f rad/s".format(settings.wMax), settings.wMax, 0.2f..1.5f,
                { settings = settings.copy(wMax = round2(it)).also(followStore::save) },
            )
            InfoLine("Stops by itself: owner not confirmed, closer than 1.2 m, person lost, or no command for 0.3 s.")

            SettingHeader("Record")
            SettingSwitch(
                "Record video + data", rec != null,
                { on -> if (on) pipeline.startRecording() else pipeline.stopRecording() },
                note = "Same as Pose Distance; the CSV also gets owner/follow/command columns.",
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun round2(v: Float) = (v * 100).roundToInt() / 100f
