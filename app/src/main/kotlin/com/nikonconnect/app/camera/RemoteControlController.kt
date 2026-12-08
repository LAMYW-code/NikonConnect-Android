package com.nikonconnect.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.nikonconnect.ptp.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AutofocusUiState { IDLE, FOCUSING, FOCUSED, FAILED, UNCONFIRMED }

data class RemoteControlState(
    val visible: Boolean = false,
    val ready: Boolean = false,
    val busy: Boolean = false,
    val closing: Boolean = false,
    val live: Boolean = false,
    val frame: Bitmap? = null,
    val capabilities: RemoteCapabilities = RemoteCapabilities(false, false, false),
    val canSetProperties: Boolean = false,
    val properties: List<RemoteProperty> = emptyList(),
    val autofocusState: AutofocusUiState = AutofocusUiState.IDLE,
    val autofocusHeld: Boolean = false,
    val message: String = "",
    val error: String? = null,
)

class RemoteControlController(
    private val scope: CoroutineScope,
    private val onClosed: () -> Unit,
    private val onConnectionLost: (String) -> Unit,
) {
    private val mutableState = MutableStateFlow(RemoteControlState())
    val state = mutableState.asStateFlow()
    private var session: PtpIpCameraSession? = null
    private var actionJob: Job? = null
    private var liveJob: Job? = null
    private var closeJob: Job? = null
    private var autofocusJob: Job? = null
    private var autofocusReleaseJob: Job? = null
    private var autofocusClearJob: Job? = null

    fun open(camera: PtpIpCameraSession, info: PtpDeviceInfo) {
        if (state.value.visible) return
        session = camera
        mutableState.value = RemoteControlState(visible = true, capabilities = RemoteCapabilities.from(info),
            canSetProperties = info.supports(PtpOperationCode.SET_DEVICE_PROP_VALUE))
        action("正在进入遥控模式…", requiresReady = false) {
            camera.enterRemoteControl()
            mutableState.value = state.value.copy(ready = true, message = "遥控已就绪，请将相机设为单张拍摄。")
            refreshProperties(camera)
        }
    }

    private suspend fun refreshProperties(camera: PtpIpCameraSession) {
        mutableState.value = state.value.copy(properties = camera.readRemoteProperties())
    }

    fun refresh() = action("正在读取相机参数…", requiresReady = false) {
        val camera = session ?: return@action
        camera.enterRemoteControl()
        mutableState.value = state.value.copy(ready = true)
        refreshProperties(camera)
        mutableState.value = state.value.copy(message = "参数已刷新；可写范围由相机决定。")
    }

    fun setProperty(property: ExposureProperty, value: Long) = action("正在设置${property.label}…") {
        val camera = session ?: return@action
        val result = camera.writeRemoteProperty(property, value)
        refreshProperties(camera)
        val message = when {
            property != ExposureProperty.ISO || value == 65_535L -> "${property.label}已设置并验证"
            result.autoIsoWasDisabled -> "ISO 已固定为 $value；自动 ISO 已关闭"
            result.autoIsoControlDetected -> "ISO 已固定为 $value；自动 ISO 已处于关闭状态"
            else -> "ISO 已设置为 $value；相机未报告自动 ISO 控制，请检查机身状态"
        }
        mutableState.value = state.value.copy(message = message)
    }

    fun pressAutofocus() = startAutofocus(held = true)

    fun autofocusOnce() = startAutofocus(held = false)

    private fun startAutofocus(held: Boolean) {
        val current = state.value
        if (!current.visible || !current.ready || current.busy || current.closing || !current.capabilities.autofocus) return
        if (!current.live) {
            mutableState.value = current.copy(error = "请先开启实时取景，再按住自动对焦。", message = "自动对焦未开始")
            return
        }
        val camera = session ?: return
        autofocusClearJob?.cancel()
        mutableState.value = current.copy(
            busy = true,
            autofocusState = AutofocusUiState.FOCUSING,
            autofocusHeld = held,
            error = null,
            message = "正在自动对焦；请保持按住…",
        )
        autofocusJob = scope.launch {
            try {
                var result = camera.startAutofocus()
                var polls = 0
                while (result == NikonAutofocusResult.WAITING && polls < AUTOFOCUS_POLL_ATTEMPTS) {
                    delay(AUTOFOCUS_POLL_DELAY_MS)
                    result = camera.pollAutofocus()
                    polls++
                }
                if (session !== camera || state.value.closing) return@launch
                when (result) {
                    NikonAutofocusResult.FOCUSED -> showAutofocusResult(
                        camera, AutofocusUiState.FOCUSED, "已合焦", null,
                    )
                    NikonAutofocusResult.NOT_FOCUSED -> showAutofocusResult(
                        camera, AutofocusUiState.FAILED, "未合焦，请松开后重新对焦。", "未合焦",
                    )
                    NikonAutofocusResult.UNCONFIRMED -> showAutofocusResult(
                        camera, AutofocusUiState.UNCONFIRMED,
                        "对焦指令已接受，但相机未报告结果查询能力。", null,
                    )
                    NikonAutofocusResult.WAITING -> showAutofocusResult(
                        camera, AutofocusUiState.FAILED, "5 秒内未能确认合焦，请松开后重试。", "对焦超时",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (session === camera && !state.value.closing) {
                    mutableState.value = state.value.copy(
                        busy = false,
                        autofocusState = AutofocusUiState.FAILED,
                        error = error.message ?: "自动对焦失败",
                        message = "自动对焦未完成",
                    )
                    if (error is java.io.IOException) onConnectionLost("对焦时连接中断，请重新连接相机。")
                    if (!state.value.autofocusHeld) scheduleAutofocusClear(camera, AutofocusUiState.FAILED)
                }
            }
        }
    }

    fun releaseAutofocus() {
        val camera = session ?: return
        val job = autofocusJob
        if (job?.isActive != true) {
            mutableState.value = state.value.copy(autofocusHeld = false)
            scheduleAutofocusClear(camera, state.value.autofocusState)
            return
        }

        val canCancel = state.value.capabilities.autofocusCancel
        mutableState.value = state.value.copy(
            busy = true,
            autofocusState = AutofocusUiState.IDLE,
            autofocusHeld = false,
            error = null,
            message = if (canCancel) "正在停止自动对焦…" else "已停止等待对焦结果",
        )
        job.cancel()
        autofocusReleaseJob?.cancel()
        autofocusReleaseJob = scope.launch {
            job.join()
            var cancelError: Exception? = null
            if (canCancel && session === camera && !state.value.closing) {
                try { camera.cancelAutofocus() }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { cancelError = error }
            }
            if (session === camera && !state.value.closing) {
                mutableState.value = state.value.copy(
                    busy = false,
                    error = cancelError?.message,
                    message = when {
                        cancelError != null -> "已停止等待；相机未确认取消对焦。"
                        canCancel -> "自动对焦已停止"
                        else -> "已停止等待；相机未报告取消对焦能力。"
                    },
                )
                if (cancelError is java.io.IOException) onConnectionLost("取消对焦时连接中断，请重新连接相机。")
            }
        }
    }

    private fun showAutofocusResult(
        camera: PtpIpCameraSession,
        result: AutofocusUiState,
        message: String,
        error: String?,
    ) {
        mutableState.value = state.value.copy(
            busy = false,
            autofocusState = result,
            message = message,
            error = error,
        )
        if (!state.value.autofocusHeld) scheduleAutofocusClear(camera, result)
    }

    private fun scheduleAutofocusClear(camera: PtpIpCameraSession, expected: AutofocusUiState) {
        if (expected == AutofocusUiState.IDLE || expected == AutofocusUiState.FOCUSING) return
        autofocusClearJob?.cancel()
        autofocusClearJob = scope.launch {
            delay(AUTOFOCUS_RESULT_HOLD_MS)
            if (session === camera && !state.value.autofocusHeld && state.value.autofocusState == expected) {
                mutableState.value = state.value.copy(autofocusState = AutofocusUiState.IDLE)
            }
        }
    }

    fun toggleLive() = action(if (state.value.live) "正在停止取景…" else "正在开启取景…") {
        val camera = session ?: return@action
        if (state.value.live) {
            stopFrameLoop()
            camera.stopLiveView()
            mutableState.value = state.value.copy(live = false, frame = null, message = "取景已停止")
        } else {
            camera.startLiveView()
            mutableState.value = state.value.copy(live = true, message = "实时取景")
            startFrameLoop(camera)
        }
    }

    fun capture() = action("正在拍摄，请等待相机写卡…") {
        val camera = session ?: return@action
        val resumeLive = state.value.live
        stopFrameLoop()
        // A predictable card-capture path; cameras may leave live view automatically on capture.
        camera.stopLiveView()
        mutableState.value = state.value.copy(live = false, frame = null)
        val confirmed = camera.captureToCard()
        mutableState.value = state.value.copy(message = if (confirmed)
            "检测到新照片，返回图库后将自动刷新。" else
            "拍摄指令已接受，15 秒内未检测到新照片。请检查相机，勿重复点击。")
        if (confirmed && resumeLive && !state.value.closing) {
            camera.startLiveView()
            mutableState.value = state.value.copy(live = true)
            startFrameLoop(camera)
        }
    }

    private fun action(message: String, requiresReady: Boolean = true, block: suspend () -> Unit) {
        if (!state.value.visible || state.value.busy || state.value.closing || (requiresReady && !state.value.ready)) return
        val camera = session ?: return
        autofocusClearJob?.cancel()
        mutableState.value = state.value.copy(
            busy = true,
            autofocusState = AutofocusUiState.IDLE,
            autofocusHeld = false,
            error = null,
            message = message,
        )
        actionJob = scope.launch {
            try { block() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (session === camera) {
                    mutableState.value = state.value.copy(error = error.message ?: "操作失败", message = "操作未完成")
                    if (error is java.io.IOException) onConnectionLost("连接中断；操作结果未知，请检查相机后重新连接。")
                }
            } finally {
                if (session === camera) mutableState.value = state.value.copy(busy = false)
            }
        }
    }

    private fun startFrameLoop(camera: PtpIpCameraSession) {
        liveJob = scope.launch {
            var failures = 0
            var decodeSampleSize: Int? = null
            var framesSinceBoundsCheck = LIVE_VIEW_BOUNDS_RECHECK_FRAMES
            while (isActive && session === camera && state.value.live && !state.value.closing) {
                if (state.value.busy) { delay(LIVE_VIEW_BUSY_RETRY_MS); continue }
                val cycleStartedAt = SystemClock.elapsedRealtime()
                try {
                    val jpeg = camera.readLiveViewFrame()
                    val bitmap = withContext(Dispatchers.Default) {
                        if (decodeSampleSize == null || framesSinceBoundsCheck >= LIVE_VIEW_BOUNDS_RECHECK_FRAMES) {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
                            decodeSampleSize = liveViewSampleSize(bounds.outWidth, bounds.outHeight)
                            framesSinceBoundsCheck = 0
                        } else {
                            framesSinceBoundsCheck++
                        }
                        val options = BitmapFactory.Options().apply {
                            inSampleSize = decodeSampleSize
                        }
                        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)?.also {
                            check(it.width in 1..LIVE_VIEW_MAX_SOURCE_DIMENSION &&
                                it.height in 1..LIVE_VIEW_MAX_SOURCE_DIMENSION) { "取景分辨率异常" }
                        } ?: error("无法解码取景画面")
                    }
                    if (session === camera && !state.value.closing) mutableState.value = state.value.copy(frame = bitmap)
                    failures = 0
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (error is PtpCameraResponseException && error.responseCode == PtpResponseCode.DEVICE_BUSY) {
                        failures = 0
                        delay(LIVE_VIEW_BUSY_RETRY_MS)
                        continue
                    }
                    failures++
                    decodeSampleSize = null
                    if (error is java.io.IOException) {
                        onConnectionLost("取景连接中断，请重新连接相机。")
                        return@launch
                    }
                    if (failures >= 5) {
                        mutableState.value = state.value.copy(error = "取景已暂停：${error.message}", frame = null)
                        // Keep live=true so the next toggle attempts an actual EndLiveView.
                        return@launch
                    }
                }
                if (failures > 0) {
                    delay(LIVE_VIEW_ERROR_RETRY_MS)
                } else {
                    val elapsed = SystemClock.elapsedRealtime() - cycleStartedAt
                    val remaining = liveViewRemainingDelay(elapsed)
                    if (remaining > 0) delay(remaining)
                }
            }
        }
    }

    private suspend fun stopFrameLoop() {
        liveJob?.cancelAndJoin()
        liveJob = null
    }

    fun close() {
        if (!state.value.visible || state.value.closing) return
        val camera = session ?: return
        mutableState.value = state.value.copy(closing = true, message = "正在结束当前操作并返回图库…")
        closeJob = scope.launch {
            val autofocusWasActive = autofocusJob?.isActive == true
            autofocusJob?.cancelAndJoin()
            if (autofocusWasActive && state.value.capabilities.autofocusCancel) {
                runCatching { camera.cancelAutofocus() }
            }
            autofocusReleaseJob?.join()
            actionJob?.join()
            stopFrameLoop()
            try { camera.leaveRemoteControl() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                camera.close()
                onConnectionLost("无法正常退出遥控，已关闭会话，请重新连接。")
                return@launch
            }
            if (session === camera) {
                session = null
                mutableState.value = RemoteControlState()
                onClosed()
            }
        }
    }

    fun reset() {
        session = null
        actionJob?.cancel()
        autofocusJob?.cancel()
        autofocusReleaseJob?.cancel()
        autofocusClearJob?.cancel()
        liveJob?.cancel()
        closeJob?.cancel()
        mutableState.value = RemoteControlState()
    }
}

private const val AUTOFOCUS_POLL_ATTEMPTS = 50
private const val AUTOFOCUS_POLL_DELAY_MS = 100L
private const val AUTOFOCUS_RESULT_HOLD_MS = 1_500L
private const val LIVE_VIEW_TARGET_INTERVAL_MS = 67L
private const val LIVE_VIEW_BUSY_RETRY_MS = 80L
private const val LIVE_VIEW_ERROR_RETRY_MS = 400L
private const val LIVE_VIEW_BOUNDS_RECHECK_FRAMES = 120
private const val LIVE_VIEW_MAX_DECODE_DIMENSION = 1_920
private const val LIVE_VIEW_MAX_SOURCE_DIMENSION = 8_192

internal fun liveViewSampleSize(width: Int, height: Int): Int {
    check(width in 1..LIVE_VIEW_MAX_SOURCE_DIMENSION && height in 1..LIVE_VIEW_MAX_SOURCE_DIMENSION) {
        "取景分辨率异常"
    }
    var sampleSize = 1
    while (width / sampleSize > LIVE_VIEW_MAX_DECODE_DIMENSION ||
        height / sampleSize > LIVE_VIEW_MAX_DECODE_DIMENSION) {
        sampleSize *= 2
    }
    return sampleSize
}

internal fun liveViewRemainingDelay(elapsedMs: Long): Long =
    (LIVE_VIEW_TARGET_INTERVAL_MS - elapsedMs).coerceAtLeast(0L)
