package com.sd.lib.compose.camera

import android.annotation.SuppressLint
import android.hardware.camera2.CaptureResult
import android.view.Surface
import androidx.camera.camera2.impl.Camera2ImplConfig
import androidx.camera.core.AspectRatio
import androidx.test.annotation.UiThreadTest
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Executor

@RunWith(AndroidJUnit4::class)
class CameraFocusStateMonitorTest {
  @Test
  @SuppressLint("RestrictedApi")
  fun buildPreviewUseCase_attachesFocusCaptureCallbackOnlyWhenFocusSupported() {
    val unsupportedPreview = buildPreviewUseCase(
      rotation = Surface.ROTATION_0,
      aspectRatio = AspectRatio.RATIO_4_3,
      focusCapability = CameraFocusCapability.Unsupported,
      onCaptureAfState = {},
    )
    assertThat(Camera2ImplConfig(unsupportedPreview.currentConfig).getSessionCaptureCallback(null)).isNull()

    listOf(
      CameraFocusCapability.ContinuousPassive,
      CameraFocusCapability.AutoFocusOnly,
      CameraFocusCapability.Continuous,
    ).forEach { capability ->
      val preview = buildPreviewUseCase(
        rotation = Surface.ROTATION_0,
        aspectRatio = AspectRatio.RATIO_4_3,
        focusCapability = capability,
        onCaptureAfState = {},
      )
      assertThat(Camera2ImplConfig(preview.currentConfig).getSessionCaptureCallback(null)).isNotNull()
    }
  }

  @Test
  fun resolveCameraFocusState_mapsAllCamera2AfStates() {
    assertThat(resolveCameraFocusState(null)).isEqualTo(CameraFocusState.Inactive)
    assertThat(resolveCameraFocusState(CaptureResult.CONTROL_AF_STATE_INACTIVE)).isEqualTo(CameraFocusState.Inactive)
    assertThat(resolveCameraFocusState(-1)).isEqualTo(CameraFocusState.Inactive)
    assertThat(resolveCameraFocusState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)).isEqualTo(CameraFocusState.Scanning)
    assertThat(resolveCameraFocusState(CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN)).isEqualTo(CameraFocusState.Scanning)
    assertThat(resolveCameraFocusState(CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED)).isEqualTo(CameraFocusState.Focused)
    assertThat(resolveCameraFocusState(CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)).isEqualTo(CameraFocusState.Focused)
    assertThat(resolveCameraFocusState(CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED)).isEqualTo(CameraFocusState.Unfocused)
    assertThat(resolveCameraFocusState(CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)).isEqualTo(CameraFocusState.Unfocused)
  }

  @Test
  @UiThreadTest
  fun focusStateMonitor_deduplicatesHandlesScanTimeoutResetsOnStopAndIgnoresStaleCallbacks() {
    var nowMillis = 100L
    val queuedTasks = ArrayDeque<Runnable>()
    val publishedStates = mutableListOf<CameraFocusState>()
    val monitor = CameraFocusStateMonitor(
      mainExecutor = Executor(queuedTasks::addLast),
      timeoutMillis = 3_000L,
      uptimeMillis = { nowMillis },
    ) { state ->
      publishedStates.add(state)
    }

    // 会话未启动前忽略捕获回调，不派发主线程任务也不提前启动扫描计时
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    assertThat(queuedTasks).isEmpty()
    assertThat(publishedStates).isEmpty()

    nowMillis = 5_000L
    monitor.onSessionStarted()
    // 定焦或初始 INACTIVE 与默认状态一致，不产生主线程派发
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_INACTIVE)
    assertThat(queuedTasks).isEmpty()

    // 连续相同扫描帧在相机线程去重，只派发一次主线程任务
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    nowMillis = 7_999L
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    assertThat(queuedTasks).hasSize(1)
    queuedTasks.removeFirst().run()
    assertThat(publishedStates).containsExactly(CameraFocusState.Scanning)

    // 扫描持续到达超时阈值后降级为 Unfocused，且后续继续卡住时不再重复派发
    nowMillis = 8_000L
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    nowMillis = 9_500L
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    assertThat(queuedTasks).hasSize(1)
    queuedTasks.removeFirst().run()
    assertThat(publishedStates).containsExactly(CameraFocusState.Scanning, CameraFocusState.Unfocused).inOrder()

    // 切换到主动对焦 ACTIVE_SCAN 时重新计时
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN)
    nowMillis = 12_499L
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN)
    assertThat(queuedTasks).hasSize(1)
    queuedTasks.removeFirst().run()
    assertThat(publishedStates.last()).isEqualTo(CameraFocusState.Scanning)
    nowMillis = 12_500L
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN)
    queuedTasks.removeFirst().run()
    assertThat(publishedStates.last()).isEqualTo(CameraFocusState.Unfocused)

    // 相机线程刚切回 INACTIVE 但主线程任务尚未执行时停止会话，仍必须在停止当下立即重置为 Inactive
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_INACTIVE)
    assertThat(queuedTasks).hasSize(1)
    monitor.onSessionStopped()
    assertThat(publishedStates.last()).isEqualTo(CameraFocusState.Inactive)
    queuedTasks.clear()

    // 停止前已排队的非 Inactive 旧回调在停止并重启后必须被丢弃
    nowMillis = 20_000L
    monitor.onSessionStarted()
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED)
    assertThat(queuedTasks).hasSize(1)
    monitor.onSessionStopped()
    monitor.onSessionStarted()
    queuedTasks.removeFirst().run()
    assertThat(publishedStates.last()).isEqualTo(CameraFocusState.Inactive)

    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    queuedTasks.removeFirst().run()
    assertThat(publishedStates.last()).isEqualTo(CameraFocusState.Scanning)
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED)
    queuedTasks.removeFirst().run()
    assertThat(publishedStates.last()).isEqualTo(CameraFocusState.Focused)

    // 关闭后丢弃已排队任务及后续回调
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    assertThat(queuedTasks).hasSize(1)
    monitor.close()
    queuedTasks.removeFirst().run()
    monitor.onCaptureAfState(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN)
    assertThat(queuedTasks).isEmpty()
    assertThat(publishedStates.last()).isEqualTo(CameraFocusState.Focused)
  }
}
