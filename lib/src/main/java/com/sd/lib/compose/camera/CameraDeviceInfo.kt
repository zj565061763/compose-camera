package com.sd.lib.compose.camera

import androidx.compose.runtime.Immutable

/** 一次枚举得到的摄像头，调用方应把 [cameraId] 视为不透明标识 */
@Immutable
data class CameraDeviceInfo(
  val cameraId: String,
  val lens: CameraLens?,
)
