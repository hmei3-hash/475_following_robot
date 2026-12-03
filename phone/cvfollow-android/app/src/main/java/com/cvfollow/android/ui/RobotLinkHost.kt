package com.cvfollow.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.cvfollow.android.robot.DriveController
import com.cvfollow.android.robot.UsbSerialDeviceInfo
import com.cvfollow.android.robot.UsbSerialLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** USB robot connection state for a screen (same connect/permission/unplug logic as Robot Control). */
class RobotLinkHost(
    val devices: List<UsbSerialDeviceInfo>,
    val selectedName: String?,
    val controller: DriveController?,
    val status: String,
    val select: (String) -> Unit,
    val connect: () -> Unit,
    val disconnect: () -> Unit,
    val refresh: () -> Unit,
)

/**
 * Connects to the robot over USB serial. Disconnects (robot stops) when the screen closes, the
 * app pauses or the adapter is unplugged. [commandTimeoutMs] goes to DriveController: zeros are
 * sent if no command arrives for that long.
 */
@Composable
fun rememberRobotLink(baud: Int, commandTimeoutMs: Long): RobotLinkHost {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf(UsbSerialLink.list(context)) }
    var selectedName by remember { mutableStateOf(devices.firstOrNull()?.device?.deviceName) }
    var pendingPermissionFor by remember { mutableStateOf<String?>(null) }
    var controller by remember { mutableStateOf<DriveController?>(null) }
    var connectedDevice by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("Not connected") }

    fun refresh() {
        devices = UsbSerialLink.list(context)
        if (devices.none { it.device.deviceName == selectedName }) selectedName = devices.firstOrNull()?.device?.deviceName
    }

    fun disconnect(reason: String) {
        val c = controller ?: return
        controller = null
        connectedDevice = null
        status = reason
        Thread({ c.close() }, "drive-close").start()
    }

    fun connect(info: UsbSerialDeviceInfo) {
        if (!UsbSerialLink.hasPermission(context, info.device)) {
            pendingPermissionFor = info.device.deviceName
            status = "Waiting for USB permission… (tap Allow)"
            UsbSerialLink.requestPermission(context, info.device)
            return
        }
        status = "Connecting…"
        scope.launch {
            try {
                val link = withContext(Dispatchers.IO) { UsbSerialLink.open(context, info, baud) }
                val c = DriveController(link, commandTimeoutMs = commandTimeoutMs)
                c.start()
                controller = c
                connectedDevice = info.device.deviceName
                status = "Connected: ${link.name}"
            } catch (e: Exception) {
                status = "Couldn't connect: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    UsbSerialLink.ACTION_USB_PERMISSION -> {
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        val wanted = pendingPermissionFor
                        pendingPermissionFor = null
                        refresh()
                        if (!granted) status = "USB permission denied"
                        else devices.firstOrNull { it.device.deviceName == wanted }?.let { connect(it) }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        refresh()
                        if (connectedDevice != null && devices.none { it.device.deviceName == connectedDevice }) {
                            disconnect("Robot unplugged")
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbSerialLink.ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            context.unregisterReceiver(receiver)
            disconnect("Not connected")
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { disconnect("Disconnected because the app was paused") }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    return RobotLinkHost(
        devices = devices,
        selectedName = selectedName,
        controller = controller,
        status = status,
        select = { selectedName = it },
        connect = { devices.firstOrNull { it.device.deviceName == selectedName }?.let { connect(it) } },
        disconnect = { disconnect("Disconnected") },
        refresh = { refresh() },
    )
}
