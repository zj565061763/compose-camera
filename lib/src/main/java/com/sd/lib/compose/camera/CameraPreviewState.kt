package com.sd.lib.compose.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import java.util.concurrent.atomic.AtomicReference

/** 活动相机会话的控制入口 */
internal interface CameraSessionController {
  @MainThread
  fun takeScreenshot(mirrorMode: CameraMirrorMode): Bitmap?

  @MainThread
  fun requestFocus()

  @MainThread
  fun onFrameProcessorUpdated()
}

/** 创建并记住当前预览的状态 */
@Composable
fun rememberCameraPreviewState(): CameraPreviewState {
  return remember { CameraPreviewState() }
}

/** 每个正在组合的 [CameraPreview] 必须使用独立实例 */
@Stable
class CameraPreviewState internal constructor() {
  // 分析线程无锁读取，只在主线程整体替换
  private val _snapshot = AtomicReference(PreviewSnapshot())
  private val _previewResolution = mutableStateOf(IntSize.Zero)
  private val _focusState = mutableStateOf(CameraFocusState.Inactive)
  private val _isRequestFocusSupported = mutableStateOf<Boolean?>(null)
  private val _failure = mutableStateOf<Throwable?>(null)
  private val _displayedSession = mutableStateOf<PreviewSession?>(null)
  private val _retryGeneration = mutableIntStateOf(0)

  private var _sessionFailure: Throwable? = null
  private var _devicesFailure: Throwable? = null

  private var _sessionController: CameraSessionController? = null
  private var _devicesState: CameraDevicesState? = null
  private var _pendingRetryDevicesState: CameraDevicesState? = null
  private var _pendingRetryRefreshVersion = 0

  /** 当前会话的帧分辨率（启用原始帧处理时为原始帧分辨率，否则为预览流分辨率），会话未运行时为 [IntSize.Zero] */
  val previewResolution: State<IntSize> = _previewResolution

  /** 当前会话的对焦状态，会话未运行时为 [CameraFocusState.Inactive]，不支持对焦时为 [CameraFocusState.Unsupported] */
  val focusState: State<CameraFocusState> = _focusState

  /** 当前会话是否支持调用 [requestFocus] 主动触发对焦，会话未运行时为 `null` */
  val isRequestFocusSupported: State<Boolean?> = _isRequestFocusSupported

  /** 需要重新枚举设备或重建相机会话的当前故障，其他普通异常只通过 [CameraPreview] 的 `onError` 报告 */
  val failure: State<Throwable?> = _failure

  /**
   * 按 [mirrorMode] 截取当前预览区域
   *
   * 返回的图片已应用显示旋转和 [ContentScale]，不包含预览上层内容，由调用方负责回收。
   * 预览尚未产生有效帧、已离开组合或截图异常时返回 `null`，异常同时通过 [CameraPreview] 的 `onError` 报告。
   */
  @MainThread
  fun takeScreenshot(mirrorMode: CameraMirrorMode = CameraMirrorMode.Auto): Bitmap? {
    return _sessionController?.takeScreenshot(mirrorMode)
  }

  /** 对画面中心请求一次对焦；当前会话未运行或不支持主动触发对焦（[isRequestFocusSupported] 不为 `true`）时忽略 */
  @MainThread
  fun requestFocus() {
    _sessionController?.requestFocus()
  }

  /** 在外部条件恢复后关闭并重新创建当前相机会话 */
  @MainThread
  fun retry() {
    _sessionFailure = null
    _devicesFailure = null
    updateFailure()
    _retryGeneration.intValue++
    val devicesState = _devicesState
    val versionBefore = devicesState?.refreshVersion?.value ?: 0
    if (devicesState != null && devicesState.requestRefresh() && devicesState.refreshVersion.value == versionBefore) {
      _pendingRetryDevicesState = devicesState
      _pendingRetryRefreshVersion = versionBefore
    } else {
      clearPendingRetryRefresh()
    }
  }

  /** 判断异步结果是否仍属于当前预览变换 */
  @AnyThread
  fun isFrameTransformCurrent(token: CameraFrameTransformToken): Boolean {
    return token.matches(_snapshot.get().transformIdentity)
  }

  /** 创建 [CameraFrame] 到 Compose 预览区域的坐标矩阵；原始帧包含裁剪、显示旋转、[ContentScale] 和目标镜像，采样帧只包含目标镜像 */
  @AnyThread
  fun createTransformToPreview(frame: CameraFrame): Matrix? {
    val snapshot = _snapshot.get()
    if (!frame.transformToken.matches(snapshot.transformIdentity)) return null
    val geometry = snapshot.geometry ?: return null
    val matrix = when (frame) {
      is CameraFrame.Preview -> {
        val rawFrame = snapshot.session?.rawFrame ?: return null
        createRawFrameToPreviewMatrix(frame, rawFrame, geometry) ?: return null
      }
      is CameraFrame.PreviewSampled -> {
        if (frame.rotationDegrees != 0 || frame.dataSize != geometry.previewSize) return null
        Matrix()
      }
    }
    if (snapshot.isMirrored) {
      applyHorizontalMirror(matrix, geometry.previewSize.width)
    }
    return matrix
  }

  internal val retryGeneration: Int
    get() {
      return _retryGeneration.intValue
    }

  /** 最近一次开始显示的会话，停止后保留，使旧画面在新会话首帧前维持原布局 */
  internal val displayedSession: State<PreviewSession?> = _displayedSession

  @AnyThread
  internal fun currentTransformIdentity(): CameraFrameTransformIdentity? {
    return _snapshot.get().transformIdentity
  }

  @AnyThread
  internal fun currentFrameTransform(activeSession: PreviewSession?): FrameTransformSnapshot {
    val snapshot = _snapshot.get()
    val session = activeSession?.takeIf { it === snapshot.session }
    return FrameTransformSnapshot(
      session = session,
      transformIdentity = if (session != null) snapshot.transformIdentity else null,
      focusState = if (session != null) snapshot.focusState else CameraFocusState.Inactive,
    )
  }

  /** 更新当前活动会话的对焦状态，不轮换 transform identity */
  @MainThread
  internal fun updateFocusState(session: PreviewSession, focusState: CameraFocusState) {
    val current = _snapshot.get()
    if (current.session !== session) return
    if (current.focusState != focusState) {
      _snapshot.set(current.copy(focusState = focusState))
    }
    _focusState.value = focusState
  }

  /** 切换当前活动会话在相机错误暂停与恢复时的对焦状态与主动对焦能力，不轮换 transform identity */
  @MainThread
  internal fun setSessionFocusActive(session: PreviewSession, isActive: Boolean) {
    if (_snapshot.get().session !== session) return
    updateFocusState(session, if (isActive) session.initialFocusState() else CameraFocusState.Inactive)
    _isRequestFocusSupported.value = if (isActive) session.focusCapability.isRequestFocusSupported else null
  }

  @MainThread
  internal fun updatePreviewLayout(previewSize: IntSize, contentScale: ContentScale, mirrorMode: CameraMirrorMode) {
    publish { it.copy(previewSize = previewSize, contentScale = contentScale, mirrorMode = mirrorMode) }
  }

  /** 预览首帧已经上屏，开始发布坐标变换 */
  @MainThread
  internal fun startSession(session: PreviewSession) {
    val focusState = session.initialFocusState()
    publish { it.copy(session = session, focusState = focusState) }
    _displayedSession.value = session
    _previewResolution.value = session.resolution
    _focusState.value = focusState
    _isRequestFocusSupported.value = session.focusCapability.isRequestFocusSupported
    _sessionFailure = null
    updateFailure()
  }

  @MainThread
  internal fun clearSession(session: PreviewSession) {
    if (_snapshot.get().session !== session) return
    publish { it.copy(session = null, focusState = CameraFocusState.Inactive) }
    _previewResolution.value = IntSize.Zero
    _focusState.value = CameraFocusState.Inactive
    _isRequestFocusSupported.value = null
  }

  @MainThread
  internal fun reportSessionFailure(error: Throwable) {
    _sessionFailure = error
    updateFailure()
  }

  @MainThread
  internal fun clearSessionFailure() {
    if (_sessionFailure == null) return
    _sessionFailure = null
    updateFailure()
  }

  @MainThread
  internal fun updateDevicesFailure(error: Throwable?) {
    _devicesFailure = error
    updateFailure()
  }

  /** 截取当前预览区域并按 [mirrorMode] 渲染输出图片，[capture] 返回包含平台镜像的预览控件画面 */
  @MainThread
  internal fun capturePreviewBitmap(mirrorMode: CameraMirrorMode, capture: () -> Bitmap?): Bitmap? {
    return capturePreviewBitmap(_snapshot.get(), mirrorMode, capture)
  }

  /** 截取当前预览区域并生成移除平台镜像的采样帧 */
  @MainThread
  internal fun captureSampledFrame(capture: () -> Bitmap?): CameraFrame.PreviewSampled? {
    val snapshot = _snapshot.get()
    val transformIdentity = snapshot.transformIdentity ?: return null
    val bitmap = capturePreviewBitmap(snapshot, CameraMirrorMode.Off, capture) ?: return null
    return CameraFrame.PreviewSampled(
      data = bitmap,
      rotationDegrees = 0,
      transformIdentity = transformIdentity,
      focusState = snapshot.focusState,
    )
  }

  @MainThread
  internal fun syncDevicesState(devicesState: CameraDevicesState, devicesRefreshVersion: Int) {
    _devicesState = devicesState
    if (!isRetryRefreshPending(devicesState, devicesRefreshVersion)) {
      clearPendingRetryRefresh()
    }
  }

  internal fun isRetryRefreshPending(devicesState: CameraDevicesState, devicesRefreshVersion: Int): Boolean {
    return _pendingRetryDevicesState === devicesState &&
      devicesRefreshVersion == _pendingRetryRefreshVersion
  }

  @MainThread
  internal fun notifyFrameProcessorUpdated() {
    _sessionController?.onFrameProcessorUpdated()
  }

  @MainThread
  internal fun attachSessionController(controller: CameraSessionController) {
    _sessionController = controller
  }

  @MainThread
  internal fun detachSessionController(controller: CameraSessionController) {
    if (_sessionController === controller) _sessionController = null
  }

  @MainThread
  internal fun reset() {
    _sessionController = null
    _devicesState = null
    clearPendingRetryRefresh()
    _snapshot.set(PreviewSnapshot())
    _displayedSession.value = null
    _previewResolution.value = IntSize.Zero
    _focusState.value = CameraFocusState.Inactive
    _isRequestFocusSupported.value = null
    _sessionFailure = null
    _devicesFailure = null
    updateFailure()
    _retryGeneration.intValue = 0
  }

  private fun clearPendingRetryRefresh() {
    _pendingRetryDevicesState = null
    _pendingRetryRefreshVersion = 0
  }

  private fun updateFailure() {
    _failure.value = _sessionFailure ?: _devicesFailure
  }

  /** 会话、布局、缩放或目标镜像任一变化都会轮换 transform identity，使旧 token 失效 */
  private fun publish(update: (PreviewSnapshot) -> PreviewSnapshot) {
    val current = _snapshot.get()
    val next = update(current)
    val geometry = next.session?.let { session ->
      calculatePreviewGeometry(session.contentSize, next.previewSize, next.contentScale)
    }
    val isMirrored = next.session?.let { session ->
      next.mirrorMode.isMirrored(session.isPreviewMirrored)
    } ?: false
    val isChanged = next.session !== current.session ||
      geometry != current.geometry ||
      next.contentScale != current.contentScale ||
      isMirrored != current.isMirrored
    val hasValidRawFrame = next.session?.rawFrame?.let { raw ->
      raw.bufferSize.width > 0 && raw.bufferSize.height > 0 &&
        raw.cropRect.width > 0 && raw.cropRect.height > 0
    } != false
    val transformIdentity = when {
      geometry == null || !hasValidRawFrame -> null
      isChanged -> CameraFrameTransformIdentity()
      else -> current.transformIdentity
    }
    _snapshot.set(next.copy(isMirrored = isMirrored, geometry = geometry, transformIdentity = transformIdentity))
  }
}

internal class FrameTransformSnapshot(
  val session: PreviewSession?,
  val transformIdentity: CameraFrameTransformIdentity?,
  val focusState: CameraFocusState = CameraFocusState.Inactive,
)

private data class PreviewSnapshot(
  val session: PreviewSession? = null,
  val focusState: CameraFocusState = CameraFocusState.Inactive,
  val transformIdentity: CameraFrameTransformIdentity? = null,
  val previewSize: IntSize = IntSize.Zero,
  val contentScale: ContentScale = ContentScale.Crop,
  val mirrorMode: CameraMirrorMode = CameraMirrorMode.Auto,
  val isMirrored: Boolean = false,
  val geometry: PreviewGeometry? = null,
)

private fun PreviewSession.initialFocusState(): CameraFocusState {
  return if (focusCapability.isFocusSupported) {
    CameraFocusState.Inactive
  } else {
    CameraFocusState.Unsupported
  }
}

/** 按快照几何与平台镜像差异截取并渲染预览画面 */
private fun capturePreviewBitmap(
  snapshot: PreviewSnapshot,
  mirrorMode: CameraMirrorMode,
  capture: () -> Bitmap?,
): Bitmap? {
  val session = snapshot.session ?: return null
  val geometry = snapshot.geometry ?: return null
  val source = capture() ?: return null
  val shouldMirror = mirrorMode.isMirrored(session.isPreviewMirrored) != session.isPreviewMirrored
  return renderPreviewBitmap(source, geometry, shouldMirror)
}
