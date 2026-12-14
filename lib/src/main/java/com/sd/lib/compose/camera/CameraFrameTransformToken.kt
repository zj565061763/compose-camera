package com.sd.lib.compose.camera

/** 标识 [CameraFrame] 所属的预览变换，不持有帧数据，可在帧回调返回后保留 */
class CameraFrameTransformToken internal constructor(
  private val transformIdentity: CameraFrameTransformIdentity?,
) {
  /** 判断两个令牌是否属于同一预览变换，无效令牌始终返回 `false` */
  fun isSameTransform(other: CameraFrameTransformToken): Boolean {
    val identity = transformIdentity ?: return false
    return identity === other.transformIdentity
  }

  internal fun matches(identity: CameraFrameTransformIdentity?): Boolean {
    return identity != null && transformIdentity === identity
  }
}

internal class CameraFrameTransformIdentity
