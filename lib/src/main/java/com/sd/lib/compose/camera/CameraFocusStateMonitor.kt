package com.sd.lib.compose.camera

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Preview
import java.util.concurrent.Executor

internal const val FOCUS_SCAN_TIMEOUT_MILLIS = 3_000L

/** 监听活动会话的 Camera2 `CONTROL_AF_STATE` 并在状态变化时切主线程通知，单轮扫描超时后降级为 [CameraFocusState.Unfocused] */
internal class CameraFocusStateMonitor(
  private val mainExecutor: Executor,
  private val timeoutMillis: Long = FOCUS_SCAN_TIMEOUT_MILLIS,
  private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
  private val onFocusStateChanged: (CameraFocusState) -> Unit,
) : AutoCloseable {
  private var _closed = false
  private var _isSessionActive = false
  private var _generation = 0

  private var _currentState = CameraFocusState.Inactive
  private var _activeScanAfState: Int? = null
  private var _scanStartMillis = 0L

  @MainThread
  @Synchronized
  fun onSessionStarted() {
    if (_closed || _isSessionActive) return
    _isSessionActive = true
    _generation++
    resetTrackingLocked()
  }

  @MainThread
  fun onSessionStopped() {
    synchronized(this) {
      if (_closed || !_isSessionActive) return
      _isSessionActive = false
      _generation++
      resetTrackingLocked()
    }
    onFocusStateChanged(CameraFocusState.Inactive)
  }

  @AnyThread
  fun onCaptureAfState(afState: Int?) {
    val nextState: CameraFocusState
    val generation: Int
    synchronized(this) {
      if (_closed || !_isSessionActive) return
      nextState = resolveNextStateLocked(afState)
      if (nextState == _currentState) return
      _currentState = nextState
      generation = _generation
    }
    mainExecutor.execute {
      val shouldPublish = synchronized(this) {
        !_closed && _isSessionActive && _generation == generation
      }
      if (shouldPublish) onFocusStateChanged(nextState)
    }
  }

  @MainThread
  @Synchronized
  override fun close() {
    _closed = true
    _isSessionActive = false
    _generation++
    resetTrackingLocked()
  }

  /** 同一扫描模式持续达到超时阈值后降级为 [CameraFocusState.Unfocused]，切换或退出扫描后重新计时 */
  private fun resolveNextStateLocked(afState: Int?): CameraFocusState {
    val mapped = resolveCameraFocusState(afState)
    if (mapped != CameraFocusState.Scanning) {
      _activeScanAfState = null
      return mapped
    }
    val now = uptimeMillis()
    if (_activeScanAfState != afState) {
      _activeScanAfState = afState
      _scanStartMillis = now
      return CameraFocusState.Scanning
    }
    return if (now - _scanStartMillis >= timeoutMillis) {
      CameraFocusState.Unfocused
    } else {
      CameraFocusState.Scanning
    }
  }

  private fun resetTrackingLocked() {
    _currentState = CameraFocusState.Inactive
    _activeScanAfState = null
    _scanStartMillis = 0L
  }
}

/** 通过 Camera2 会话捕获回调监听每帧 `CONTROL_AF_STATE` */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
internal fun Preview.Builder.setFocusStateCaptureCallback(
  onAfState: (Int?) -> Unit,
): Preview.Builder {
  Camera2Interop.Extender(this).setSessionCaptureCallback(
    object : CameraCaptureSession.CaptureCallback() {
      override fun onCaptureCompleted(
        session: CameraCaptureSession,
        request: CaptureRequest,
        result: TotalCaptureResult,
      ) {
        onAfState(result[CaptureResult.CONTROL_AF_STATE])
      }
    },
  )
  return this
}

/** 将 Camera2 `CONTROL_AF_STATE` 映射为公开的 [CameraFocusState] */
internal fun resolveCameraFocusState(afState: Int?): CameraFocusState {
  return when (afState) {
    CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN,
    CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
    -> CameraFocusState.Scanning
    CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED,
    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
    -> CameraFocusState.Focused
    CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED,
    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
    -> CameraFocusState.Unfocused
    else -> CameraFocusState.Inactive
  }
}
