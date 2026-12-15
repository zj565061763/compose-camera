package com.sd.lib.compose.camera

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class CameraPreviewIntegrationTest {
  private val _composeRule = createAndroidComposeRule<CameraPreviewTestActivity>()

  @get:Rule
  val rules: TestRule = RuleChain
    .outerRule(GrantPermissionRule.grant(Manifest.permission.CAMERA))
    .around(_composeRule)

  @Test
  fun previewFrame_publishesNv21FrameWithRotationAndTransform() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val selectedCamera = ProcessCameraProvider.getInstance(context)
      .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .findCamera(context, cameraId = null)
    assumeTrue(selectedCamera != null)
    val (selectedCameraInfo, selectedCameraId) = checkNotNull(selectedCamera)
    val state = CameraPreviewState()
    val result = AtomicReference<FrameResult?>()
    val frameReceived = CountDownLatch(1)
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(
        modifier = Modifier.size(240.dp),
        state = state,
        displayRotation = Surface.ROTATION_0,
        onError = error::set,
        frameProcessor = FrameProcessor.Preview { frame ->
          if (result.get() == null && state.createTransformToPreview(frame) != null) {
            val bitmap = frame.toBitmap()
            result.set(
              FrameResult(
                size = IntSize(frame.width, frame.height),
                dataSize = frame.data.size,
                rotationDegrees = frame.rotationDegrees,
                bitmapSize = bitmap?.let { IntSize(it.width, it.height) },
                threadName = Thread.currentThread().name,
              ),
            )
            bitmap?.recycle()
            frameReceived.countDown()
          }
        },
      )
    }

    assertThat(frameReceived.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
    assertThat(error.get()).isNull()
    val frame = checkNotNull(result.get())
    assertThat(frame.size.width % 2).isEqualTo(0)
    assertThat(frame.size.height % 2).isEqualTo(0)
    assertThat(frame.dataSize).isEqualTo(frame.size.width * frame.size.height * 3 / 2)
    assertThat(frame.rotationDegrees).isEqualTo(selectedCameraInfo.getSensorRotationDegrees(Surface.ROTATION_0))
    assertThat(frame.bitmapSize).isEqualTo(frame.size)
    assertThat(frame.threadName).isEqualTo(CAMERA_ANALYSIS_THREAD_NAME)
    val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val supportedYuvSizes = manager.getCameraCharacteristics(selectedCameraId)
      .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
      ?.getOutputSizes(ImageFormat.YUV_420_888)
      ?.toList()
      .orEmpty()
    if (supportedYuvSizes.any { maxOf(it.width, it.height) <= 1280 && minOf(it.width, it.height) <= 960 }) {
      assertThat(maxOf(frame.size.width, frame.size.height)).isAtMost(1280)
      assertThat(minOf(frame.size.width, frame.size.height)).isAtMost(960)
    }
    _composeRule.runOnIdle { assertThat(state.previewResolution.value).isEqualTo(frame.size) }
  }

  @Test
  fun sampledFrame_matchesPreviewSizeAndCoordinates() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    val result = AtomicReference<Pair<IntSize, String>?>()
    val frameReceived = CountDownLatch(1)
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(
        modifier = Modifier.size(240.dp),
        state = state,
        onError = error::set,
        frameProcessor = FrameProcessor.PreviewSampled(intervalMillis = 100) { frame ->
          if (result.get() == null && frame.rotationDegrees == 0 && state.createTransformToPreview(frame) != null) {
            result.set(IntSize(frame.data.width, frame.data.height) to Thread.currentThread().name)
            frameReceived.countDown()
          }
        },
      )
    }

    assertThat(frameReceived.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
    assertThat(error.get()).isNull()
    val (size, threadName) = checkNotNull(result.get())
    assertThat(size).isEqualTo(dpSize(240))
    assertThat(threadName).isEqualTo(CAMERA_ANALYSIS_THREAD_NAME)
  }

  @Test
  fun takeScreenshot_returnsPreviewSizedBitmapWithRequestedMirror() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    var isShown by mutableStateOf(true)
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      if (isShown) CameraPreview(modifier = Modifier.size(240.dp), state = state, onError = error::set)
    }
    waitForSession(state, error)
    _composeRule.waitForIdle()

    // 真机首帧刚打开时可能处于自动曝光跳变阶段，等待连续两次截图画面稳定后校验镜像一致性
    _composeRule.waitUntil(TIMEOUT_MILLIS) {
      _composeRule.runOnUiThread {
        val mirrored = state.takeScreenshot(CameraMirrorMode.On) ?: return@runOnUiThread false
        val unmirrored = state.takeScreenshot(CameraMirrorMode.Off)
        if (unmirrored == null) {
          mirrored.recycle()
          return@runOnUiThread false
        }
        try {
          val expectedSize = dpSize(240)
          IntSize(mirrored.width, mirrored.height) == expectedSize &&
            IntSize(unmirrored.width, unmirrored.height) == expectedSize &&
            mirroredDifference(mirrored, unmirrored) < 16.0
        } finally {
          mirrored.recycle()
          unmirrored.recycle()
        }
      }
    }
    isShown = false
    _composeRule.runOnIdle { assertThat(state.takeScreenshot()).isNull() }
  }

  @Test
  fun contentScaleFit_placesPreviewInsideTransparentLetterbox() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(
        modifier = Modifier.size(width = 300.dp, height = 60.dp),
        state = state,
        contentScale = ContentScale.Fit,
        onError = error::set,
      )
    }
    waitForSession(state, error)

    _composeRule.runOnIdle {
      val previewView = checkNotNull(findPreviewView(_composeRule.activity.window.decorView))
      val contentSize = checkNotNull(state.displayedSession.value).contentSize
      val previewSize = dpSize(300, 60)
      // 预览控件保持相机内容比例，并在宽度方向居中留边
      assertThat(previewView.height).isEqualTo(previewSize.height)
      assertThat(previewView.width.toFloat() / previewView.height)
        .isWithin(0.02f).of(contentSize.width.toFloat() / contentSize.height)
      assertThat(previewView.width).isLessThan(previewSize.width)

      val screenshot = checkNotNull(state.takeScreenshot())
      assertThat(Color.alpha(screenshot.getPixel(0, screenshot.height / 2))).isEqualTo(0)
      assertThat(Color.alpha(screenshot.getPixel(screenshot.width / 2, screenshot.height / 2))).isEqualTo(255)
      screenshot.recycle()
    }
  }

  @Test
  fun missingCameraId_reportsNotFoundWithoutFallback() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(modifier = Modifier.size(240.dp), state = state, cameraId = "missing-camera", onError = error::set)
    }

    _composeRule.waitUntil(TIMEOUT_MILLIS) { error.get() != null }
    _composeRule.runOnIdle {
      val failure = state.failure.value as CameraPreviewException
      assertThat(failure).isSameInstanceAs(error.get())
      assertThat(failure.reason).isEqualTo(CameraPreviewException.Reason.CameraNotFound)
      assertThat(state.displayedSession.value).isNull()
    }
  }

  @Test
  fun exactCameraId_startsEveryAvailableCamera() {
    val cameras = cameraInfos().mapNotNull { info -> info.cameraIdOrNull()?.let { id -> id to info } }
    assumeTrue(cameras.isNotEmpty())
    val state = CameraPreviewState()
    var cameraId by mutableStateOf<String?>(null)
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(modifier = Modifier.size(240.dp), state = state, cameraId = cameraId, onError = error::set)
    }
    cameras.forEach { (id, info) ->
      val previousSession = _composeRule.runOnIdle {
        cameraId = id
        state.displayedSession.value
      }
      _composeRule.waitUntil(TIMEOUT_MILLIS) {
        error.get() != null || (state.currentTransformIdentity() != null && state.displayedSession.value !== previousSession)
      }
      assertThat(error.get()).isNull()
      _composeRule.runOnIdle {
        assertThat(state.previewResolution.value).isNotEqualTo(IntSize.Zero)
        val capability = info.focusCapability()
        assertThat(state.isRequestFocusSupported.value).isEqualTo(capability.isRequestFocusSupported)
        if (capability.isFocusSupported) {
          assertThat(state.focusState.value).isNotEqualTo(CameraFocusState.Unsupported)
        } else {
          assertThat(state.focusState.value).isEqualTo(CameraFocusState.Unsupported)
        }
      }
    }
  }

  @Test
  fun devicesState_listsCamerasInPlatformOrder() {
    assumeCameraAvailable()
    lateinit var devicesState: CameraDevicesState
    _composeRule.setContent { devicesState = rememberCameraDevicesState() }

    _composeRule.waitUntil(TIMEOUT_MILLIS) { devicesState.hasLoadedDevices.value }
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val platformIds = (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager).cameraIdList.toList()
    val deviceIds = _composeRule.runOnIdle { devicesState.devices.value.map { it.cameraId } }
    assertThat(deviceIds).containsExactlyElementsIn(cameraInfos().mapNotNull { it.cameraIdOrNull() })
    assertThat(deviceIds).isEqualTo(platformIds.filter { it in deviceIds })
  }

  @Test
  fun retry_restartsSessionWithNewTransform() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(modifier = Modifier.size(240.dp), state = state, onError = error::set)
    }
    waitForSession(state, error)
    val (session, token) = _composeRule.runOnIdle {
      val token = CameraFrameTransformToken(state.currentTransformIdentity())
      val session = state.displayedSession.value
      state.retry()
      session to token
    }

    _composeRule.waitUntil(TIMEOUT_MILLIS) {
      state.currentTransformIdentity() != null && state.displayedSession.value !== session
    }
    assertThat(error.get()).isNull()
    _composeRule.runOnIdle { assertThat(state.isFrameTransformCurrent(token)).isFalse() }
  }

  @Test
  fun retry_waitsForPendingRefreshAndHandlesConsecutiveRetries() {
    val source = QueuedDevicesSource()
    val devicesState = CameraDevicesState()
    val loader = CameraDevicesLoader(devicesState, source)
    val state = CameraPreviewState()
    val errors = CopyOnWriteArrayList<Throwable>()
    _composeRule.runOnIdle {
      devicesState.attachRefreshAction(loader::refresh)
      loader.refresh()
    }

    _composeRule.setContent {
      CameraPreview(
        modifier = Modifier.size(240.dp),
        state = state,
        devicesState = devicesState,
        onError = errors::add,
      )
    }

    val error1 = IllegalStateException("load-1")
    _composeRule.runOnIdle { source.completeNext(Result.failure(error1)) }
    _composeRule.runOnIdle {
      assertThat(state.failure.value).isSameInstanceAs(error1)
      assertThat(errors).containsExactly(error1)
    }

    // 第一次 retry() 立即清空故障并触发刷新，刷新完成前不得写回旧错误
    _composeRule.runOnIdle { state.retry() }
    _composeRule.runOnIdle {
      assertThat(source.pendingCount).isEqualTo(1)
      assertThat(state.failure.value).isNull()
      assertThat(errors).containsExactly(error1)
    }

    // 同一次主线程轮次内前一次刷新失败且紧接着再次 retry()，第二次刷新不得被跳过或被旧错误覆盖
    val error2 = IllegalStateException("load-2")
    _composeRule.runOnIdle {
      source.completeNext(Result.failure(error2))
      state.retry()
    }
    _composeRule.runOnIdle {
      assertThat(source.pendingCount).isEqualTo(1)
      assertThat(state.failure.value).isNull()
      assertThat(errors).containsExactly(error1)
    }

    val error3 = IllegalStateException("load-3")
    _composeRule.runOnIdle { source.completeNext(Result.failure(error3)) }
    _composeRule.runOnIdle {
      assertThat(state.failure.value).isSameInstanceAs(error3)
      assertThat(errors).containsExactly(error1, error3).inOrder()
    }

    // 刷新进行中连续调用 retry() 时忽略旧请求结果，只发布最新一次刷新结果
    _composeRule.runOnIdle { state.retry() }
    _composeRule.runOnIdle { state.retry() }
    _composeRule.runOnIdle {
      assertThat(source.pendingCount).isEqualTo(2)
      source.completeNext(Result.failure(IllegalStateException("stale")))
    }
    _composeRule.runOnIdle {
      assertThat(state.failure.value).isNull()
    }

    val error4 = IllegalStateException("load-4")
    _composeRule.runOnIdle { source.completeNext(Result.failure(error4)) }
    _composeRule.runOnIdle {
      assertThat(state.failure.value).isSameInstanceAs(error4)
      assertThat(errors).containsExactly(error1, error3, error4).inOrder()
      loader.close()
    }
  }

  @Test
  fun layoutMirrorAndCallbackChanges_updateTransformWithoutRestartingSession() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    var size by mutableStateOf(240)
    var mirrorMode by mutableStateOf(CameraMirrorMode.Auto)
    var processor by mutableStateOf(FrameProcessor.Preview {})
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(
        modifier = Modifier.size(size.dp),
        state = state,
        mirrorMode = mirrorMode,
        onError = error::set,
        frameProcessor = processor,
      )
    }
    waitForSession(state, error)
    val session = checkNotNull(_composeRule.runOnIdle { state.displayedSession.value })
    // 选择与当前显示状态相反的镜像模式，确保目标镜像确实变化
    val flippedMirrorMode = if (session.isPreviewMirrored) CameraMirrorMode.Off else CameraMirrorMode.On

    // 布局和镜像变化使旧 token 失效，回调实例变化不影响坐标变换
    val changes = listOf<Triple<String, Boolean, () -> Unit>>(
      Triple("size", false) { size = 200 },
      Triple("mirror", false) { mirrorMode = flippedMirrorMode },
      Triple("callback", true) { processor = FrameProcessor.Preview {} },
    )
    changes.forEach { (name, keepsToken, change) ->
      val token = _composeRule.runOnIdle {
        CameraFrameTransformToken(state.currentTransformIdentity()).also { change() }
      }
      _composeRule.runOnIdle {
        assertWithMessage(name).that(state.displayedSession.value).isSameInstanceAs(session)
        assertWithMessage(name).that(state.isFrameTransformCurrent(token)).isEqualTo(keepsToken)
      }
    }
    assertThat(error.get()).isNull()
  }

  @Test
  fun frameProcessorModeChange_restartsSession() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    var processor by mutableStateOf<FrameProcessor>(FrameProcessor.None)
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CameraPreview(modifier = Modifier.size(240.dp), state = state, onError = error::set, frameProcessor = processor)
    }
    waitForSession(state, error)
    val session = _composeRule.runOnIdle {
      state.displayedSession.value.also { processor = FrameProcessor.Preview {} }
    }

    _composeRule.waitUntil(TIMEOUT_MILLIS) {
      state.currentTransformIdentity() != null && state.displayedSession.value !== session
    }
    _composeRule.runOnIdle { assertThat(state.displayedSession.value?.rawFrame).isNotNull() }
  }

  @Test
  fun lifecycleStop_clearsSessionAndStartResumesPreview() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    val lifecycleOwner = _composeRule.runOnIdle { FakeLifecycleOwner().also { it.start() } }
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
        CameraPreview(modifier = Modifier.size(240.dp), state = state, onError = error::set)
      }
    }
    waitForSession(state, error)

    _composeRule.runOnIdle { lifecycleOwner.stop() }
    _composeRule.waitUntil(TIMEOUT_MILLIS) {
      state.currentTransformIdentity() == null && state.previewResolution.value == IntSize.Zero
    }
    _composeRule.runOnIdle {
      assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
      assertThat(state.isRequestFocusSupported.value).isNull()
    }

    _composeRule.runOnIdle { lifecycleOwner.start() }
    waitForSession(state, error)
    _composeRule.runOnIdle { lifecycleOwner.destroy() }
  }

  @Test
  fun lifecycleStopDuringQueuedRawFrame_resumesWithFreshTransform() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    val lifecycleOwner = _composeRule.runOnIdle { FakeLifecycleOwner().also { it.start() } }
    val error = AtomicReference<Throwable?>()
    val firstFrameEntered = CountDownLatch(1)
    val releaseFirstFrame = CountDownLatch(1)
    val resumed = AtomicBoolean(false)
    val firstToken = AtomicReference<CameraFrameTransformToken?>()
    val resumedFrameReceived = CountDownLatch(1)
    val resumedToken = AtomicReference<CameraFrameTransformToken?>()
    val resumedMatrixValid = AtomicBoolean(false)
    val reusedOldTokenAfterResume = AtomicBoolean(false)

    _composeRule.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
        CameraPreview(
          modifier = Modifier.size(240.dp),
          state = state,
          onError = error::set,
          frameProcessor = FrameProcessor.Preview { frame ->
            if (firstToken.get() == null && state.isFrameTransformCurrent(frame.transformToken)) {
              firstToken.set(frame.transformToken)
              firstFrameEntered.countDown()
              releaseFirstFrame.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
              return@Preview
            }
            if (!resumed.get()) return@Preview
            val token = frame.transformToken
            val oldToken = firstToken.get()
            if (oldToken != null && token.isSameTransform(oldToken)) {
              reusedOldTokenAfterResume.set(true)
            }
            if (resumedToken.get() == null && state.isFrameTransformCurrent(token)) {
              resumedMatrixValid.set(state.createTransformToPreview(frame) != null)
              resumedToken.set(token)
              resumedFrameReceived.countDown()
            }
          },
        )
      }
    }

    try {
      assertThat(firstFrameEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
      val token1 = checkNotNull(firstToken.get())
      val session1 = _composeRule.runOnIdle { state.displayedSession.value }

      _composeRule.runOnIdle { lifecycleOwner.stop() }
      _composeRule.waitUntil(TIMEOUT_MILLIS) {
        state.currentTransformIdentity() == null && state.previewResolution.value == IntSize.Zero
      }
      _composeRule.runOnIdle { assertThat(state.isFrameTransformCurrent(token1)).isFalse() }

      _composeRule.runOnIdle { lifecycleOwner.start() }
      _composeRule.waitUntil(TIMEOUT_MILLIS) {
        error.get() != null ||
          (state.currentTransformIdentity() != null && state.displayedSession.value !== session1)
      }
      assertThat(error.get()).isNull()

      resumed.set(true)
      releaseFirstFrame.countDown()

      assertThat(resumedFrameReceived.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
      assertThat(reusedOldTokenAfterResume.get()).isFalse()
      assertThat(resumedMatrixValid.get()).isTrue()
      val token2 = checkNotNull(resumedToken.get())
      assertThat(token2.isSameTransform(token1)).isFalse()
      _composeRule.runOnIdle {
        assertThat(state.isFrameTransformCurrent(token1)).isFalse()
        assertThat(state.isFrameTransformCurrent(token2)).isTrue()
      }
      assertThat(error.get()).isNull()
    } finally {
      releaseFirstFrame.countDown()
      _composeRule.runOnIdle { lifecycleOwner.destroy() }
    }
  }

  @Test
  fun cameraStateReconnect_pausesSamplingClearsFailureAndResumesOnOpen() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    val errors = CopyOnWriteArrayList<Throwable>()
    val executor = CameraAnalysisExecutor()
    val firstSampled = CountDownLatch(1)
    val awaitingResumedSample = AtomicBoolean(false)
    val resumedSampled = CountDownLatch(1)
    var session: CameraSession? = null
    var previewViewRef: PreviewView? = null

    _composeRule.setContent {
      AndroidView(
        factory = { viewContext ->
          PreviewView(viewContext).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
          }.also { previewViewRef = it }
        },
        modifier = Modifier
          .size(240.dp)
          .onSizeChanged { previewSize ->
            val previewView = previewViewRef
            if (session == null && previewView != null && previewSize.width > 0 && previewSize.height > 0) {
              state.updatePreviewLayout(previewSize, ContentScale.Crop, CameraMirrorMode.Auto)
              session = CameraSession(
                context = previewView.context,
                lifecycleOwner = _composeRule.activity,
                previewView = previewView,
                state = state,
                config = CameraSessionConfig(
                  cameraId = null,
                  displayRotation = Surface.ROTATION_0,
                  frameMode = FrameProcessorMode.PreviewSampled,
                  previewViewSize = previewSize,
                ),
                frameProcessor = {
                  FrameProcessor.PreviewSampled(intervalMillis = 30L) {
                    firstSampled.countDown()
                    if (awaitingResumedSample.get()) {
                      resumedSampled.countDown()
                    }
                  }
                },
                analysisExecutor = executor,
                onFailure = state::reportSessionFailure,
                onError = errors::add,
              ).also { it.start() }
            }
          },
      )
    }

    try {
      assertThat(firstSampled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
      val activeSession = checkNotNull(session)

      _composeRule.runOnIdle {
        val capability = checkNotNull(state.displayedSession.value).focusCapability
        assertThat(activeSession.isSamplerRunning).isTrue()
        assertThat(state.isRequestFocusSupported.value).isEqualTo(capability.isRequestFocusSupported)
        val streamConfigError = CameraState.StateError.create(CameraState.ERROR_STREAM_CONFIG)
        activeSession.onCameraStateChanged(CameraState.create(CameraState.Type.OPEN, streamConfigError))
        val streamFailure = state.failure.value as CameraPreviewException
        assertThat(streamFailure.reason).isEqualTo(CameraPreviewException.Reason.CameraRuntimeError)
        assertThat(streamFailure.cameraErrorCode).isEqualTo(CameraState.ERROR_STREAM_CONFIG)
        assertThat(activeSession.isSamplerRunning).isFalse()
        assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
        assertThat(state.isRequestFocusSupported.value).isNull()

        val inUseError = CameraState.StateError.create(CameraState.ERROR_CAMERA_IN_USE)
        activeSession.onCameraStateChanged(CameraState.create(CameraState.Type.OPENING, inUseError))
        val failure = state.failure.value as CameraPreviewException
        assertThat(failure.reason).isEqualTo(CameraPreviewException.Reason.CameraOpenFailed)
        assertThat(failure.cameraErrorCode).isEqualTo(CameraState.ERROR_CAMERA_IN_USE)
        assertThat(activeSession.isSamplerRunning).isFalse()

        // 等待重连期间进入无错误对象的 PENDING_OPEN，故障应继续保留且采样保持暂停
        activeSession.onCameraStateChanged(CameraState.create(CameraState.Type.PENDING_OPEN))
        assertThat(state.failure.value).isSameInstanceAs(failure)
        assertThat(activeSession.isSamplerRunning).isFalse()

        // 自动重连回到无错误的 OPEN 状态后，清除故障并恢复采样与对焦能力状态
        awaitingResumedSample.set(true)
        activeSession.onCameraStateChanged(CameraState.create(CameraState.Type.OPEN))
        assertThat(state.failure.value).isNull()
        assertThat(activeSession.isSamplerRunning).isTrue()
        assertThat(state.isRequestFocusSupported.value).isEqualTo(capability.isRequestFocusSupported)
        if (!capability.isFocusSupported) {
          assertThat(state.focusState.value).isEqualTo(CameraFocusState.Unsupported)
        }
      }

      assertThat(resumedSampled.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()
      assertThat(errors).hasSize(2)
    } finally {
      _composeRule.runOnIdle { session?.close() }
      executor.close()
    }
  }

  @Test
  fun leavingComposition_resetsStateAndStopsAnalysisThread() {
    assumeCameraAvailable()
    val state = CameraPreviewState()
    var isShown by mutableStateOf(true)
    val frameReceived = CountDownLatch(1)
    val error = AtomicReference<Throwable?>()

    _composeRule.setContent {
      if (isShown) {
        CameraPreview(
          modifier = Modifier.size(240.dp),
          state = state,
          onError = error::set,
          frameProcessor = FrameProcessor.Preview { frameReceived.countDown() },
        )
      }
    }
    assertThat(frameReceived.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()

    isShown = false
    _composeRule.waitUntil(TIMEOUT_MILLIS) {
      Thread.getAllStackTraces().keys.none { it.isAlive && it.name == CAMERA_ANALYSIS_THREAD_NAME }
    }
    _composeRule.runOnIdle {
      assertThat(state.currentTransformIdentity()).isNull()
      assertThat(state.displayedSession.value).isNull()
      assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
      assertThat(state.isRequestFocusSupported.value).isNull()
    }
    assertThat(error.get()).isNull()
  }

  private fun waitForSession(state: CameraPreviewState, error: AtomicReference<Throwable?>) {
    _composeRule.waitUntil(TIMEOUT_MILLIS) { error.get() != null || state.currentTransformIdentity() != null }
    assertThat(error.get()).isNull()
  }

  private fun dpSize(width: Int, height: Int = width): IntSize {
    val density = _composeRule.activity.resources.displayMetrics.density
    return IntSize((width * density).roundToInt(), (height * density).roundToInt())
  }
}

private const val TIMEOUT_SECONDS = 10L
private const val TIMEOUT_MILLIS = TIMEOUT_SECONDS * 1_000

private fun assumeCameraAvailable() {
  assumeTrue(cameraInfos().isNotEmpty())
}

private fun cameraInfos(): List<CameraInfo> {
  val context = InstrumentationRegistry.getInstrumentation().targetContext
  return ProcessCameraProvider.getInstance(context).get(TIMEOUT_SECONDS, TimeUnit.SECONDS).availableCameraInfos
}

/** 比较 [mirrored] 与水平翻转后的 [unmirrored]，返回采样点的平均通道差 */
private fun mirroredDifference(mirrored: Bitmap, unmirrored: Bitmap): Double {
  var total = 0L
  var count = 0
  for (y in 0 until mirrored.height step 8) {
    for (x in 0 until mirrored.width step 8) {
      val a = mirrored.getPixel(x, y)
      val b = unmirrored.getPixel(mirrored.width - 1 - x, y)
      total += abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))
      count += 3
    }
  }
  return total.toDouble() / count
}

private fun findPreviewView(view: View): PreviewView? {
  if (view is PreviewView) return view
  if (view !is ViewGroup) return null
  repeat(view.childCount) { index ->
    findPreviewView(view.getChildAt(index))?.also { return it }
  }
  return null
}

private data class FrameResult(
  val size: IntSize,
  val dataSize: Int,
  val rotationDegrees: Int,
  val bitmapSize: IntSize?,
  val threadName: String,
)

private class QueuedDevicesSource : CameraDevicesSource {
  private val _callbacks = ArrayDeque<(Result<List<CameraDeviceInfo>>) -> Unit>()

  val pendingCount: Int
    get() {
      return _callbacks.size
    }

  override fun load(onResult: (Result<List<CameraDeviceInfo>>) -> Unit) {
    _callbacks.addLast(onResult)
  }

  fun completeNext(result: Result<List<CameraDeviceInfo>>) {
    _callbacks.removeFirst().invoke(result)
  }
}

private class FakeLifecycleOwner : LifecycleOwner {
  private val _registry = LifecycleRegistry(this)

  override val lifecycle: Lifecycle
    get() {
      return _registry
    }

  fun start() {
    _registry.currentState = Lifecycle.State.STARTED
  }

  fun stop() {
    _registry.currentState = Lifecycle.State.CREATED
  }

  fun destroy() {
    _registry.currentState = Lifecycle.State.DESTROYED
  }
}
