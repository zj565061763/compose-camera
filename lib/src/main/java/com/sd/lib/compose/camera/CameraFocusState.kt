package com.sd.lib.compose.camera

/** 摄像头对焦状态 */
enum class CameraFocusState {
  /** 会话未运行，或支持对焦但当前未激活 */
  Inactive,

  /** 当前摄像头不支持对焦 */
  Unsupported,

  /** 正在对焦扫描 */
  Scanning,

  /** 已合焦 */
  Focused,

  /** 对焦结束但未合焦 */
  Unfocused,
}
