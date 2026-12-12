# Android 窗口引擎实现说明

本文档描述 1.0.38 正式版与 1.0.39-r2 内测版的窗口引擎架构（2026-12-12）。内测新增能力单独标注；已发布二进制以对应 Release 为准。

## 1. 目标与边界

OpalDesk 在普通 Android 应用进程之外运行 shell 守护进程。守护进程为每个受管窗口创建标准全屏模式的任务显示环境；Android 负责应用任务生命周期和应用内容绘制，OpalDesk 主机客户端负责窗口布局、装饰、输入命中和桌面交互。

架构不依赖 OEM Freeform 模式或悬浮标题栏来拼出本机多窗口。它仍然使用 Android 平台能力和部分反射适配，因此跨显示器任务启动、显示器资源、输入注入和外接屏行为无法在所有 ROM 上保证一致。

## 2. 模块边界

| 模块 | 责任 | 主要入口 |
| --- | --- | --- |
| bridge/ | Java shell 守护进程、虚拟显示屏、窗口会话、任务状态、输入、远程流 | OpalDeskDaemon, CompositorEngine, VirtualDisplayPool |
| helper/ | Android 主机 APK、控制台、Compose 工作区、窗口 Surface、激活和外屏 UI | BridgeService, BridgeClient, OpalCompositorWorkspace, WindowSurfaceHost |
| receiver/ | 独立 Android OpalCast 接收应用 | CastHomeActivity, OpalCastClient |
| macos/OpalDeskMac/ | 原生 Swift 6 接收端与 USB ADB 桥接 | OpalDeskMac, OpalDeskCore |
| windows/ | Tauri v2 桌面接收端与 WebView2 前端 | src-tauri/, 同步后的 site/cast/ |
| site/ | 产品展示、Web 接收端、局域网激活页面 | index.html, overview.html, cast/ |

## 3. 主机工作流

1. helper 通过 Wireless Debugging 中的内置 ADB、Shizuku/Sui、电脑 ADB 或可选 Root 引导 daemon。
2. daemon 校验主机 APK 的签名证书，并通过 shell 身份运行。若 Root 启动，则在注册 Binder/控制 Socket 前尝试 fail-closed 降权至 UID 2000；失败时不以 UID 0 继续服务。
3. BridgeService 与 BridgeClient 建立控制通道，传送场景状态、窗口操作、显示策略和输入请求。
4. CompositorEngine 管理窗口会话、Z 顺序、任务对账、位置和显示配置；Android 平台操作由 platform/ 适配层隔离。
5. VirtualDisplayPool 依据设备实际创建结果与配置上限租用显示屏。需要时捕获后台 TaskSnapshot、释放槽位，并在窗口再次活动时尝试恢复。
6. 主机客户端将活动显示画面显示在 TextureView/SurfaceTexture 上，与 Compose 窗口边框、阴影和控制元素一起绘制。

工作区中的拖动主要改变客户端窗口位置，不会在每个拖动帧都调用 VirtualDisplay.resize()。用户提交新窗口尺寸后再更新对应缓冲区/显示尺寸。系统刷新率、客户端帧预算和渲染负载决定最终表现，代码路径本身不等于设备能够持续达到某个固定帧率。

## 4. 显示屏与任务生命周期

VirtualDisplayFactory 根据 Android API 版本选择可用创建方式；AndroidDisplayDriver 管理显示屏与任务操作；TaskApiAdapter 和 TaskLaunchPolicy 负责平台任务启动与状态检查。各 Android 版本和 ROM 的 API 能力并不完全相同。

VirtualDisplayPool 将活动窗口的显示屏作为租约管理。设备或 ROM 拒绝新建显示屏时，池使用实际失败状态调整可用槽位；非活动窗口可显示快照并释放显示屏资源。快照恢复会重新启动或恢复任务，再连接显示 Surface；耗时取决于任务、设备负载和系统调度。

显示器拔插、Activity 生命周期、旋转、窗口分辨率提交和进程恢复都可能令状态发生变化。CompositorTaskReconciler 及显示器策略代码负责将系统观察到的任务/屏幕状态重新映射到应用场景。外屏的有线稳定兼容模式为可选设置，默认关闭。

1.0.39 内测在现有 CompositorEngine、WindowSession、VirtualDisplayPool 与 WindowProfileStore 上加强会话保留、Helper 恢复和窗口实例布局记忆。按应用保存固定渲染分辨率，与 DPI 和窗口几何分离；锁定后由客户端按比例显示画面。窗口尺寸提交优先复用原显示屏，Android 14+ 的特定转场闪屏处理仍可能短暂解绑并恢复原 Surface，不等于重新创建显示屏。任务进程被系统终止时不能保证无损恢复。

## 5. 窗口合成与输入

- WindowSession 保存纯状态字段，CompositorSceneSerializer 生成客户端场景快照。
- OpalCompositorWorkspace 将应用 Surface、窗口 chrome、Dock、菜单栏、任务视图和桌面覆盖层放在同一个 Compose 工作区。
- WindowSurfaceHost 维护 TextureView/SurfaceTexture 生命周期，并在快照和活动画面之间切换。
- WindowSurfaceInputMapper 把工作区坐标转换为目标 VirtualDisplay 坐标。
- daemon 的 PerDisplayInputRouter 首选按 displayId 注入系统输入。设备允许且初始化成功时，回退路径可使用 Linux /dev/uhid 虚拟输入设备。
- ImeDisplayPolicyResolver、DexImeManager 与 helper 端 IME 通道协调软键盘和外接键盘焦点；具体行为取决于系统 IME 和 Android 实现。
- 1.0.38 起优先保留原生 MotionEvent/KeyEvent 的事件语义，物理外设与远程协议输入分离，OpalCast 与 Moonlight 复用受保护的直接路由。不要默认将滚轮或鼠标事件改写为合成触控手势；必要的坐标映射、会话校验与取消处理仍保留。
- 跨屏输入受 ROM 和访问权限限制，UHID 并非所有设备都可用。具体输入边界见 [原生外设路由](native-peripheral-routing.md)。

## 6. Binder 安全边界

- BridgeBinderService 检查调用进程 UID，并要求主机签名证书 SHA-256 与 daemon 构建时预期值匹配。
- daemon 控制通道使用单实例控制 Socket，避免重复实例各自创建显示屏。
- 主机进程验证 daemon 响应，并将用户操作限制在协议声明的事务范围。
- Root 增强仅在明确请求时设置兼容项；常规服务仍以 shell 身份工作。系统设置写入失败不应被解释成激活成功。
- App 内更新对下载产物做摘要与包名检查；签名身份用于安装更新时的 Android 包校验。

## 7. 跨设备输出

daemon 中的远程会话层负责授权、编码、输入和媒体/剪贴板消息。局域网会话使用 TLS 与配对信任流程；Web 页面通过 WebSocket 接入。USB 桌面连接可经 ADB forwarding 建立本地回环通道。

接收客户端包括 Android receiver/、原生 macOS、Windows WebView2 客户端和 site/cast/ 浏览器应用。各端复用消息协议，但功能能力并非完全相同：硬件解码、剪贴板、文件传输、通知、音频、摄像头和麦克风支持需要结合接收端实现与操作系统权限判断。WebCodecs 对某一浏览器/设备可用的编码格式也可能不同。

1.0.39 内测将后台互联与投屏会话分离。原生接收端按经过 TLS 验证的证书指纹识别主机，文件、剪贴板和连接任务按设备及会话归属管理；纯浏览器连接不能自行读取证书，仍需要重新授权。见 [互联契约](INTERCONNECT_ARCHITECTURE.md)、[设备信任](device-trust.md) 与 [AV1 预览](av1-beta.md)。

## 8. 兼容状态与维护

1.0.38 加强原生输入、外屏恢复、窗口布局与串流协商；1.0.39 内测进一步加强窗口会话、互联归属和启动目录校验。历史改动见 [更新日志](../CHANGELOG.md)。

当前已知事项：

- OEM 设备验证仍在进行；部分 ROM 可能拒绝副屏 Activity 启动、输入注入或特定显示器控制调用。
- 有线显示稳定兼容模式需要重新连接显示器后生效。
- Windows 原生客户端的全屏、输入与多设备切换仍需按当前版本实机验证。
- 受保护的应用画面可能由 Android 系统阻止捕获或显示。

纯状态策略和几何逻辑尽量留在可 JVM 测试的类中。主要测试位于 bridge/test/、helper/test/、receiver/test/、site/cast/test/ 和 macOS/Windows 各自测试目录。设备兼容性结论应同时记录机型、Android/API、ROM、显示器/连接方式及启用的兼容模式，不能从浏览器模拟器或某一台设备外推。

## 9. 相关实现

- daemon 入口与配置：bridge/src/io/github/lengsukq/opaldesk/daemon/OpalDeskDaemon.java
- 显示与窗口几何：bridge/src/io/github/lengsukq/opaldesk/daemon/DisplayGeometryUtil.java
- compositor / 池：bridge/src/io/github/lengsukq/opaldesk/daemon/compositor/
- 输入：bridge/src/io/github/lengsukq/opaldesk/daemon/input/
- 平台适配：bridge/src/io/github/lengsukq/opaldesk/daemon/platform/
- Binder 与签名验证：bridge/src/io/github/lengsukq/opaldesk/daemon/ipc/
- Android 工作区：helper/src/io/github/lengsukq/opaldesk/compositor/
- 远程协议实现：bridge/src/io/github/lengsukq/opaldesk/daemon/stream/、site/cast/js/
