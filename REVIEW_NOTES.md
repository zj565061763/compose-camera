# Camera Library Review Notes

本文记录截至 2026-12-15 已确认的行为不变量、回归测试映射和验证清单，是 `lib` 行为约束的唯一权威记录。

- 修改 `lib` 前必须完整阅读本文件，避免重新引入生命周期、坐标、帧缓冲区和资源释放问题。
- 修改行为时同步更新本文件和对应测试。

## 产品边界

- 内部使用 CameraX 1.5.3（`camera-core`、`camera-camera2`、`camera-lifecycle`、`camera-view`），依赖声明为 `implementation`，公开 API 不暴露任何 CameraX 类型。
- 替换相机后端时必须重新验证 cameraId、帧数据、旋转、镜像和预览坐标转换。
- 库不监听运行时设备变化，也不提供自动热插拔恢复。
- 库不协调并发相机会话，不支持不同 `cameraId` 同时预览。
- `cameraId` 是不透明的 `String`，公开 API 和文档不得承诺数字 ID 语义或列表排序契约。
- 当前实现使用 Camera2 cameraId，调用方不得解析、排序或持久依赖其格式。
- `cameraId` 是否能跨重启保持稳定由设备实现决定。
- 库 Manifest 声明 `CAMERA` 权限，并把 camera 和 autofocus 硬件声明为可选。
- 应用负责运行时授权，只能在授权后组合 `CameraPreview`。

## 公开 API

| API | 职责 |
|---|---|
| `CameraPreview` | 入口 Composable，接收 `state`、`devicesState`、`cameraId`、`CameraMirrorMode`、`ContentScale`、`displayRotation`、`onError` 和 `frameProcessor` |
| `CameraPreviewState` | 单个预览独占的状态，提供 `previewResolution`、`focusState`、`isRequestFocusSupported`、`failure`、`takeScreenshot()`、`requestFocus()`、`retry()` 和帧坐标变换 |
| `CameraFocusState` | 对焦状态：`Inactive`、`Unsupported`、`Scanning`、`Focused`、`Unfocused` |
| `CameraDevicesState` | 最近一次枚举的设备列表、加载或错误状态和 `refresh()`，可由设备选择 UI 与多个预览共享 |
| `FrameProcessor` | `None`（默认）、`Preview`（原始 NV21 帧）、`PreviewSampled`（按间隔截取预览区域） |
| `CameraFrameTransformToken` | 可跨回调保留的轻量令牌，用于校验异步结果是否仍属于当前变换 |

### 预览与设备选择

- `CameraPreview.cameraId == null` 时使用设备列表第一项；非空时精确选择。
- 指定的 `cameraId` 不存在时报告 `CameraNotFound`，禁止隐式回退。
- `CameraPreviewState` 不能在多个同时存在的预览间共享。
- 共享 `CameraDevicesState` 不代表支持多个相机会话同时运行。
- `displayRotation == null` 时监听当前 View 所在显示器的旋转；显式值必须是 `Surface.ROTATION_*`，同时作用于预览显示和帧旋转。
- `CameraPreview.mirrorMode` 只影响预览和坐标矩阵，不修改帧数据。

### 状态与错误

- 启用 `FrameProcessor.Preview` 时，`previewResolution` 是原始帧分辨率；否则是预览流分辨率。
- `previewResolution` 在会话首帧上屏时发布，会话停止后为 `IntSize.Zero`。
- `focusState` 在活动会话无错误运行期间反映实时对焦状态，不支持对焦时固定为 `CameraFocusState.Unsupported`；会话首帧上屏前、相机错误暂停或会话停止后为 `CameraFocusState.Inactive`。
- `isRequestFocusSupported` 表示活动会话无错误运行期间是否支持调用 `requestFocus()` 主动触发对焦（`true` 或 `false`）；会话首帧上屏前、相机错误暂停或会话停止后为 `null`。
- `failure` 只保存需要重新枚举设备或重建相机会话的当前故障。
- 其他普通异常只通过 `CameraPreview.onError` 报告。

### 帧数据

- `Preview` 输出 NV21 原始帧，`PreviewSampled` 按间隔输出预览区域截图。
- `CameraFrame.focusState` 记录采集该帧（原始帧入队或采样帧截图）时的对焦状态。
- `CameraFrame.Preview.data` 和 `CameraFrame.PreviewSampled.data` 只保证在同步回调期间有效。
- 允许跨回调保留的是数据副本、独立 `Bitmap` 或 `CameraFrameTransformToken`。
- `CameraFrame.Preview` 只在 NV21 数据和宽高有效时创建。
- `CameraFrame.Preview.toBitmap()` 返回未旋转的独立图片，转换失败时返回 `null`，不抛出普通转换异常。
- `PreviewSampled.data` 已应用显示旋转和 `ContentScale`，未由相机内容覆盖的区域透明。
- `PreviewSampled.data` 不包含平台镜像、目标镜像或预览上层内容，`rotationDegrees` 固定为 `0`。
- `PreviewSampled.data` 在回调结束后被回收；`createTransformToPreview()` 使用创建帧时记录的尺寸，不得再读取该 Bitmap。
- 无效 token 的 `isSameTransform()` 始终返回 `false`，包括与自身比较。

### 截图与对焦

- `takeScreenshot()` 必须在主线程调用。
- 截图已应用显示旋转、`ContentScale` 和参数指定的镜像模式，不包含预览上层内容。
- `takeScreenshot(mirrorMode)` 的参数只决定返回 Bitmap 的镜像状态。
- 预览未产生有效帧、已离开组合或发生普通截图异常时返回 `null`。
- 截图异常同时通过 `CameraPreview.onError` 报告。
- 成功返回的独立 Bitmap 由调用方负责回收。
- `requestFocus()` 必须在主线程调用。
- `requestFocus()` 在 `isRequestFocusSupported` 为 `true`（当前摄像头支持 `CONTROL_AF_MODE_AUTO` 且支持中心对焦分区，且活动会话无错误运行）时对画面中心触发一次对焦。
- `isRequestFocusSupported` 不为 `true` 或已离开组合时，`requestFocus()` 安全忽略。

## 内部模块分层

| 模块文件 | 职责 |
|---|---|
| `CameraPreview.kt` | Compose 布局、显示旋转监听与错误派发 |
| `CameraPreviewState.kt` | 预览状态与对焦状态快照、`CameraSessionController` 控制挂载、retry 设备刷新协调与故障合并 |
| `PreviewTransform.kt` | 预览布局修饰符、预览几何、宽高比选择、原始帧到预览矩阵与截图绘制 |
| `Nv21.kt` | `YUV_420_888` 转 NV21、尺寸边界校验与 NV21 转 JPEG |
| `CameraDeviceInfo.kt` / `CameraDevicesState.kt` / `CameraDevicesLoader.kt` | 设备模型、设备状态、平台顺序匹配与带版本号去重的异步设备枚举 |
| `CameraSession.kt` / `ListenableFutures.kt` | 单次 CameraX 生命周期绑定、流状态首帧门控、截图、相机状态错误转发与 `ListenableFuture` 回调解包 |
| `CameraFocusState.kt` / `CameraFocusStateMonitor.kt` | 公开对焦状态枚举、Camera2 `CONTROL_AF_STATE` 监听去重与扫描超时兜底 |
| `CameraFocusController.kt` | 对焦能力检测、单次对焦首帧自动触发与显式中心对焦请求 |
| `CameraFramePipeline.kt` | 分析单线程执行器、原始帧分析器与动态间隔采样器 |

## 设备枚举与手动恢复

- `rememberCameraDevicesState()` 首次组合时开始枚举，`ProcessCameraProvider` 就绪前 `isLoading` 为 `true`。
- 之后只有调用 `CameraDevicesState.refresh()`，或关联预览的 `CameraPreviewState.retry()` 触发刷新时才重新枚举。
- 设备列表只包含 CameraX 能打开的摄像头，并按 `CameraManager.cameraIdList` 的平台顺序排列。
- 设备选择与设备列表使用同一个排序函数，`cameraId == null` 时两者选中同一个摄像头。
- 单个设备无法读取 `cameraId` 时跳过；镜头方向读取异常或不是前置、后置时，lens 发布为 `null`，避免异常厂商 HAL 阻断整批设备。
- 枚举失败后结束 loading 并发布错误，不做后台重试。
- 每次枚举完成都递增内部版本号，连续失败使用同一个 `Throwable` 实例时预览也能再次收到错误。
- 同时存在多次刷新时只发布最近一次请求的结果。
- 成功枚举必须清除活动错误，避免后来组合的预览收到陈旧错误。
- `CameraDevicesState.refresh()` 只更新共享设备列表；`CameraPreviewState.retry()` 先关闭当前会话并等待设备刷新完成后重建新会话，避免过渡期二次重绑。
- `retry()` 必须立即清除当前故障，旧会话在 retry 之后报告的故障不得写入 `failure`。
- loader 关闭后不得继续发布设备或错误状态。

## Compose 外壳与相机会话

- `CameraPreview` 负责 Compose 尺寸、显示旋转、设备快照、错误订阅和 retry generation。
- `CameraSession` 表示一次 CameraX 绑定，除帧回调与 `CaptureCallback` 外全部在主线程执行，关闭后忽略所有迟到回调。
- 只有获得非零 Compose 布局宽高、设备首次枚举完成且没有待完成的 retry 刷新时，才创建 `CameraSession`。
- 零尺寸是正常的隐藏或布局过渡，不报告错误。
- 会话通过 `bindToLifecycle` 交给 CameraX 管理，Lifecycle 进入 `STARTED` 时打开相机，进入 `STOPPED` 时关闭。
- 绑定前 Lifecycle 已销毁时直接跳过，CameraX 会静默忽略这类绑定。
- 用例构建、传感器旋转角读取与 `bindToLifecycle` 全程纳入异常捕获，厂商 HAL 异常统一包装为 `CameraOpenFailed`。
- 关闭会话先解绑 `SurfaceProvider` 与分析器，再只解绑本会话创建的用例，不得影响进程内其他 CameraX 使用方。
- `LifecycleOwner`、显示旋转、cameraId、帧处理模式、retry generation 或相关设备快照变化会重建会话。
- 普通布局尺寸、`contentScale`、镜像模式、处理间隔、用户 lambda 或 `onError` lambda 实例变化只更新显示、坐标、采样间隔或回调引用，不得重建会话。
- 可恢复的相机错误由 CameraX 自动重连；外部条件恢复后可以调用 `CameraPreviewState.retry()` 重新绑定。
- 会话控制入口 `CameraSessionController`（含截图、单次对焦与采样配置更新）只在对应会话存在期间有效，会话替换或退出组合后必须按实例身份解除。
- `CameraPreviewState.reset()` 必须同时清零 retry generation，避免同一状态实例再次组合时重放已消费的 `retry()`。

### 首帧

- 以 `PreviewView.previewStreamState` 变为 `STREAMING` 作为会话首帧上屏。
- 重新绑定时 `previewStreamState` 可能仍保留上一个会话的 `STREAMING`，新会话必须先观察到非 `STREAMING` 状态，之后的 `STREAMING` 才算首帧。
- 首帧上屏前不得发布可用的 transform identity，首帧前创建的 token 在首帧后也保持无效。
- 首帧上屏时才读取 `ResolutionInfo`，发布会话布局、`previewResolution`、`focusState`、`isRequestFocusSupported` 并清除会话故障。
- 预览流停止时清除当前会话，但保留最近显示的会话布局，使旧画面在新会话首帧前维持原位置和比例。

## 预览布局、尺寸与镜像

- `PreviewView` 使用 `COMPATIBLE`（TextureView）实现和 `FILL_CENTER`，以支持自定义旋转、截图和父布局裁剪。
- `PreviewView` 按 `ContentScale` 计算出的内容区域保持相机宽高比，并按最大轴比例测量以保留清晰度，自身不再裁剪或留边。
- 内容区域在 Compose 预览区域中居中，超出部分由外层裁剪。
- 非等比缩放和额外镜像围绕中心通过 Compose 图层完成。
- 布局位置在测量阶段直接计算，有效布局尺寸变化时同步更新坐标快照，禁止依赖下一次重组纠正当前帧。
- 预览和分析用例使用同一个宽高比，在 4:3 与 16:9 中选择旋转后最接近 Compose 区域的比例，比例相同时保留 4:3。
- 预览使用 CameraX 默认分辨率；原始帧需要逐帧转换 NV21，分辨率上限为 `1280 × 960`（4:3）或 `1280 × 720`（16:9）。
- 存在不超过上限的候选时（含跨宽高比回退）通过 `ResolutionFilter` 排除超限尺寸，仅当全部输出尺寸均超限时按最小像素面积回退。
- 用例组使用 `ViewPort.FIT`，把预览和原始帧裁剪到两者共同的视野，设备回退到不同比例时坐标仍然对齐。
- 平台镜像以 CameraX 报告的前置镜头为准，额外镜像只用于补偿平台状态与 `CameraMirrorMode` 目标状态的差异。
- 前置摄像头的原始帧旋转角度与预览显示方向分别由 CameraX 计算，帧数据不包含平台镜像。

## 对焦

- 使用 CameraX 默认对焦策略，设备支持 `CONTROL_AF_MODE_CONTINUOUS_PICTURE` 时为连续对焦。
- 支持 `CONTROL_AF_MODE_CONTINUOUS_PICTURE`，或支持 `CONTROL_AF_MODE_AUTO` 且支持中心 AF 分区时具备对焦能力；两者都不满足时首帧上屏后 `focusState` 固定为 `CameraFocusState.Unsupported`，且不启动 `CONTROL_AF_STATE` 监听。
- 支持 `CONTROL_AF_MODE_AUTO` 且支持中心 AF 分区时支持主动触发对焦，活动会话无错误运行期间 `isRequestFocusSupported` 为 `true`，不支持时为 `false`，会话未运行或错误暂停期间为 `null`。
- 具备对焦能力的会话通过 `Preview` 的 `Camera2Interop` 会话捕获回调实时读取 `CaptureResult.CONTROL_AF_STATE` 并映射为 `CameraFocusState`。
- `PASSIVE_SCAN` 与 `ACTIVE_SCAN` 映射为 `Scanning`；`PASSIVE_FOCUSED` 与 `FOCUSED_LOCKED` 映射为 `Focused`；`PASSIVE_UNFOCUSED` 与 `NOT_FOCUSED_LOCKED` 映射为 `Unfocused`；`INACTIVE` 或未上报映射为 `Inactive`。
- 单轮对焦扫描持续达到 `3000ms` 仍未结束时降级为 `Unfocused`，避免异常 HAL 长期卡在扫描态；切换扫描模式或离开扫描态后重新计时。
- 对焦状态监听在相机线程去重，状态变化时切主线程写入 `CameraPreviewState` 快照与 `focusState`，且不会轮换 transform identity。
- 设备支持 `CONTROL_AF_MODE_AUTO` 但不支持 `CONTROL_AF_MODE_CONTINUOUS_PICTURE`，且支持中心 AF 分区时，在每个会话首帧对画面中心自动触发一次对焦，并禁用自动取消以保持焦点。
- 显式调用 `CameraPreviewState.requestFocus()` 时，支持 `CONTROL_AF_MODE_AUTO` 且支持中心 AF 分区的设备均对画面中心触发一次对焦；支持连续对焦的设备保留 CameraX 默认自动取消以恢复连续对焦。
- 不支持 `CONTROL_AF_MODE_AUTO` 或不支持中心 AF 分区的设备安全忽略对焦请求，避免触发 CameraX `IllegalArgumentException`。
- 新的对焦请求会取消进行中的请求，被取消不视为错误；其他对焦失败通过 `onError` 报告。

## 坐标变换

- `CameraPreviewState` 以不可变快照和 `AtomicReference` 跨线程发布变换与对焦状态，分析线程无锁读取，只在主线程整体替换。
- 原始帧变换链为 `raw frame -> crop rect -> rotation -> ContentScale -> target mirror`。
- 目标镜像由当前活动会话的平台镜像与 `CameraMirrorMode` 直接派生，首帧上屏当刻即发布新会话对应的镜像变换，不依赖下一帧重组纠正。
- 会话、有效布局尺寸、`contentScale` 或目标镜像变化必须使旧 transform token 失效。
- 布局为零、裁剪区域无效或无法生成 geometry 时不得发布 transform identity，`isFrameTransformCurrent()` 必须返回 `false`。
- 异步分析结果写回 UI 前必须使用 `CameraPreviewState.isFrameTransformCurrent()` 校验 token。
- `createTransformToPreview()` 对 `Preview` 输入原始缓冲区坐标；检测器输出已按 `rotationDegrees` 旋转时，调用方需先转回原始缓冲区坐标。
- `createTransformToPreview()` 对 `PreviewSampled` 输入 Bitmap 坐标，只补充目标镜像。

## 帧线程与缓冲区

- 只有使用原始 `Preview` 帧处理时才绑定 `ImageAnalysis`，背压策略为 `STRATEGY_KEEP_ONLY_LATEST`。
- `CameraPreview-Analysis` 单线程在首个任务到达时懒创建，由单个正在组合的 `CameraPreview` 在多次会话间复用，退出组合后关闭。
- 原始帧和采样帧回调都在 `CameraPreview-Analysis` 线程同步执行，回调结束后清理残留的线程中断标记。
- 原始帧从 `YUV_420_888` 按行列步长转换为 NV21，写入会话复用的缓冲区；`ImageProxy` 在回调结束后关闭。
- NV21 帧宽高必须为正偶数，所需字节数必须能安全表示为 `Int`，不符合条件的帧直接丢弃。
- `PreviewSampled` 在主线程按间隔截取 `PreviewView`，上一帧仍在处理时跳过本次采样，间隔变化时动态重排下一次触发时间。
- 采样帧的 Bitmap 在回调结束后回收；分析执行器已关闭时在提交处立即回收。
- 会话关闭后不再开始新的帧回调；已经开始的回调不会被等待或中断，可能在关闭后完成。
- 停止活动会话或 `Lifecycle` 进入 `STOPPED` 时关闭当前原始帧分析器并清空 `ImageAnalysis` 缓存，恢复时重新绑定新分析器；采样器按运行轮次丢弃停止前已排队的采样帧。
- 原始帧在任务入队和 NV21 转换前分别记录所属会话，在转换前后校验关闭状态与会话身份一致后才交付，避免排队或转换期间停止、恢复或切换会话后旧帧触发回调或取得新会话 token。
- 帧回调中的普通异常通过 `onError` 报告，致命 `Error` 不得作为业务异常吞掉。

## 截图实现

- 截图源为 `PreviewView.getBitmap()`，它是预览控件显示的画面，包含平台镜像。
- 截图源绘制到 Compose 预览区域尺寸的 Bitmap 中对应的内容区域，完成偏移、裁剪和非等比缩放，区域外透明。
- 截图源与预览区域完全一致且不需要翻转时直接转交，禁止无条件复制第二张 Bitmap。
- 截图请求和渲染在同一次主线程调用中完成，必须使用同一份状态快照。
- `PreviewSampled` 始终移除平台镜像。
- `takeScreenshot()` 比较平台镜像和参数要求的目标镜像，只在两者不同时翻转返回像素。

## 错误与清理

- `onError` 通过主线程消息队列调用，确保用户回调异常位于库内部 `try/catch` 之外。
- 退出组合后丢弃尚未送达的 `onError`。
- `onError` 接收设备枚举、选择、打开、配置、运行、帧回调、对焦和截图异常。
- 设备枚举、相机选择、`ProcessCameraProvider` 初始化、绑定和 CameraX 相机状态错误必须同时写入 `CameraPreviewState.failure`。
- 同时存在时，`failure` 优先返回会话故障，其次返回设备枚举故障。
- 会话故障在新会话首帧上屏、已上屏会话自动重连回到无错误的 `OPEN` 状态或调用 `retry()` 后清除；已上屏会话在非无错误 `OPEN` 状态期间暂停采样与对焦，恢复无错误 `OPEN` 后继续。
- 设备枚举故障在枚举成功或调用 `retry()` 后清除，新会话首帧不清除它。
- 对焦、帧处理和截图异常不得写入 `failure`，只通过 `onError` 作为诊断事件报告。
- `CameraPreviewException` 区分无设备、目标不存在、打开或配置失败以及运行错误。
- 绑定或配置失败报告为 `CameraOpenFailed` 并保留 cause。
- CameraX 相机状态错误在 `OPEN` 或 `CLOSING` 状态报告为 `CameraRuntimeError`，其余状态报告为 `CameraOpenFailed`，`cameraErrorCode` 为 `CameraState` 错误码。
- 同一个相机状态错误在自动重连过渡态期间只报告一次，回到无错误的 `OPEN` 或 `CLOSED` 状态后再次出现时重新报告。

## 测试与验证

测试均位于 `lib/src/androidTest`，通用测试规范见 `AGENTS.md`。

| 测试类 | 覆盖范围 |
|---|---|
| `CameraPreviewStateTest` | 原始帧与采样帧矩阵、裁剪区域与无效原始帧布局校验、四个旋转方向、目标镜像与前后置切换首帧镜像派生、token 失效、会话替换、对焦状态与主动对焦能力 `isRequestFocusSupported`（含 `Unsupported`、被动连续对焦、暂停恢复置 `null`、跨会话隔离与 token 保持）、采样帧对焦状态记录、故障优先级与自动重连清理、首帧前相机状态错误重连去重与恢复重报、截图渲染、宽高比选择、分析分辨率上限过滤 |
| `Nv21Test` | YUV_420_888 行列步长转换、NV21 尺寸校验、`toBitmap()` |
| `CameraDevicesStateTest` | 设备发布、同一异常连续失败、过期与关闭后的结果 |
| `CameraFocusStateMonitorTest` | Camera2 对焦状态映射、按对焦能力挂载捕获回调、相机线程去重、扫描超时降级重置与停启关闭隔离 |
| `CameraFocusControllerTest` | 对焦能力与 `isRequestFocusSupported` 分级及自动取消策略、单次对焦首帧自动触发与重复启动幂等、停启恢复触发、连续对焦显式触发与首帧跳过、定焦与被动连续对焦忽略、同步与异步对焦异常转发、取消与关闭后错误过滤 |
| `CameraFramePipelineTest` | 原始帧转换期关闭、会话切换与排队期间停止恢复的丢弃及跨会话 token 隔离、原始帧入队对焦状态记录、采样背压丢帧、停止或停启后跳过排队帧、Bitmap 回收、间隔动态缩短重排、执行器关闭时拒绝任务与资源回收、线程中断隔离 |
| `CameraPreviewIntegrationTest` | 真实相机下的 NV21 帧与旋转、采样帧、截图镜像、`Fit` 留边布局、平台设备顺序、cameraId 选择与各摄像头对焦能力校验、错误报告、retry 刷新协调与连续重试、运行期抢占重连的采样与对焦状态及 `isRequestFocusSupported` 暂停恢复和故障自动清除、布局与镜像变化不重建会话、帧处理模式变化重建会话、Lifecycle 停止与恢复及排队旧帧隔离、退出组合后重置状态并关闭分析线程 |
| `CameraManifestTest` | 合并后的相机硬件特性仍为可选 |

- 仪器测试 APK 的 targetSdk 与 compileSdk 保持一致，避免只覆盖旧版兼容行为。
- 真实相机测试自动授予 CAMERA 权限，并按设备能力跳过没有相机的场景。
- 除 API 35 外，至少在 API 23 模拟器上运行一次完整仪器测试，覆盖 `minSdk`。

```bash
./gradlew :lib:compileDebugKotlin :lib:compileDebugAndroidTestKotlin
./gradlew :lib:lintDebug :lib:assembleRelease
./gradlew :lib:connectedDebugAndroidTest
./gradlew :lib:publishToMavenLocal
git diff --check
```

硬件差异仍需真机验证，重点包括：

- 前置镜像。
- 四个显示方向，以及 `displayRotation` 覆盖系统方向。
- 预览与原始帧是否变形，原始帧 `rotationDegrees` 是否与画面一致。
- 只支持单次自动对焦的设备。
- 无相机、相机占用和运行错误恢复。

自动热插拔不属于支持范围。
