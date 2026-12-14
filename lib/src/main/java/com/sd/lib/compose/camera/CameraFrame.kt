package com.sd.lib.compose.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize

/** 摄像头预览产生的分析帧 */
sealed interface CameraFrame {
  /** 把帧顺时针旋转到当前预览方向所需的角度 */
  val rotationDegrees: Int

  /** 采集该帧时的摄像头自动对焦状态 */
  val focusState: CameraFocusState

  /** 可在帧回调结束后保留，用于判断异步结果是否仍属于当前预览变换 */
  val transformToken: CameraFrameTransformToken

  /**
   * 原始 NV21 预览帧
   *
   * [data] 只在 [FrameProcessor.Preview.onFrame] 回调期间有效；需要异步处理时应复制数据，或先通过 [toBitmap] 创建独立图片。
   * [width] 和 [height] 表示未旋转的原始帧尺寸。
   */
  class Preview internal constructor(
    val data: ByteArray,
    val width: Int,
    val height: Int,
    override val rotationDegrees: Int,
    internal val transformIdentity: CameraFrameTransformIdentity?,
    override val focusState: CameraFocusState = CameraFocusState.Inactive,
  ) : CameraFrame {
    override val transformToken = CameraFrameTransformToken(transformIdentity)

    /** 把当前帧转换为独立的未旋转 Bitmap，转换失败时返回 `null` */
    fun toBitmap(): Bitmap? {
      return try {
        val imageData = nv21ToJpeg(data, width, height) ?: return null
        BitmapFactory.decodeByteArray(imageData, 0, imageData.size)
      } catch (_: Exception) {
        null
      }
    }
  }

  /**
   * 从预览区域采样得到的帧
   *
   * [data] 已应用显示旋转和 [ContentScale]，未覆盖区域透明，不包含镜像和预览上层内容；
   * 只在 [FrameProcessor.PreviewSampled.onFrame] 回调期间有效，需要保留时应在回调内复制。
   */
  class PreviewSampled internal constructor(
    val data: Bitmap,
    override val rotationDegrees: Int,
    internal val transformIdentity: CameraFrameTransformIdentity?,
    override val focusState: CameraFocusState = CameraFocusState.Inactive,
  ) : CameraFrame {
    override val transformToken = CameraFrameTransformToken(transformIdentity)

    // 回调结束后 data 会被回收，计算坐标矩阵时使用创建时记录的尺寸
    internal val dataSize = IntSize(data.width, data.height)
  }
}
