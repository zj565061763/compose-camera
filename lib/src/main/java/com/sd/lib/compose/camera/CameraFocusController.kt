package com.sd.lib.compose.camera

import android.hardware.camera2.CameraCharacteristics
import androidx.annotation.MainThread
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraInfo
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor

internal enum class CameraFocusCapability {
  Unsupported,
  AutoFocusOnly,
  Continuous,
}

internal interface CameraFocusOperations {
  val capability: CameraFocusCapability

  /** 触发一次中心对焦；设备不支持对焦测光分区时安全忽略，异步结果在主线程通过 [onResult] 回调 */
  fun triggerCenterFocus(onResult: (Throwable?) -> Unit)
}

/** 仅支持单次自动对焦时在首帧上屏后自动对焦一次，并在支持自动对焦时响应 [requestFocus] */
internal class CameraFocusController(
  private val operations: CameraFocusOperations,
  private val onError: (Throwable) -> Unit,
) : AutoCloseable {
  private var _isSessionActive = false
  private var _closed = false

  @MainThread
  fun onSessionStarted() {
    if (_closed || _isSessionActive) return
    _isSessionActive = true
    if (operations.capability == CameraFocusCapability.AutoFocusOnly) requestFocus()
  }

  @MainThread
  fun onSessionStopped() {
    _isSessionActive = false
  }

  @MainThread
  fun requestFocus() {
    if (_closed || !_isSessionActive || operations.capability == CameraFocusCapability.Unsupported) return
    operations.triggerCenterFocus { error ->
      if (!_closed && error != null) onError(error)
    }
  }

  @MainThread
  override fun close() {
    _closed = true
    _isSessionActive = false
  }
}

internal class CameraXFocusOperations(
  private val camera: Camera,
  private val mainExecutor: Executor,
) : CameraFocusOperations {
  override val capability: CameraFocusCapability = camera.cameraInfo.focusCapability()

  override fun triggerCenterFocus(onResult: (Throwable?) -> Unit) {
    // 单次对焦禁用自动取消以保持焦点，连续对焦保留自动取消以恢复连续对焦
    val action = createCenterFocusAction(disableAutoCancel = capability == CameraFocusCapability.AutoFocusOnly)
    // 部分支持 AF_MODE_AUTO 的外接或模拟器摄像头没有 AF 测光分区，直接调用会抛 IllegalArgumentException
    val isSupported = try {
      camera.cameraInfo.isFocusMeteringSupported(action)
    } catch (_: Exception) {
      false
    }
    if (!isSupported) return

    val future = try {
      camera.cameraControl.startFocusAndMetering(action)
    } catch (error: Exception) {
      onResult(error.takeUnless { it is CameraControl.OperationCanceledException })
      return
    }
    future.addCallback(mainExecutor) { result ->
      // 新的对焦请求或会话关闭会取消进行中的请求，不视为错误
      val error = result.exceptionOrNull()?.takeUnless {
        it is CameraControl.OperationCanceledException || it is CancellationException
      }
      onResult(error)
    }
  }
}

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
internal fun CameraInfo.focusCapability(): CameraFocusCapability {
  val modes = try {
    Camera2CameraInfo.from(this).getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
  } catch (_: Exception) {
    null
  }
  return resolveFocusCapability(modes)
}

/** CameraX 预览模板仅回退到 `CONTROL_AF_MODE_CONTINUOUS_PICTURE`，不会启用 `CONTROL_AF_MODE_CONTINUOUS_VIDEO` */
internal fun resolveFocusCapability(modes: IntArray?): CameraFocusCapability {
  if (modes == null || CameraCharacteristics.CONTROL_AF_MODE_AUTO !in modes) {
    return CameraFocusCapability.Unsupported
  }
  return if (CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE in modes) {
    CameraFocusCapability.Continuous
  } else {
    CameraFocusCapability.AutoFocusOnly
  }
}

internal fun createCenterFocusAction(disableAutoCancel: Boolean): FocusMeteringAction {
  val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
  return FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
    .also { builder -> if (disableAutoCancel) builder.disableAutoCancel() }
    .build()
}
