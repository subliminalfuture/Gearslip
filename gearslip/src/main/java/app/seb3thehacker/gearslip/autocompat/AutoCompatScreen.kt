package app.seb3thehacker.gearslip.autocompat

import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.net.Uri
import android.provider.Settings
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.seb3thehacker.gearslip.R
import app.seb3thehacker.gearslip.host.AndroidAuto

/** One stable video view across setup, full screen and split layouts. */
@Composable
fun AutoCompatScreen(
    onReturn: () -> Unit,
    onFullscreenChange: (Boolean) -> Unit = {},
    sidePanelContent: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val controller = remember(context) { AutoCompatController(context) }
    var enabled by remember { mutableStateOf(AutoCompatSettings.enabled(context)) }
    var autoConnect by remember { mutableStateOf(AutoCompatSettings.autoConnect(context)) }
    var layout by remember { mutableStateOf(AutoCompatSettings.layout(context)) }
    var controlsOpen by remember { mutableStateOf(false) }
    var autoAttempted by remember { mutableStateOf(false) }
    var settingsOpened by remember { mutableStateOf(false) }
    var reconnectOnResume by remember { mutableStateOf(false) }
    val night = isSystemInDarkTheme()
    DisposableEffect(controller) {
        onDispose { controller.close(); onFullscreenChange(false) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (settingsOpened) { settingsOpened = false; reconnectOnResume = true }
    }
    LaunchedEffect(controller.surfaceReady, enabled, autoConnect, reconnectOnResume) {
        if (controller.surfaceReady && enabled && autoConnect && (!autoAttempted || reconnectOnResume)) {
            autoAttempted = true
            reconnectOnResume = false
            controller.connect(night)
        }
    }
    LaunchedEffect(controller.frameVisible, layout) {
        if (controller.frameVisible) controlsOpen = false
        onFullscreenChange(controller.frameVisible && layout == AutoCompatLayout.FULL)
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val share = if (controller.frameVisible && sidePanelContent != null) layout.videoShare else 1f
        // Keep the AndroidView in the same composition slot. Moving it between separate full
        // and split branches would destroy its Surface and end the active projection session.
        Row(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.weight(share).fillMaxHeight(), contentAlignment = Alignment.Center) {
                val videoWidth = minOf(maxWidth, maxHeight * AutoReceiverProtocol.WIDTH / AutoReceiverProtocol.HEIGHT)
                AndroidView(factory = { AutoVideoView(it, controller) },
                    modifier = Modifier.width(videoWidth).height(videoWidth * AutoReceiverProtocol.HEIGHT / AutoReceiverProtocol.WIDTH))
            }
            if (share < 1f && sidePanelContent != null) {
                Box(Modifier.weight(1f - share).fillMaxHeight().background(MaterialTheme.colorScheme.background)
                    .padding(8.dp)) { sidePanelContent() }
            }
        }
        if (controller.frameVisible && !controlsOpen) {
            Surface(modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)) {
                TextButton(onClick = { controlsOpen = true }) { Text(stringResource(R.string.auto_compat_controls)) }
            }
        }
        if (!controller.frameVisible || controlsOpen) {
            BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null,
                onClick = { if (controller.frameVisible) controlsOpen = false },
            ), contentAlignment = Alignment.Center) {
                Surface(onClick = {}, shape = MaterialTheme.shapes.large,
                    modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(0.96f).heightIn(max = maxHeight * 0.96f)) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.auto_compat_title), modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium)
                            if (controller.frameVisible) TextButton(onClick = { controlsOpen = false }) {
                                Text(stringResource(R.string.auto_compat_close_controls))
                            }
                        }
                        if (!controller.frameVisible) Text(stringResource(R.string.auto_compat_instructions),
                            style = MaterialTheme.typography.bodySmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = enabled, onCheckedChange = {
                                enabled = it; AutoCompatSettings.setEnabled(context, it)
                                if (!it) controller.stop()
                            })
                            Text(stringResource(R.string.auto_compat_enable), style = MaterialTheme.typography.bodySmall)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = autoConnect, enabled = enabled, onCheckedChange = {
                                autoConnect = it; AutoCompatSettings.setAutoConnect(context, it)
                            })
                            Text(stringResource(R.string.auto_compat_auto_connect), style = MaterialTheme.typography.bodySmall)
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (controller.busy) OutlinedButton(onClick = { controller.stop() }) {
                                Text(stringResource(R.string.auto_compat_stop))
                            } else Button(onClick = { autoAttempted = true; controller.connect(night) }, enabled = enabled) {
                                Text(stringResource(R.string.auto_compat_connect))
                            }
                            OutlinedButton(onClick = { settingsOpened = true; openAutoSettings(context) }) {
                                Text(stringResource(R.string.auto_compat_settings))
                            }
                        }
                        if (sidePanelContent != null) {
                            Text(stringResource(R.string.auto_compat_layout), style = MaterialTheme.typography.labelLarge)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                AutoCompatLayout.entries.forEach { option ->
                                    FilterChip(selected = option == layout, onClick = {
                                        layout = option; AutoCompatSettings.setLayout(context, option)
                                        if (controller.frameVisible) {
                                            onFullscreenChange(option == AutoCompatLayout.FULL)
                                            controlsOpen = false
                                        }
                                    }, modifier = Modifier.heightIn(min = 48.dp), label = {
                                        Text(stringResource(when (option) {
                                            AutoCompatLayout.FULL -> R.string.auto_compat_layout_full
                                            AutoCompatLayout.TWO_THIRDS -> R.string.auto_compat_layout_two_thirds
                                            AutoCompatLayout.HALF -> R.string.auto_compat_layout_half
                                        }))
                                    })
                                }
                            }
                        }
                        Text(controller.status, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { controller.stop(); onReturn() }) {
                            Text(stringResource(R.string.auto_compat_return))
                        }
                    }
                }
            }
        }
        controller.failure?.let { failure ->
            AutoCompatFailureOverlay(failure, onDismiss = controller::dismissFailure,
                onOpenSettings = { controller.dismissFailure(); settingsOpened = true; openAutoSettings(context) })
        }
    }
}

/** A Presentation uses window type 2030; Android Dialog/Popup windows use incompatible types.
 * Draw the error inside the existing view tree, as Gearslip's car UI does elsewhere. */
@Composable
private fun AutoCompatFailureOverlay(message: String, onDismiss: () -> Unit, onOpenSettings: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.65f)).clickable(
        interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss,
    ), contentAlignment = Alignment.Center) {
        Surface(onClick = {}, shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.errorContainer,
            modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.9f)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.auto_compat_error_title), style = MaterialTheme.typography.titleMedium)
                Text(message, modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.auto_compat_settings)) }
                    TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
                }
            }
        }
    }
}

/** An owned view; forwarding its own touches needs no accessibility service or activity embedding. */
private class AutoVideoView(context: Context, private val controller: AutoCompatController) : TextureView(context), TextureView.SurfaceTextureListener {
    private var output: Surface? = null
    init { surfaceTextureListener = this; isClickable = true }
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        output = Surface(texture).also(controller::attachSurface)
    }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { output?.let(controller::rendered) }
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        output?.let { controller.detachSurface(it); it.release() }
        output = null
        return true
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN)
            parent?.requestDisallowInterceptTouchEvent(true)
        val points = (0 until event.pointerCount).map { i -> AutoReceiverProtocol.Pointer(
            event.getPointerId(i), (event.getX(i) * AutoReceiverProtocol.WIDTH / width).toInt(),
            (event.getY(i) * AutoReceiverProtocol.HEIGHT / height).toInt()) }
        controller.touch(event.actionMasked, event.actionIndex, points)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
            parent?.requestDisallowInterceptTouchEvent(false)
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}

private fun openAutoSettings(context: Context) {
    val pkg = AndroidAuto.installedPackage(context) ?: return
    val choices = listOf(
        Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(pkg),
        Intent().setClassName(pkg, "$pkg.companion.settings.DefaultSettingsActivity"),
        Intent().setClassName(pkg, "$pkg.companion.SplashScreenActivity"),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
    )
    for (intent in choices) {
        if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}
