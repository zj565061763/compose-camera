package com.sd.lib.compose.camera

import android.content.Context
import android.hardware.camera2.CameraManager
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat

/** 异步读取设备列表，结果在主线程回调 */
internal fun interface CameraDevicesSource {
  fun load(onResult: (Result<List<CameraDeviceInfo>>) -> Unit)
}

/** 在首次加载或手动刷新时读取设备列表，只发布最近一次请求的结果 */
internal class CameraDevicesLoader(
  private val state: CameraDevicesState,
  private val source: CameraDevicesSource,
) : AutoCloseable {
  private var _generation = 0
  private var _closed = false

  fun refresh() {
    if (_closed) return
    val generation = ++_generation
    state.beginRefresh()
    source.load { result ->
      if (_closed || generation != _generation) return@load
      result.fold(onSuccess = state::publishDevices, onFailure = state::publishError)
    }
  }

  override fun close() {
    _closed = true
  }
}

/** 设备列表与 CameraX 可打开的摄像头保持一致 */
internal class CameraXDevicesSource(private val context: Context) : CameraDevicesSource {
  override fun load(onResult: (Result<List<CameraDeviceInfo>>) -> Unit) {
    ProcessCameraProvider.getInstance(context).addCallback(ContextCompat.getMainExecutor(context)) { result ->
      onResult(
        result.mapCatching { provider ->
          provider.platformOrderedCameraInfos(context).mapNotNull(::toCameraDeviceInfoOrNull)
        },
      )
    }
  }
}

/** 按系统相机列表的顺序返回 CameraX 可用的摄像头，与平台设备顺序一致 */
internal fun ProcessCameraProvider.platformOrderedCameraInfos(context: Context): List<CameraInfo> {
  val cameraInfos = availableCameraInfos
  val platformIds = try {
    (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager).cameraIdList.toList()
  } catch (_: Exception) {
    return cameraInfos
  }
  return cameraInfos.sortedBy { info ->
    val id = info.cameraIdOrNull()
    if (id == null) {
      Int.MAX_VALUE
    } else {
      platformIds.indexOf(id).takeIf { it >= 0 } ?: Int.MAX_VALUE
    }
  }
}

/** 按平台设备顺序查找目标摄像头，[cameraId] 为 `null` 时选择第一项 */
internal fun ProcessCameraProvider.findCamera(
  context: Context,
  cameraId: String?,
): Pair<CameraInfo, String>? {
  for (info in platformOrderedCameraInfos(context)) {
    val id = info.cameraIdOrNull() ?: continue
    if (cameraId == null || id == cameraId) {
      return info to id
    }
  }
  return null
}

internal fun List<CameraDeviceInfo>.findDevice(cameraId: String?): CameraDeviceInfo? {
  return if (cameraId == null) {
    firstOrNull()
  } else {
    firstOrNull { it.cameraId == cameraId }
  }
}

@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
internal fun CameraInfo.cameraIdOrNull(): String? {
  return try {
    Camera2CameraInfo.from(this).cameraId
  } catch (_: Exception) {
    null
  }
}

/** 读取镜头方向，厂商 HAL 缺失或返回未知枚举时回退为 `null`，避免阻断整批设备枚举 */
internal fun CameraInfo.resolveCameraLensOrNull(): CameraLens? {
  val facing = try {
    lensFacing
  } catch (_: Exception) {
    return null
  }
  return when (facing) {
    CameraSelector.LENS_FACING_FRONT -> CameraLens.Front
    CameraSelector.LENS_FACING_BACK -> CameraLens.Back
    else -> null
  }
}

private fun toCameraDeviceInfoOrNull(info: CameraInfo): CameraDeviceInfo? {
  val cameraId = info.cameraIdOrNull() ?: return null
  return CameraDeviceInfo(
    cameraId = cameraId,
    lens = info.resolveCameraLensOrNull(),
  )
}
