package com.sd.lib.compose.camera

/** 摄像头自动对焦状态 */
enum class CameraFocusState {
  /** 未激活自动对焦、尚未开始对焦或会话未运行 */
  Inactive,

  /** 正在对焦扫描 */
  Scanning,

  /** 已合焦 */
  Focused,

  /** 对焦结束但未合焦 */
  Unfocused,
}
