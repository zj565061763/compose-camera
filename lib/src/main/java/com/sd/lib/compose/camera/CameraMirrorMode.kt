package com.sd.lib.compose.camera

/** 预览镜像模式 */
enum class CameraMirrorMode {
  /** 前置摄像头镜像，后置摄像头不镜像 */
  Auto,

  /** 始终镜像 */
  On,

  /** 始终不做镜像 */
  Off,
}

internal fun CameraMirrorMode.isMirrored(isFrontFacing: Boolean): Boolean {
  return when (this) {
    CameraMirrorMode.Auto -> isFrontFacing
    CameraMirrorMode.On -> true
    CameraMirrorMode.Off -> false
  }
}
