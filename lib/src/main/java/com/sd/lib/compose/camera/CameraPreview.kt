package com.sd.lib.compose.camera

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.View
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Compose 摄像头预览
 *
 * [cameraId] 是不透明的摄像头标识，为 `null` 时选择设备列表中的第一项。
 * [mirrorMode] 只影响预览和坐标矩阵，不修改帧数据。
 * [displayRotation] 为 `null` 时监听当前 View 所在显示器，也可以传入 `Surface.ROTATION_*` 覆盖系统方向。
 * [frameProcessor] 控制是否在后台分析单线程同步接收最新帧。
 * `onError` 报告全部普通异常，需要重新枚举设备或重建相机会话的当前故障同时发布到 [CameraPreviewState.failure]。
 * 调用方必须在组合本组件前取得 `android.permission.CAMERA` 权限。
 */
@Composable
fun CameraPreview(
  modifier: Modifier = Modifier,
  state: CameraPreviewState = rememberCameraPreviewState(),
  devicesState: CameraDevicesState = rememberCameraDevicesState(),
  cameraId: String? = null,
  mirrorMode: CameraMirrorMode = CameraMirrorMode.Auto,
  contentScale: ContentScale = ContentScale.Crop,
  displayRotation: Int? = null,
  onError: (Throwable) -> Unit = {},
  frameProcessor: FrameProcessor = FrameProcessor.None,
) {
  cameraId?.also { require(it.isNotBlank()) { "cameraId must not be blank." } }
  displayRotation?.also { rotation ->
    require(rotation in Surface.ROTATION_0..Surface.ROTATION_270) {
      "displayRotation must be a Surface.ROTATION_* value."
    }
  }
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val currentOnError by rememberUpdatedState(onError)
  val currentFrameProcessor by rememberUpdatedState(frameProcessor)
  val errorDispatcher = remember { MainThreadErrorDispatcher { error -> currentOnError(error) } }
  val analysisExecutor = remember { CameraAnalysisExecutor() }
  var previewView by remember { mutableStateOf<PreviewView?>(null) }
  var previewSize by remember { mutableStateOf(IntSize.Zero) }

  val devices by devicesState.devices
  val hasLoadedDevices by devicesState.hasLoadedDevices
  val devicesRefreshVersion by devicesState.refreshVersion
  val selectedDevice = devices.findDevice(cameraId)
  val displayedSession by state.displayedSession
  // 会话上屏前按镜头方向预估平台镜像
  val isPreviewMirrored = displayedSession?.isPreviewMirrored ?: (selectedDevice?.lens == CameraLens.Front)
  val targetMirrored = mirrorMode.isMirrored(isPreviewMirrored)
  val effectiveDisplayRotation = displayRotation ?: rememberDisplayRotation()
  val retryGeneration = state.retryGeneration
  val frameMode = frameProcessor.mode()
  val hasValidPreviewSize = previewSize.width > 0 && previewSize.height > 0
  val isRetryPending = state.isRetryRefreshPending(devicesState, devicesRefreshVersion)

  SideEffect {
    state.syncDevicesState(devicesState, devicesRefreshVersion)
    state.updatePreviewLayout(previewSize, contentScale, mirrorMode)
    state.notifyFrameProcessorUpdated()
  }

  DisposableEffect(state) {
    onDispose { state.reset() }
  }

  DisposableEffect(errorDispatcher, analysisExecutor) {
    onDispose {
      errorDispatcher.close()
      analysisExecutor.close()
    }
  }

  LaunchedEffect(state, devicesState, devicesRefreshVersion) {
    if (state.isRetryRefreshPending(devicesState, devicesRefreshVersion)) return@LaunchedEffect
    val error = devicesState.error.value
    state.updateDevicesFailure(error)
    error?.also(errorDispatcher::dispatch)
  }

  val currentPreviewView = previewView
  DisposableEffect(
    currentPreviewView,
    hasValidPreviewSize,
    hasLoadedDevices,
    isRetryPending,
    lifecycleOwner,
    state,
    cameraId,
    selectedDevice?.cameraId,
    effectiveDisplayRotation,
    frameMode,
    retryGeneration,
  ) {
    if (currentPreviewView == null || !hasValidPreviewSize || !hasLoadedDevices || isRetryPending) {
      return@DisposableEffect onDispose { }
    }
    val session = CameraSession(
      context = context,
      lifecycleOwner = lifecycleOwner,
      previewView = currentPreviewView,
      state = state,
      config = CameraSessionConfig(
        cameraId = cameraId,
        displayRotation = effectiveDisplayRotation,
        frameMode = frameMode,
        previewViewSize = previewSize,
      ),
      frameProcessor = { currentFrameProcessor },
      analysisExecutor = analysisExecutor,
      // retry() 之后旧会话的迟到故障不再写入状态
      onFailure = { error ->
        if (state.retryGeneration == retryGeneration) state.reportSessionFailure(error)
      },
      onError = errorDispatcher::dispatch,
    )
    session.start()
    state.attachSessionController(session)
    onDispose {
      state.detachSessionController(session)
      session.close()
    }
  }

  Box(
    modifier = modifier
      .clipToBounds()
      .onSizeChanged { size ->
        previewSize = size
        // 在当次布局同步更新坐标快照，不等下一次重组
        state.updatePreviewLayout(size, contentScale, mirrorMode)
      },
  ) {
    AndroidView(
      factory = { viewContext ->
        PreviewView(viewContext).apply {
          // TextureView 实现才支持自定义旋转、截图和父布局裁剪
          implementationMode = PreviewView.ImplementationMode.COMPATIBLE
          scaleType = PreviewView.ScaleType.FILL_CENTER
        }.also { previewView = it }
      },
      modifier = Modifier.previewContent(
        contentSize = displayedSession?.contentSize,
        contentScale = contentScale,
        isFlipped = targetMirrored != isPreviewMirrored,
      ),
    )
  }
}

/** 监听当前 View 所在显示器的旋转，包括不会触发 Configuration 变化的 180° 旋转 */
@Composable
private fun rememberDisplayRotation(): Int {
  val context = LocalContext.current
  val view = LocalView.current
  var rotation by remember(view) {
    mutableIntStateOf(view.display?.rotation ?: Surface.ROTATION_0)
  }

  DisposableEffect(context, view) {
    val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    fun updateRotation(displayId: Int? = null) {
      val display = view.display ?: return
      if (displayId == null || display.displayId == displayId) {
        rotation = display.rotation
      }
    }

    val displayListener = object : DisplayManager.DisplayListener {
      override fun onDisplayAdded(displayId: Int) {
        updateRotation(displayId)
      }

      override fun onDisplayChanged(displayId: Int) {
        updateRotation(displayId)
      }

      override fun onDisplayRemoved(displayId: Int) {
      }
    }
    val attachStateListener = object : View.OnAttachStateChangeListener {
      override fun onViewAttachedToWindow(view: View) {
        updateRotation()
      }

      override fun onViewDetachedFromWindow(view: View) {
      }
    }

    displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    view.addOnAttachStateChangeListener(attachStateListener)
    updateRotation()
    onDispose {
      view.removeOnAttachStateChangeListener(attachStateListener)
      displayManager.unregisterDisplayListener(displayListener)
    }
  }
  return rotation
}

/** 始终排入主线程队列，使用户回调位于库内部 `try/catch` 之外；关闭后丢弃尚未送达的错误 */
internal class MainThreadErrorDispatcher(
  private val onError: (Throwable) -> Unit,
) : AutoCloseable {
  private val _handler = Handler(Looper.getMainLooper())

  @Volatile
  private var _closed = false

  fun dispatch(error: Throwable) {
    _handler.post {
      if (!_closed) onError(error)
    }
  }

  override fun close() {
    _closed = true
  }
}
