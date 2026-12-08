package com.nikonconnect.app.connection

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import com.nikonconnect.app.R
import com.nikonconnect.app.camera.RemoteControlController
import com.nikonconnect.app.camera.RemoteControlState
import com.nikonconnect.app.camera.AutofocusUiState
import com.nikonconnect.ptp.RemoteProperty

@Composable
fun RemoteControlScreen(model: String, state: RemoteControlState, controller: RemoteControlController) {
    if (!state.visible) return
    var selectedProperty by remember { mutableStateOf<RemoteProperty?>(null) }
    var fullscreenLiveView by rememberSaveable { mutableStateOf(false) }
    val view = LocalView.current
    val enabled = state.ready && !state.busy && !state.closing

    LaunchedEffect(state.live, state.busy) {
        if (fullscreenLiveView && !state.live && !state.busy) fullscreenLiveView = false
    }

    Dialog(onDismissRequest = {
        if (fullscreenLiveView) fullscreenLiveView = false else controller.close()
    },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (fullscreenLiveView) {
                FullscreenRemoteLiveView(
                    state = state,
                    controller = controller,
                    onDismiss = { fullscreenLiveView = false },
                )
            } else {
                BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                    val landscape = maxWidth > maxHeight
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(model, style = MaterialTheme.typography.titleLarge)
                                Text("相机遥控 · 测试版", style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = controller::close, enabled = !state.closing,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("返回图库") }
                        }
                        val enterFullscreen = if (state.live) ({
                            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            fullscreenLiveView = true
                        }) else null
                        if (landscape) {
                            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                LiveViewSurface(state, Modifier.weight(1f).fillMaxHeight(), enterFullscreen)
                                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    RemoteControls(state, enabled, controller) { selectedProperty = it }
                                }
                            }
                        } else {
                            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                LiveViewSurface(state, Modifier.fillMaxWidth().aspectRatio(3f / 2f), enterFullscreen)
                                RemoteControls(state, enabled, controller) { selectedProperty = it }
                            }
                        }
                    }
                }
            }
        }
        selectedProperty?.let { property ->
            AlertDialog(onDismissRequest = { selectedProperty = null },
                title = { Text(property.property.label) },
                text = {
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(property.choices, key = { it }) { value ->
                            TextButton(onClick = {
                                selectedProperty = null
                                controller.setProperty(property.property, value)
                            }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                RadioButton(selected = value == property.current, onClick = null)
                                Spacer(Modifier.width(8.dp))
                                Text(property.property.format(value))
                            }
                        }
                    }
                }, confirmButton = { TextButton(onClick = { selectedProperty = null }) { Text("取消") } })
        }
    }
}

@Composable
private fun LiveViewSurface(
    state: RemoteControlState,
    modifier: Modifier,
    onDoubleTap: (() -> Unit)? = null,
) {
    Surface(modifier, shape = MaterialTheme.shapes.large, color = Color.Black) {
        LiveViewContent(state, Modifier.fillMaxSize(), onDoubleTap)
    }
}

@Composable
private fun LiveViewContent(
    state: RemoteControlState,
    modifier: Modifier,
    onDoubleTap: (() -> Unit)? = null,
    doubleTapLabel: String = "进入横屏全屏取景",
) {
    val gestureModifier = if (onDoubleTap == null) Modifier else Modifier
        .pointerInput(onDoubleTap) { detectTapGestures(onDoubleTap = { onDoubleTap() }) }
        .semantics(mergeDescendants = true) {
            onClick(label = doubleTapLabel) {
                onDoubleTap()
                true
            }
        }
    Box(modifier.then(gestureModifier), contentAlignment = Alignment.Center) {
        state.frame?.let {
            Image(it.asImageBitmap(), "相机实时取景", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } ?: Text(if (state.live) "正在等待取景画面…" else "开启取景，查看相机画面",
            color = Color.White, modifier = Modifier.padding(24.dp))
        AutofocusOverlay(state.autofocusState)
    }
}

@Composable
private fun FullscreenRemoteLiveView(
    state: RemoteControlState,
    controller: RemoteControlController,
    onDismiss: () -> Unit,
) {
    val activity = LocalContext.current.remoteActivity()
    val view = LocalView.current
    val backdrop = rememberLayerBackdrop()

    DisposableEffect(activity) {
        if (activity == null) return@DisposableEffect onDispose {}
        val previousOrientation = activity.requestedOrientation
        val insetsController = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = previousOrientation
        }
    }

    BackHandler(onBack = onDismiss)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        LiveViewContent(
            state = state,
            modifier = Modifier.fillMaxSize().layerBackdrop(backdrop),
            onDoubleTap = {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                onDismiss()
            },
            doubleTapLabel = "退出横屏全屏取景",
        )
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.End + WindowInsetsSides.Vertical,
                ))
                .padding(end = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LiquidAutofocusButton(state, controller, backdrop)
            LiquidCaptureButton(state, controller, backdrop)
        }
    }
}

@Composable
private fun LiquidAutofocusButton(
    state: RemoteControlState,
    controller: RemoteControlController,
    backdrop: Backdrop,
) {
    var pressed by remember { mutableStateOf(false) }
    val enabled = state.ready && state.live && !state.closing && state.capabilities.autofocus &&
        (!state.busy || state.autofocusState == AutofocusUiState.FOCUSING)
    val active = pressed || state.autofocusHeld
    val tint = when (state.autofocusState) {
        AutofocusUiState.FOCUSING -> Color(0xFFFFC247)
        AutofocusUiState.FOCUSED -> Color(0xFF35D06F)
        AutofocusUiState.FAILED -> Color(0xFFFF6262)
        AutofocusUiState.UNCONFIRMED -> Color(0xFFFFC247)
        AutofocusUiState.IDLE -> Color.White
    }
    val interaction = Modifier
        .pointerInput(enabled) {
            if (enabled) detectTapGestures(
                onPress = {
                    pressed = true
                    controller.pressAutofocus()
                    try {
                        tryAwaitRelease()
                    } finally {
                        pressed = false
                        controller.releaseAutofocus()
                    }
                },
            )
        }
        .semantics(mergeDescendants = true) {
            role = Role.Button
            contentDescription = "按住自动对焦"
            stateDescription = when (state.autofocusState) {
                AutofocusUiState.FOCUSING -> "正在对焦"
                AutofocusUiState.FOCUSED -> "已合焦"
                AutofocusUiState.FAILED -> "未合焦"
                AutofocusUiState.UNCONFIRMED -> "无法确认对焦结果"
                AutofocusUiState.IDLE -> if (enabled) "可以对焦" else "不可用"
            }
            if (!enabled) disabled()
            onClick(label = "执行一次自动对焦") {
                if (enabled) controller.autofocusOnce()
                enabled
            }
        }
    LiquidRemoteCircle(
        backdrop = backdrop,
        enabled = enabled,
        active = active,
        accent = tint,
        modifier = interaction,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painterResource(R.drawable.ic_focus_outline),
                contentDescription = null,
                tint = tint.copy(alpha = if (enabled) 1f else .4f),
                modifier = Modifier.size(27.dp),
            )
            Text("AF", color = tint.copy(alpha = if (enabled) 1f else .4f),
                style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun LiquidCaptureButton(
    state: RemoteControlState,
    controller: RemoteControlController,
    backdrop: Backdrop,
) {
    val enabled = state.ready && state.live && !state.busy && !state.closing && state.capabilities.capture
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    LiquidRemoteCircle(
        backdrop = backdrop,
        enabled = enabled,
        active = pressed,
        accent = Color.White,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = controller::capture,
            )
            .semantics {
                contentDescription = "拍摄照片"
                if (!enabled) disabled()
            },
    ) {
        if (state.busy && state.autofocusState == AutofocusUiState.IDLE) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                color = Color.White,
                strokeWidth = 2.5.dp,
            )
        } else {
            Icon(
                painterResource(R.drawable.ic_camera_outline),
                contentDescription = null,
                tint = Color.White.copy(alpha = if (enabled) 1f else .4f),
                modifier = Modifier.size(29.dp),
            )
        }
    }
}

@Composable
private fun LiquidRemoteCircle(
    backdrop: Backdrop,
    enabled: Boolean,
    active: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val darkTheme = isSystemInDarkTheme()
    val glassTint = when {
        !enabled -> Color.Black.copy(alpha = .28f)
        active -> Color.White.copy(alpha = .27f)
        else -> Color.White.copy(alpha = if (darkTheme) .16f else .18f)
    }
    Box(
        modifier = modifier
            .size(72.dp)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { CircleShape },
                effects = {
                    vibrancy()
                    blur(4.dp.toPx())
                    lens(
                        refractionHeight = 18.dp.toPx(),
                        refractionAmount = 18.dp.toPx(),
                        depthEffect = true,
                        chromaticAberration = false,
                    )
                },
                highlight = {
                    Highlight.Ambient.copy(
                        width = 1.dp,
                        blurRadius = .5.dp,
                        alpha = if (enabled) .82f else .34f,
                    )
                },
                shadow = {
                    Shadow(radius = 14.dp, color = Color.Black.copy(alpha = .34f))
                },
                onDrawSurface = { drawCircle(glassTint) },
            )
            .border(1.dp, accent.copy(alpha = if (active) .72f else .30f), CircleShape)
            .clip(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

private tailrec fun Context.remoteActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.remoteActivity()
    else -> null
}

@Composable
private fun AutofocusOverlay(state: AutofocusUiState) {
    if (state == AutofocusUiState.IDLE) return
    val (color, label) = when (state) {
        AutofocusUiState.FOCUSING -> Color(0xFFFFC247) to "对焦中"
        AutofocusUiState.FOCUSED -> Color(0xFF35D06F) to "已合焦"
        AutofocusUiState.FAILED -> Color(0xFFFF6262) to "未合焦"
        AutofocusUiState.UNCONFIRMED -> Color(0xFFFFC247) to "结果未知"
        AutofocusUiState.IDLE -> return
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.semantics { contentDescription = label },
    ) {
        Box(
            Modifier
                .size(width = 108.dp, height = 78.dp)
                .border(3.dp, color, MaterialTheme.shapes.small),
        )
        Spacer(Modifier.height(8.dp))
        Surface(color = Color.Black.copy(alpha = 0.72f), shape = MaterialTheme.shapes.extraLarge) {
            Text(label, color = Color.White, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp))
        }
    }
}

@Composable
private fun RemoteControls(state: RemoteControlState, enabled: Boolean, controller: RemoteControlController,
    onSelect: (RemoteProperty) -> Unit) {
    if (state.busy || state.closing) LinearProgressIndicator(Modifier.fillMaxWidth())
    Text(state.error ?: state.message,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = controller::toggleLive, enabled = enabled && state.capabilities.liveView,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(if (state.live) "停止取景" else "开启取景") }
        HoldAutofocusButton(
            state = state,
            controller = controller,
            enabled = state.ready && state.live && !state.closing &&
                (!state.busy || state.autofocusState == AutofocusUiState.FOCUSING),
            modifier = Modifier.weight(1f),
        )
    }
    Button(onClick = controller::capture, enabled = enabled && state.capabilities.capture,
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)) { Text(if (state.busy) "请稍候…" else "拍摄照片") }
    Text("开启取景后可双击画面进入横屏全屏；按住自动对焦，绿色状态框表示相机已返回合焦结果。请使用单张拍摄模式。",
        style = MaterialTheme.typography.bodySmall)
    if (!state.capabilities.capture || !state.capabilities.liveView || !state.capabilities.autofocus) {
        Text("当前连接未报告部分遥控能力，对应按钮暂不可用。", style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("拍摄参数", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = controller::refresh, enabled = !state.busy && !state.closing,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("刷新 / 重试") }
    }
    if (state.properties.isEmpty()) Text("暂未读取到可显示的参数。可尝试刷新；拍照与取景可独立使用。",
        style = MaterialTheme.typography.bodySmall)
    state.properties.forEach { property ->
        val writable = property.writable && property.choices.isNotEmpty() && state.canSetProperties
        OutlinedButton(onClick = { onSelect(property) }, enabled = enabled && writable,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text(property.property.label, Modifier.weight(1f))
            Text(property.property.format(property.current) + if (writable) "" else " · 只读")
        }
    }
    Text("选择固定 ISO 时会先关闭相机的自动 ISO；参数能否修改仍取决于曝光模式、镜头及实体拨盘。",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun HoldAutofocusButton(
    state: RemoteControlState,
    controller: RemoteControlController,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    var pressed by remember { mutableStateOf(false) }
    val active = pressed || state.autofocusHeld
    val label = when (state.autofocusState) {
        AutofocusUiState.FOCUSING -> "保持按住 · 对焦中"
        AutofocusUiState.FOCUSED -> if (active) "已合焦 · 松开" else "已合焦"
        AutofocusUiState.FAILED -> if (active) "未合焦 · 松开" else "重新对焦"
        AutofocusUiState.UNCONFIRMED -> if (active) "结果未知 · 松开" else "重新对焦"
        AutofocusUiState.IDLE -> "按住自动对焦"
    }
    val container = when {
        !enabled -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        active -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surface
    }
    val content = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.primary
    }
    val interaction = Modifier
        .pointerInput(enabled) {
            if (enabled) detectTapGestures(
                onPress = {
                    pressed = true
                    controller.pressAutofocus()
                    try {
                        tryAwaitRelease()
                    } finally {
                        pressed = false
                        controller.releaseAutofocus()
                    }
                },
            )
        }
        .semantics(mergeDescendants = true) {
            role = Role.Button
            stateDescription = when (state.autofocusState) {
                AutofocusUiState.FOCUSING -> "正在对焦"
                AutofocusUiState.FOCUSED -> "已合焦"
                AutofocusUiState.FAILED -> "未合焦"
                AutofocusUiState.UNCONFIRMED -> "无法确认对焦结果"
                AutofocusUiState.IDLE -> if (enabled) "可以对焦" else "不可用"
            }
            if (!enabled) disabled()
            onClick(label = "执行一次自动对焦") {
                if (enabled) controller.autofocusOnce()
                enabled
            }
        }
    Surface(
        modifier = modifier.then(interaction).heightIn(min = 48.dp),
        shape = ButtonDefaults.outlinedShape,
        color = container,
        contentColor = content,
        border = BorderStroke(1.dp, if (enabled) MaterialTheme.colorScheme.outline else
            MaterialTheme.colorScheme.outline.copy(alpha = 0.38f)),
        tonalElevation = if (active) 2.dp else 0.dp,
    ) {
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
