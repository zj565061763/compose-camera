package com.sd.lib.compose.camera

import android.content.Context
import android.graphics.Bitmap
import android.util.Rational
import android.util.Size
import androidx.annotation.MainThread
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.ResolutionInfo
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer

internal data class CameraSessionConfig(
  val cameraId: String?,
  val displayRotation: Int,
  val frameMode: FrameProcessorMode,
  val previewViewSize: IntSize,
)

/** 管理单次 CameraX 生命周期绑定，除帧与捕获回调外均在主线程执行，关闭后忽略迟到回调 */
internal class CameraSession(
  private val context: Context,
  private val lifecycleOwner: LifecycleOwner,
  private val previewView: PreviewView,
  private val state: CameraPreviewState,
  private val config: CameraSessionConfig,
  private val frameProcessor: () -> FrameProcessor,
  private val analysisExecutor: CameraAnalysisExecutor,
  private val onFailure: (Throwable) -> Unit,
  private val onError: (Throwable) -> Unit,
) : CameraSessionController, AutoCloseable {
  private val _mainExecutor = ContextCompat.getMainExecutor(context)
  private val _streamObserver = Observer(::onStreamStateChanged)
  private val _cameraStateObserver = Observer(::onCameraStateChanged)
  private val _lifecycleObserver = LifecycleEventObserver { _, event -> onLifecycleEvent(event) }

  private var _closed = false
  private var _isLifecycleStarted = false
  private var _provider: ProcessCameraProvider? = null
  private var _camera: Camera? = null
  private var _preview: Preview? = null
  private var _analysis: ImageAnalysis? = null

  private var _rawAnalyzer: RawFrameAnalyzer? = null
  private var _sampler: PreviewFrameSampler? = null
  private var _focusController: CameraFocusController? = null

  @Volatile
  private var _activeSession: PreviewSession? = null
  private var _isWorkActive = false
  private var _hasSeenIdleStream = false
  private var _reportedError: CameraState.StateError? = null

  private val _focusStateMonitor = CameraFocusStateMonitor(_mainExecutor) { focusState ->
    _activeSession?.also { session ->
      state.updateFocusState(session, focusState)
    }
  }

  val isSamplerRunning: Boolean
    get() {
      return _sampler?.isRunning == true
    }

  @MainThread
  fun start() {
    ProcessCameraProvider.getInstance(context).addCallback(_mainExecutor) { result ->
      if (_closed) return@addCallback
      result.fold(onSuccess = ::bind, onFailure = ::fail)
    }
  }

  @MainThread
  override fun takeScreenshot(mirrorMode: CameraMirrorMode): Bitmap? {
    if (_closed) return null
    return try {
      state.capturePreviewBitmap(mirrorMode, previewView::getBitmap)
    } catch (error: Exception) {
      onError(error)
      null
    }
  }

  @MainThread
  override fun requestFocus() {
    if (!_closed) _focusController?.requestFocus()
  }

  @MainThread
  override fun onFrameProcessorUpdated() {
    if (!_closed) _sampler?.onProcessorUpdated()
  }

  /** 只解绑本会话创建的用例，不影响进程内其他 CameraX 使用方 */
  @MainThread
  override fun close() {
    if (_closed) return
    _closed = true
    _isLifecycleStarted = false
    stopActiveSession()
    _focusStateMonitor.close()
    _focusController?.close()
    _sampler?.close()
    detachRawAnalyzer()
    lifecycleOwner.lifecycle.removeObserver(_lifecycleObserver)
    previewView.previewStreamState.removeObserver(_streamObserver)
    _camera?.cameraInfo?.cameraState?.removeObserver(_cameraStateObserver)
    _preview?.surfaceProvider = null
    _provider?.unbind(*listOfNotNull(_preview, _analysis).toTypedArray())
  }

  private fun bind(provider: ProcessCameraProvider) {
    // CameraX 会静默忽略已销毁 LifecycleOwner 的绑定
    if (_closed || lifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
    val (cameraInfo, resolvedCameraId) = provider.findCamera(context, config.cameraId)
      ?: run {
        fail(cameraSelectionException(config.cameraId))
        return
      }

    var preview: Preview? = null
    var analysis: ImageAnalysis? = null
    var rawAnalyzer: RawFrameAnalyzer? = null
    var sampler: PreviewFrameSampler? = null
    val focusCapability: CameraFocusCapability
    val camera = try {
      val rotation = config.displayRotation
      val aspectRatio = chooseAspectRatio(config.previewViewSize, cameraInfo.getSensorRotationDegrees(rotation))
      focusCapability = cameraInfo.focusCapability()
      preview = buildPreviewUseCase(
        rotation = rotation,
        aspectRatio = aspectRatio,
        focusCapability = focusCapability,
        onCaptureAfState = _focusStateMonitor::onCaptureAfState,
      ).also { it.surfaceProvider = previewView.surfaceProvider }

      when (config.frameMode) {
        FrameProcessorMode.None -> Unit
        FrameProcessorMode.Preview -> {
          val analyzer = createRawAnalyzer().also { rawAnalyzer = it }
          analysis = ImageAnalysis.Builder()
            .setTargetRotation(rotation)
            .setResolutionSelector(resolutionSelector(aspectRatio, maxAnalysisSize(aspectRatio)))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(analyzer.executor(analysisExecutor), analyzer) }
        }
        FrameProcessorMode.PreviewSampled -> {
          sampler = PreviewFrameSampler(
            frameProcessor = frameProcessor,
            captureFrame = { state.captureSampledFrame(previewView::getBitmap) },
            analysisExecutor = analysisExecutor,
            onError = onError,
          )
        }
      }

      // FIT 忽略外部宽高比，只把预览和分析帧裁剪到两者共同的最大视野
      val viewPort = ViewPort.Builder(Rational(1, 1), rotation).setScaleType(ViewPort.FIT).build()
      val useCases = UseCaseGroup.Builder()
        .setViewPort(viewPort)
        .addUseCase(preview)
        .also { builder -> analysis?.also(builder::addUseCase) }
        .build()

      provider.bindToLifecycle(lifecycleOwner, cameraInfo.cameraSelector, useCases)
    } catch (error: Exception) {
      _focusStateMonitor.close()
      sampler?.close()
      rawAnalyzer?.close()
      analysis?.clearAnalyzer()
      preview?.setSurfaceProvider(null)
      fail(cameraOpenException(resolvedCameraId, error))
      return
    }

    _provider = provider
    _camera = camera
    _preview = preview
    _analysis = analysis
    _rawAnalyzer = rawAnalyzer
    _sampler = sampler
    _focusController = CameraFocusController(
      operations = CameraXFocusOperations(camera, _mainExecutor, focusCapability),
      onError = onError,
    )
    _isLifecycleStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    lifecycleOwner.lifecycle.addObserver(_lifecycleObserver)
    camera.cameraInfo.cameraState.observeForever(_cameraStateObserver)
    previewView.previewStreamState.observeForever(_streamObserver)
  }

  private fun onStreamStateChanged(streamState: PreviewView.StreamState) {
    if (_closed) return
    if (streamState != PreviewView.StreamState.STREAMING) {
      _hasSeenIdleStream = true
      stopActiveSession()
      return
    }
    // 重新绑定时 PreviewView 可能仍保留上一个会话的 STREAMING，需先经过非 STREAMING 状态
    if (!_hasSeenIdleStream || _activeSession != null) return
    val session = createPreviewSession() ?: return
    _activeSession = session
    _isWorkActive = true
    state.startSession(session)
    startSessionWorkers(session)
  }

  private fun createPreviewSession(): PreviewSession? {
    val camera = _camera ?: return null
    val previewInfo = _preview?.resolutionInfo ?: return null
    val analysisInfo = _analysis?.let { it.resolutionInfo ?: return null }
    return PreviewSession(
      contentSize = previewInfo.cropSize().rotate(previewInfo.rotationDegrees),
      isPreviewMirrored = camera.cameraInfo.resolveCameraLensOrNull() == CameraLens.Front,
      resolution = (analysisInfo ?: previewInfo).resolution.toIntSize(),
      rawFrame = analysisInfo?.let { info ->
        RawFrameLayout(
          bufferSize = info.resolution.toIntSize(),
          cropRect = info.cropRect.let { IntRect(it.left, it.top, it.right, it.bottom) },
          rotationDegrees = info.rotationDegrees,
        )
      },
      focusCapability = _focusController?.capability ?: CameraFocusCapability.Unsupported,
    )
  }

  private fun stopActiveSession() {
    val session = _activeSession
    _activeSession = null
    if (_isWorkActive) {
      _isWorkActive = false
      stopSessionWorkers()
    }
    if (session != null) {
      resetRawAnalyzer()
      state.clearSession(session)
    }
  }

  private fun startSessionWorkers(session: PreviewSession) {
    if (session.focusCapability.isFocusSupported) {
      _focusStateMonitor.onSessionStarted()
    }
    _focusController?.onSessionStarted()
    _sampler?.start()
  }

  private fun stopSessionWorkers() {
    _focusStateMonitor.onSessionStopped()
    _focusController?.onSessionStopped()
    _sampler?.stop()
  }

  private fun onLifecycleEvent(event: Lifecycle.Event) {
    if (_closed) return
    when (event) {
      Lifecycle.Event.ON_START -> {
        _isLifecycleStarted = true
        attachRawAnalyzerIfNeeded()
      }
      Lifecycle.Event.ON_STOP,
      Lifecycle.Event.ON_DESTROY -> {
        _isLifecycleStarted = false
        detachRawAnalyzer()
      }
      else -> Unit
    }
  }

  private fun createRawAnalyzer(): RawFrameAnalyzer {
    return RawFrameAnalyzer(
      frameProcessor = frameProcessor,
      currentFrameTransform = { state.currentFrameTransform(_activeSession) },
      onError = onError,
    )
  }

  private fun attachRawAnalyzerIfNeeded() {
    if (_closed || !_isLifecycleStarted || _rawAnalyzer != null) return
    val analysis = _analysis ?: return
    val analyzer = createRawAnalyzer().also { _rawAnalyzer = it }
    analysis.setAnalyzer(analyzer.executor(analysisExecutor), analyzer)
  }

  private fun detachRawAnalyzer() {
    _rawAnalyzer?.close()
    _rawAnalyzer = null
    _analysis?.clearAnalyzer()
  }

  private fun resetRawAnalyzer() {
    detachRawAnalyzer()
    attachRawAnalyzerIfNeeded()
  }

  fun onCameraStateChanged(cameraState: CameraState) {
    if (_closed) return
    val error = cameraState.error
    // 重连期间会经过无错误的 PENDING_OPEN / OPENING / CLOSING 过渡态，仅在回到 OPEN 或 CLOSED 稳定态时清空去重记录
    if (error != null) {
      if (error != _reportedError) {
        fail(cameraStateException(cameraState.type, error))
      }
      _reportedError = error
    } else if (cameraState.type == CameraState.Type.OPEN || cameraState.type == CameraState.Type.CLOSED) {
      _reportedError = null
    }
    val session = _activeSession ?: return
    if (cameraState.type == CameraState.Type.OPEN && error == null) {
      state.clearSessionFailure()
      if (!_isWorkActive) {
        _isWorkActive = true
        state.setSessionFocusActive(session, isActive = true)
        startSessionWorkers(session)
      }
    } else if (_isWorkActive) {
      _isWorkActive = false
      stopSessionWorkers()
      state.setSessionFocusActive(session, isActive = false)
    }
  }

  private fun fail(error: Throwable) {
    onFailure(error)
    onError(error)
  }
}

private fun cameraSelectionException(cameraId: String?): CameraPreviewException {
  return if (cameraId == null) {
    CameraPreviewException(
      reason = CameraPreviewException.Reason.NoAvailableCamera,
      message = "No camera is available.",
    )
  } else {
    CameraPreviewException(
      reason = CameraPreviewException.Reason.CameraNotFound,
      message = "Camera ID '$cameraId' is not available.",
    )
  }
}

private fun cameraOpenException(cameraId: String, cause: Exception): CameraPreviewException {
  return CameraPreviewException(
    reason = CameraPreviewException.Reason.CameraOpenFailed,
    message = "Failed to open or configure camera ID '$cameraId'.",
    cause = cause,
  )
}

/** 相机打开后发生的错误视为运行错误，其余视为打开失败 */
private fun cameraStateException(type: CameraState.Type, error: CameraState.StateError): CameraPreviewException {
  val isRuntimeError = type == CameraState.Type.OPEN || type == CameraState.Type.CLOSING
  return CameraPreviewException(
    reason = if (isRuntimeError) {
      CameraPreviewException.Reason.CameraRuntimeError
    } else {
      CameraPreviewException.Reason.CameraOpenFailed
    },
    message = "The camera reported error code ${error.code} in state $type.",
    cameraErrorCode = error.code,
    cause = error.cause,
  )
}

/** 构建预览用例，仅在具备对焦能力时挂载 `CONTROL_AF_STATE` 捕获回调 */
internal fun buildPreviewUseCase(
  rotation: Int,
  aspectRatio: Int,
  focusCapability: CameraFocusCapability,
  onCaptureAfState: (Int?) -> Unit,
): Preview {
  return Preview.Builder()
    .setTargetRotation(rotation)
    .setResolutionSelector(resolutionSelector(aspectRatio, maxSize = null))
    .also { builder ->
      if (focusCapability.isFocusSupported) {
        builder.setFocusStateCaptureCallback(onCaptureAfState)
      }
    }
    .build()
}

internal fun resolutionSelector(aspectRatio: Int, maxSize: Size?): ResolutionSelector {
  return ResolutionSelector.Builder()
    .setAspectRatioStrategy(AspectRatioStrategy(aspectRatio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
    .also { builder ->
      maxSize?.also { size ->
        builder.setResolutionStrategy(
          ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
        )
        builder.setResolutionFilter { supportedSizes, _ ->
          filterAnalysisSizes(supportedSizes, size)
        }
      }
    }
    .build()
}

/** 原始帧需要逐帧转换为 NV21，限制分辨率以控制拷贝开销 */
internal fun maxAnalysisSize(aspectRatio: Int): Size {
  return if (aspectRatio == AspectRatio.RATIO_16_9) Size(1280, 720) else Size(1280, 960)
}

internal fun filterAnalysisSizes(supportedSizes: List<Size>, maxSize: Size): List<Size> {
  val withinLimit = supportedSizes.filter { it.fitsWithin(maxSize) }
  if (withinLimit.isNotEmpty()) return withinLimit
  return supportedSizes.sortedBy { it.width.toLong() * it.height }
}

private fun Size.fitsWithin(maxSize: Size): Boolean {
  val maxLongSide = maxOf(maxSize.width, maxSize.height)
  val maxShortSide = minOf(maxSize.width, maxSize.height)
  return maxOf(width, height) <= maxLongSide && minOf(width, height) <= maxShortSide
}

private fun ResolutionInfo.cropSize(): IntSize {
  return IntSize(cropRect.width(), cropRect.height())
}

private fun Size.toIntSize(): IntSize {
  return IntSize(width, height)
}
