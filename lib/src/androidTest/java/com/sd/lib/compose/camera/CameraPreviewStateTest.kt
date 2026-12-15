package com.sd.lib.compose.camera

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.util.Size
import android.view.Surface
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraState
import androidx.camera.view.PreviewView
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.annotation.UiThreadTest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CameraPreviewStateTest {
  @Test
  @UiThreadTest
  fun createTransformToPreview_cropCentersFrame() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(200, 200), ContentScale.Crop, CameraMirrorMode.Off)
    state.startSession(session(contentSize = IntSize(640, 480), rawFrame = rawFrame(IntSize(640, 480), 0)))

    val matrix = checkNotNull(state.createTransformToPreview(currentFrame(state, 640, 480, 0)))
    val center = floatArrayOf(320f, 240f).also(matrix::mapPoints)
    val bounds = RectF(0f, 0f, 640f, 480f).also(matrix::mapRect)

    assertThat(center[0]).isWithin(0.01f).of(100f)
    assertThat(center[1]).isWithin(0.01f).of(100f)
    assertThat(bounds.left).isLessThan(0f)
    assertThat(bounds.top).isWithin(0.01f).of(0f)
    assertThat(bounds.bottom).isWithin(0.01f).of(200f)
  }

  @Test
  @UiThreadTest
  fun createTransformToPreview_quarterTurnsMapRawCorners() {
    val expectedCorners = mapOf(
      90 to listOf(300f, 0f, 300f, 400f, 0f, 0f),
      180 to listOf(400f, 300f, 0f, 300f, 400f, 0f),
      270 to listOf(0f, 400f, 0f, 0f, 300f, 400f),
    )
    expectedCorners.forEach { (rotation, expected) ->
      val state = CameraPreviewState()
      val contentSize = IntSize(400, 300).rotate(rotation)
      state.updatePreviewLayout(contentSize, ContentScale.Fit, CameraMirrorMode.Off)
      state.startSession(session(contentSize = contentSize, rawFrame = rawFrame(IntSize(400, 300), rotation)))

      val matrix = checkNotNull(state.createTransformToPreview(currentFrame(state, 400, 300, rotation)))
      // 原点、右上角和左下角
      val points = floatArrayOf(0f, 0f, 400f, 0f, 0f, 300f).also(matrix::mapPoints)

      assertPoints(points, *expected.toFloatArray())
    }
  }

  @Test
  @UiThreadTest
  fun createTransformToPreview_appliesRawFrameCropRect() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Fit, CameraMirrorMode.Off)
    state.startSession(
      session(
        contentSize = IntSize(100, 100),
        rawFrame = RawFrameLayout(IntSize(200, 100), IntRect(50, 0, 150, 100), 0),
      ),
    )

    val matrix = checkNotNull(state.createTransformToPreview(currentFrame(state, 200, 100, 0)))
    val points = floatArrayOf(50f, 0f, 150f, 100f).also(matrix::mapPoints)

    assertPoints(points, 0f, 0f, 100f, 100f)
  }

  @Test
  @UiThreadTest
  fun createTransformToPreview_targetMirrorFlipsAroundPreviewCenter() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(4, 3), ContentScale.Fit, CameraMirrorMode.On)
    state.startSession(session(contentSize = IntSize(2, 2), rawFrame = rawFrame(IntSize(2, 2), 0)))
    val rawMatrix = checkNotNull(state.createTransformToPreview(currentFrame(state, 2, 2, 0)))
    val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
    val sampledFrame = CameraFrame.PreviewSampled(bitmap, 0, state.currentTransformIdentity())
    val sampledMatrix = checkNotNull(state.createTransformToPreview(sampledFrame))

    assertPoints(floatArrayOf(0f, 0f).also(rawMatrix::mapPoints), 3.5f, 0f)
    assertPoints(floatArrayOf(0f, 0f, 3f, 3f).also(sampledMatrix::mapPoints), 4f, 0f, 1f, 3f)
    bitmap.recycle()
  }

  @Test
  @UiThreadTest
  fun startSession_autoMirrorResolvesFromNewSessionImmediately() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(4, 3), ContentScale.Fit, CameraMirrorMode.Auto)
    val backSession = session(
      contentSize = IntSize(2, 2),
      isPreviewMirrored = false,
      rawFrame = rawFrame(IntSize(2, 2), 0),
    )
    state.startSession(backSession)
    val backToken = CameraFrameTransformToken(state.currentTransformIdentity())
    val backMatrix = checkNotNull(state.createTransformToPreview(currentFrame(state, 2, 2, 0)))
    assertPoints(floatArrayOf(0f, 0f).also(backMatrix::mapPoints), 0.5f, 0f)

    // 后置摄像头下 Auto 与 Off 的目标镜像均为 false，不应使当前 token 失效
    state.updatePreviewLayout(IntSize(4, 3), ContentScale.Fit, CameraMirrorMode.Off)
    assertThat(state.isFrameTransformCurrent(backToken)).isTrue()
    state.updatePreviewLayout(IntSize(4, 3), ContentScale.Fit, CameraMirrorMode.Auto)
    assertThat(state.isFrameTransformCurrent(backToken)).isTrue()

    // 切换到前置摄像头首帧上屏时，不等下一帧重组即发布镜像矩阵，且后续重组保持同一 token
    state.clearSession(backSession)
    val frontSession = session(
      contentSize = IntSize(2, 2),
      isPreviewMirrored = true,
      rawFrame = rawFrame(IntSize(2, 2), 0),
    )
    state.startSession(frontSession)
    val frontToken = CameraFrameTransformToken(state.currentTransformIdentity())
    val frontMatrix = checkNotNull(state.createTransformToPreview(currentFrame(state, 2, 2, 0)))
    assertPoints(floatArrayOf(0f, 0f).also(frontMatrix::mapPoints), 3.5f, 0f)

    state.updatePreviewLayout(IntSize(4, 3), ContentScale.Fit, CameraMirrorMode.Auto)
    assertThat(state.isFrameTransformCurrent(frontToken)).isTrue()
  }

  @Test
  @UiThreadTest
  fun createTransformToPreview_rejectsMismatchedFrame() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    state.startSession(session(contentSize = IntSize(100, 100), rawFrame = rawFrame(IntSize(100, 100), 90)))

    assertThat(state.createTransformToPreview(currentFrame(state, 100, 100, 0))).isNull()
    assertThat(state.createTransformToPreview(currentFrame(state, 200, 100, 90))).isNull()
    assertThat(state.createTransformToPreview(frame(null, 100, 100, 90))).isNull()
  }

  @Test
  @UiThreadTest
  fun startSession_doesNotPublishTransformForInvalidRawFrameLayout() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    val invalidLayouts = listOf(
      RawFrameLayout(bufferSize = IntSize(640, 480), cropRect = IntRect.Zero, rotationDegrees = 0),
      RawFrameLayout(bufferSize = IntSize(640, 480), cropRect = IntRect(100, 100, 50, 100), rotationDegrees = 0),
      RawFrameLayout(bufferSize = IntSize.Zero, cropRect = IntRect(0, 0, 100, 100), rotationDegrees = 0),
    )

    invalidLayouts.forEach { invalidRawFrame ->
      state.startSession(session(contentSize = IntSize(100, 100), rawFrame = invalidRawFrame))
      val token = CameraFrameTransformToken(state.currentTransformIdentity())
      assertThat(state.currentTransformIdentity()).isNull()
      assertThat(state.isFrameTransformCurrent(token)).isFalse()
      assertThat(state.createTransformToPreview(currentFrame(state, 640, 480, 0))).isNull()
      assertThat(state.captureSampledFrame { twoColorBitmap() }).isNull()
    }
  }

  @Test
  @UiThreadTest
  fun createTransformToPreview_sampledFrameUsesSizeRecordedBeforeRecycle() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(4, 3), ContentScale.Fit, CameraMirrorMode.Off)
    state.startSession(session(contentSize = IntSize(2, 2)))
    val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
    val frame = CameraFrame.PreviewSampled(bitmap, 0, state.currentTransformIdentity())
    bitmap.recycle()

    assertThat(state.createTransformToPreview(frame)).isNotNull()
  }

  @Test
  @UiThreadTest
  fun transformToken_invalidatesOnSessionLayoutScaleOrMirrorChange() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    assertThat(state.currentTransformIdentity()).isNull()

    val session = session(contentSize = IntSize(100, 100))
    state.startSession(session)
    val changes = listOf<() -> Unit>(
      { state.updatePreviewLayout(IntSize(200, 200), ContentScale.Crop, CameraMirrorMode.Off) },
      { state.updatePreviewLayout(IntSize(200, 200), ContentScale.Fit, CameraMirrorMode.Off) },
      { state.updatePreviewLayout(IntSize(200, 200), ContentScale.Fit, CameraMirrorMode.On) },
      { state.startSession(session(contentSize = IntSize(100, 100))) },
    )
    changes.forEach { change ->
      val token = CameraFrameTransformToken(state.currentTransformIdentity())
      assertThat(state.isFrameTransformCurrent(token)).isTrue()
      change()
      assertThat(state.isFrameTransformCurrent(token)).isFalse()
    }
  }

  @Test
  @UiThreadTest
  fun transformToken_keepsIdentityForSameLayoutAndClearsWithoutGeometry() {
    val state = CameraPreviewState()
    val session = session(contentSize = IntSize(100, 100))
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    state.startSession(session)
    val identity = state.currentTransformIdentity()

    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    assertThat(state.currentTransformIdentity()).isSameInstanceAs(identity)

    state.updatePreviewLayout(IntSize.Zero, ContentScale.Crop, CameraMirrorMode.Off)
    assertThat(state.currentTransformIdentity()).isNull()

    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    state.clearSession(session)
    assertThat(state.currentTransformIdentity()).isNull()
    assertThat(state.previewResolution.value).isEqualTo(IntSize.Zero)
  }

  @Test
  @UiThreadTest
  fun clearSession_ignoresReplacedSession() {
    val state = CameraPreviewState()
    val oldSession = session(contentSize = IntSize(100, 100))
    val newSession = session(contentSize = IntSize(100, 100))
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    state.startSession(oldSession)
    state.startSession(newSession)

    state.clearSession(oldSession)

    assertThat(state.currentTransformIdentity()).isNotNull()
    assertThat(state.previewResolution.value).isEqualTo(newSession.resolution)
    assertThat(state.displayedSession.value).isSameInstanceAs(newSession)
  }

  @Test
  fun transformToken_invalidTokenIsNotSameAsItself() {
    val invalidToken = CameraFrameTransformToken(null)
    val identity = CameraFrameTransformIdentity()
    val validToken = CameraFrameTransformToken(identity)

    assertThat(invalidToken.isSameTransform(invalidToken)).isFalse()
    assertThat(invalidToken.isSameTransform(CameraFrameTransformToken(null))).isFalse()
    assertThat(validToken.isSameTransform(CameraFrameTransformToken(identity))).isTrue()
  }

  @Test
  @UiThreadTest
  fun failure_prefersSessionFailureAndClearsOnSessionStartReconnectOrRetry() {
    val state = CameraPreviewState()
    val devicesFailure = IllegalStateException("devices")
    val sessionFailure = IllegalStateException("session")

    state.updateDevicesFailure(devicesFailure)
    state.reportSessionFailure(sessionFailure)
    assertThat(state.failure.value).isSameInstanceAs(sessionFailure)

    state.clearSessionFailure()
    assertThat(state.failure.value).isSameInstanceAs(devicesFailure)

    state.reportSessionFailure(sessionFailure)
    state.startSession(session(contentSize = IntSize(100, 100)))
    assertThat(state.failure.value).isSameInstanceAs(devicesFailure)

    state.reportSessionFailure(sessionFailure)
    state.retry()
    assertThat(state.failure.value).isNull()
    assertThat(state.retryGeneration).isEqualTo(1)
  }

  @Test
  @UiThreadTest
  fun cameraSession_deduplicatesStateErrorAndKeepsFailureBeforeFirstFrame() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val lifecycleOwner = object : LifecycleOwner {
      private val _registry = LifecycleRegistry(this).apply {
        currentState = Lifecycle.State.STARTED
      }

      override val lifecycle: Lifecycle
        get() {
          return _registry
        }
    }
    val state = CameraPreviewState()
    val errors = mutableListOf<Throwable>()
    val executor = CameraAnalysisExecutor()
    val session = CameraSession(
      context = context,
      lifecycleOwner = lifecycleOwner,
      previewView = PreviewView(context),
      state = state,
      config = CameraSessionConfig(
        cameraId = null,
        displayRotation = Surface.ROTATION_0,
        frameMode = FrameProcessorMode.None,
        previewViewSize = IntSize(100, 100),
      ),
      frameProcessor = { FrameProcessor.None },
      analysisExecutor = executor,
      onFailure = state::reportSessionFailure,
      onError = errors::add,
    )

    try {
      val inUseError = CameraState.StateError.create(CameraState.ERROR_CAMERA_IN_USE)
      session.onCameraStateChanged(CameraState.create(CameraState.Type.OPENING, inUseError))
      // 重连期间经过无错误过渡态后再次上报同一错误，不应重复触发 onError 或替换 failure
      session.onCameraStateChanged(CameraState.create(CameraState.Type.PENDING_OPEN))
      session.onCameraStateChanged(CameraState.create(CameraState.Type.CLOSING))
      session.onCameraStateChanged(CameraState.create(CameraState.Type.OPENING))
      session.onCameraStateChanged(CameraState.create(CameraState.Type.OPENING, inUseError))
      assertThat(errors).hasSize(1)
      val reported = state.failure.value as CameraPreviewException
      assertThat(reported.reason).isEqualTo(CameraPreviewException.Reason.CameraOpenFailed)
      assertThat(reported.cameraErrorCode).isEqualTo(CameraState.ERROR_CAMERA_IN_USE)

      // 首帧尚未上屏前收到 OPEN 不得提前清除故障，但恢复稳定态后再次报错应重新上报
      session.onCameraStateChanged(CameraState.create(CameraState.Type.OPEN))
      assertThat(state.failure.value).isSameInstanceAs(reported)
      session.onCameraStateChanged(CameraState.create(CameraState.Type.OPENING, inUseError))
      assertThat(errors).hasSize(2)
      val rereportedAfterOpen = state.failure.value as CameraPreviewException
      assertThat(rereportedAfterOpen).isNotSameInstanceAs(reported)
      assertThat(rereportedAfterOpen.cameraErrorCode).isEqualTo(CameraState.ERROR_CAMERA_IN_USE)

      // 相机彻底关闭回到无错误的 CLOSED 后再次打开报错，也应重新上报
      session.onCameraStateChanged(CameraState.create(CameraState.Type.CLOSED))
      session.onCameraStateChanged(CameraState.create(CameraState.Type.OPENING))
      session.onCameraStateChanged(CameraState.create(CameraState.Type.OPENING, inUseError))
      assertThat(errors).hasSize(3)
    } finally {
      session.close()
      executor.close()
    }
  }

  @Test
  @UiThreadTest
  fun reset_clearsStateActionsAndRetryGeneration() {
    val state = CameraPreviewState()
    var screenshotRequested = false
    var focusRequested = false
    var processorUpdateNotified = false
    state.startSession(session(contentSize = IntSize(100, 100)))
    state.reportSessionFailure(IllegalStateException())
    state.attachSessionController(
      object : CameraSessionController {
        override fun takeScreenshot(mirrorMode: CameraMirrorMode): Bitmap? {
          screenshotRequested = true
          return null
        }

        override fun requestFocus() {
          focusRequested = true
        }

        override fun onFrameProcessorUpdated() {
          processorUpdateNotified = true
        }
      },
    )
    state.retry()

    state.reset()
    state.requestFocus()
    state.notifyFrameProcessorUpdated()

    assertThat(state.takeScreenshot()).isNull()
    assertThat(screenshotRequested).isFalse()
    assertThat(focusRequested).isFalse()
    assertThat(processorUpdateNotified).isFalse()
    assertThat(state.retryGeneration).isEqualTo(0)
    assertThat(state.failure.value).isNull()
    assertThat(state.displayedSession.value).isNull()
    assertThat(state.previewResolution.value).isEqualTo(IntSize.Zero)
    assertThat(state.isRequestFocusSupported.value).isNull()
  }

  @Test
  @UiThreadTest
  fun capturePreviewBitmap_rendersContentBoundsAndRequestedMirror() {
    val state = CameraPreviewState()
    // 预览区域 4×2，内容 2×2 居中，左右各留 1 像素透明
    state.updatePreviewLayout(IntSize(4, 2), ContentScale.Fit, CameraMirrorMode.Off)
    state.startSession(session(contentSize = IntSize(2, 2), isPreviewMirrored = true))

    val unmirrored = checkNotNull(state.capturePreviewBitmap(CameraMirrorMode.Off) { twoColorBitmap() })
    val mirrored = checkNotNull(state.capturePreviewBitmap(CameraMirrorMode.Auto) { twoColorBitmap() })

    assertThat(unmirrored.width).isEqualTo(4)
    assertThat(Color.alpha(unmirrored.getPixel(0, 0))).isEqualTo(0)
    // 截图包含平台镜像，Off 需要翻转回来
    assertThat(unmirrored.getPixel(1, 0)).isEqualTo(Color.BLUE)
    assertThat(unmirrored.getPixel(2, 0)).isEqualTo(Color.RED)
    assertThat(mirrored.getPixel(1, 0)).isEqualTo(Color.RED)
    assertThat(mirrored.getPixel(2, 0)).isEqualTo(Color.BLUE)
    unmirrored.recycle()
    mirrored.recycle()
  }

  @Test
  @UiThreadTest
  fun focusState_tracksActiveSessionPreservesTransformTokenAndResetsOnClearOrReset() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    val firstSession = session(contentSize = IntSize(100, 100))
    val secondSession = session(contentSize = IntSize(100, 100))
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isNull()
    assertThat(state.currentFrameTransform(firstSession).focusState).isEqualTo(CameraFocusState.Inactive)

    state.startSession(firstSession)
    val token = CameraFrameTransformToken(state.currentTransformIdentity())
    assertThat(state.isRequestFocusSupported.value).isTrue()
    state.updateFocusState(firstSession, CameraFocusState.Scanning)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Scanning)
    assertThat(state.currentFrameTransform(firstSession).focusState).isEqualTo(CameraFocusState.Scanning)
    assertThat(state.isFrameTransformCurrent(token)).isTrue()

    // 非当前会话的对焦更新不得覆盖当前会话状态，已更新的对焦状态在布局重发后仍保持不变
    state.updateFocusState(secondSession, CameraFocusState.Focused)
    state.updatePreviewLayout(IntSize(100, 100), ContentScale.Crop, CameraMirrorMode.Off)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Scanning)
    assertThat(state.currentFrameTransform(firstSession).focusState).isEqualTo(CameraFocusState.Scanning)
    assertThat(state.currentFrameTransform(secondSession).focusState).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isFrameTransformCurrent(token)).isTrue()

    // 相机错误暂停期间重置为 Inactive 与 null，恢复后还原能力且不轮换 transform token
    state.setSessionFocusActive(firstSession, isActive = false)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isNull()
    assertThat(state.currentFrameTransform(firstSession).focusState).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isFrameTransformCurrent(token)).isTrue()

    state.setSessionFocusActive(firstSession, isActive = true)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isTrue()
    assertThat(state.isFrameTransformCurrent(token)).isTrue()

    state.updateFocusState(firstSession, CameraFocusState.Unfocused)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Unfocused)
    assertThat(state.currentFrameTransform(firstSession).focusState).isEqualTo(CameraFocusState.Unfocused)

    state.clearSession(firstSession)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isNull()
    assertThat(state.currentFrameTransform(firstSession).focusState).isEqualTo(CameraFocusState.Inactive)

    state.startSession(secondSession)
    state.updateFocusState(secondSession, CameraFocusState.Focused)
    state.reset()
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isNull()
    assertThat(state.currentFrameTransform(secondSession).focusState).isEqualTo(CameraFocusState.Inactive)
  }

  @Test
  @UiThreadTest
  fun focusCapability_distinguishesUnsupportedAndPassiveContinuousSessions() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(2, 2), ContentScale.Crop, CameraMirrorMode.Off)

    val unsupportedSession = session(
      contentSize = IntSize(2, 2),
      focusCapability = CameraFocusCapability.Unsupported,
    )
    state.startSession(unsupportedSession)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Unsupported)
    assertThat(state.isRequestFocusSupported.value).isFalse()
    assertThat(state.currentFrameTransform(unsupportedSession).focusState).isEqualTo(CameraFocusState.Unsupported)

    val sampledSource = twoColorBitmap()
    val sampledFrame = checkNotNull(state.captureSampledFrame { sampledSource })
    assertThat(sampledFrame.focusState).isEqualTo(CameraFocusState.Unsupported)
    sampledSource.recycle()

    // 暂停期间回退为 Inactive 与 null，恢复后还原为 Unsupported 与 false
    state.setSessionFocusActive(unsupportedSession, isActive = false)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isNull()
    state.setSessionFocusActive(unsupportedSession, isActive = true)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Unsupported)
    assertThat(state.isRequestFocusSupported.value).isFalse()

    state.clearSession(unsupportedSession)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isNull()

    // 被动连续对焦会话支持实时对焦状态，但不支持调用 requestFocus()
    val passiveSession = session(
      contentSize = IntSize(2, 2),
      focusCapability = CameraFocusCapability.ContinuousPassive,
    )
    state.startSession(passiveSession)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Inactive)
    assertThat(state.isRequestFocusSupported.value).isFalse()
    state.updateFocusState(passiveSession, CameraFocusState.Focused)
    assertThat(state.focusState.value).isEqualTo(CameraFocusState.Focused)
    assertThat(state.isRequestFocusSupported.value).isFalse()
  }

  @Test
  @UiThreadTest
  fun captureSampledFrame_returnsNullWithoutSessionAndTransfersMatchingBitmap() {
    val state = CameraPreviewState()
    state.updatePreviewLayout(IntSize(2, 2), ContentScale.Crop, CameraMirrorMode.Off)
    var captured = false
    assertThat(state.captureSampledFrame { twoColorBitmap().also { captured = true } }).isNull()
    assertThat(captured).isFalse()

    val activeSession = session(contentSize = IntSize(2, 2))
    state.startSession(activeSession)
    state.updateFocusState(activeSession, CameraFocusState.Focused)
    val source = twoColorBitmap()
    val frame = checkNotNull(state.captureSampledFrame { source })

    assertThat(frame.data).isSameInstanceAs(source)
    assertThat(frame.rotationDegrees).isEqualTo(0)
    assertThat(frame.focusState).isEqualTo(CameraFocusState.Focused)
    assertThat(state.isFrameTransformCurrent(frame.transformToken)).isTrue()
    source.recycle()

    state.updateFocusState(activeSession, CameraFocusState.Scanning)
    val scanningSource = twoColorBitmap()
    val scanningFrame = checkNotNull(state.captureSampledFrame { scanningSource })
    assertThat(scanningFrame.focusState).isEqualTo(CameraFocusState.Scanning)
    scanningSource.recycle()
  }

  @Test
  fun chooseAspectRatio_matchesOrientedPreviewArea() {
    val ratio4By3 = AspectRatio.RATIO_4_3
    val ratio16By9 = AspectRatio.RATIO_16_9

    assertThat(chooseAspectRatio(IntSize(1080, 1920), sensorRotationDegrees = 90)).isEqualTo(ratio16By9)
    assertThat(chooseAspectRatio(IntSize(1920, 1080), sensorRotationDegrees = 0)).isEqualTo(ratio16By9)
    assertThat(chooseAspectRatio(IntSize(300, 400), sensorRotationDegrees = 270)).isEqualTo(ratio4By3)
    assertThat(chooseAspectRatio(IntSize(500, 500), sensorRotationDegrees = 90)).isEqualTo(ratio4By3)
    assertThat(chooseAspectRatio(IntSize.Zero, sensorRotationDegrees = 90)).isEqualTo(ratio4By3)
  }

  @Test
  fun resolutionSelector_excludesOversizedAnalysisCandidatesWithSmallestFallback() {
    assertThat(maxAnalysisSize(AspectRatio.RATIO_16_9)).isEqualTo(Size(1280, 720))
    assertThat(maxAnalysisSize(AspectRatio.RATIO_4_3)).isEqualTo(Size(1280, 960))

    val filter = checkNotNull(resolutionSelector(AspectRatio.RATIO_16_9, Size(1280, 720)).resolutionFilter)

    assertThat(
      filter.filter(
        listOf(Size(1280, 720), Size(640, 360), Size(1920, 1080)),
        0,
      ),
    ).containsExactly(Size(1280, 720), Size(640, 360)).inOrder()

    // 首选 16:9 仅剩超限尺寸而 4:3 存在符合 1280×720 限制的尺寸时，排除超限项与 1280×960
    assertThat(
      filter.filter(
        listOf(Size(1920, 1080), Size(1280, 960), Size(640, 480)),
        0,
      ),
    ).containsExactly(Size(640, 480))

    // 竖向传感器候选尺寸按长短边校验，720×1280 仍在 1280×720 上限内
    assertThat(
      filter.filter(
        listOf(Size(1080, 1920), Size(720, 1280)),
        90,
      ),
    ).containsExactly(Size(720, 1280))

    // 全部候选均超限时不能返回空列表，需按像素面积升序回退
    assertThat(
      filter.filter(
        listOf(Size(3840, 2160), Size(1920, 1080)),
        0,
      ),
    ).containsExactly(Size(1920, 1080), Size(3840, 2160)).inOrder()
  }
}

private fun assertPoints(actual: FloatArray, vararg expected: Float) {
  assertThat(actual.size).isEqualTo(expected.size)
  actual.forEachIndexed { index, value ->
    assertThat(value).isWithin(0.01f).of(expected[index])
  }
}

private fun session(
  contentSize: IntSize,
  isPreviewMirrored: Boolean = false,
  rawFrame: RawFrameLayout? = null,
  focusCapability: CameraFocusCapability = CameraFocusCapability.Continuous,
): PreviewSession {
  return PreviewSession(
    contentSize = contentSize,
    isPreviewMirrored = isPreviewMirrored,
    resolution = rawFrame?.bufferSize ?: contentSize,
    rawFrame = rawFrame,
    focusCapability = focusCapability,
  )
}

private fun rawFrame(bufferSize: IntSize, rotationDegrees: Int): RawFrameLayout {
  return RawFrameLayout(bufferSize, IntRect(0, 0, bufferSize.width, bufferSize.height), rotationDegrees)
}

private fun currentFrame(state: CameraPreviewState, width: Int, height: Int, rotationDegrees: Int): CameraFrame.Preview {
  return frame(state.currentTransformIdentity(), width, height, rotationDegrees)
}

/** 左半红色、右半蓝色的 2×2 图片 */
private fun twoColorBitmap(): Bitmap {
  return Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
    setPixel(0, 0, Color.RED)
    setPixel(0, 1, Color.RED)
    setPixel(1, 0, Color.BLUE)
    setPixel(1, 1, Color.BLUE)
  }
}
