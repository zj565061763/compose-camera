package com.sd.lib.compose.camera

/** [CameraPreview] 无法选择、打开或继续使用摄像头 */
class CameraPreviewException internal constructor(
  val reason: Reason,
  message: String,
  /** 相机错误码，仅用于诊断 */
  val cameraErrorCode: Int? = null,
  cause: Throwable? = null,
) : RuntimeException(message, cause) {
  enum class Reason {
    /** 当前没有可用摄像头 */
    NoAvailableCamera,

    /** 指定的 cameraId 不存在 */
    CameraNotFound,

    /** 无法打开或配置摄像头 */
    CameraOpenFailed,

    /** 摄像头运行期间报告错误 */
    CameraRuntimeError,
  }
}
