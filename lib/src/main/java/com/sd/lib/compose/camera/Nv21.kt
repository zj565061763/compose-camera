package com.sd.lib.compose.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** 把 `YUV_420_888` 帧转换为 NV21，尺寸匹配时复用 [reuse] */
internal fun ImageProxy.toNv21(reuse: ByteArray?): ByteArray? {
  if (format != ImageFormat.YUV_420_888 || planes.size < 3) return null
  val size = nv21BufferSize(width, height) ?: return null
  val output = reuse?.takeIf { it.size == size } ?: ByteArray(size)
  val (yPlane, uPlane, vPlane) = planes
  copyYuv420ToNv21(
    width = width,
    height = height,
    y = yPlane.buffer,
    yRowStride = yPlane.rowStride,
    yPixelStride = yPlane.pixelStride,
    u = uPlane.buffer,
    v = vPlane.buffer,
    uvRowStride = uPlane.rowStride,
    uvPixelStride = uPlane.pixelStride,
    output = output,
  )
  return output
}

/** 按行列步长输出 Y 平面与 VU 交错平面；`YUV_420_888` 保证 U、V 平面步长相同 */
internal fun copyYuv420ToNv21(
  width: Int,
  height: Int,
  y: ByteBuffer,
  yRowStride: Int,
  yPixelStride: Int,
  u: ByteBuffer,
  v: ByteBuffer,
  uvRowStride: Int,
  uvPixelStride: Int,
  output: ByteArray,
) {
  var index = 0
  val yRows = y.duplicate()
  for (row in 0 until height) {
    val rowStart = row * yRowStride
    if (yPixelStride == 1) {
      yRows.position(rowStart)
      yRows.get(output, index, width)
      index += width
    } else {
      for (column in 0 until width) {
        output[index++] = y.get(rowStart + column * yPixelStride)
      }
    }
  }
  val chromaHeight = height / 2
  val chromaWidth = width / 2
  for (row in 0 until chromaHeight) {
    val rowStart = row * uvRowStride
    for (column in 0 until chromaWidth) {
      val offset = rowStart + column * uvPixelStride
      output[index++] = v.get(offset)
      output[index++] = u.get(offset)
    }
  }
}

/** NV21 需要正偶数宽高，所需字节数超出 `Int` 范围时返回 `null` */
internal fun nv21BufferSize(width: Int, height: Int): Int? {
  if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0) return null
  val pixelCount = width.toLong() * height
  if (pixelCount > Int.MAX_VALUE * 2L / 3L) return null
  return (pixelCount * 3 / 2).toInt()
}

internal fun nv21ToJpeg(data: ByteArray, width: Int, height: Int): ByteArray? {
  val requiredSize = nv21BufferSize(width, height) ?: return null
  if (data.size < requiredSize) return null
  val output = ByteArrayOutputStream()
  val compressed = YuvImage(data, ImageFormat.NV21, width, height, null)
    .compressToJpeg(Rect(0, 0, width, height), 100, output)
  if (!compressed) return null
  return output.toByteArray()
}
