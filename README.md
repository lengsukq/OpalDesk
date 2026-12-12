**简体中文** | [English](./README.en.md)

# <img src="site/assets/icon.svg" alt="OpalDesk Icon" width="42" height="42" align="top" /> OpalDesk

> [3D 产品舞台](https://lengsukq.github.io/OpalDesk/) · [真机画廊与交互式布局示意](https://lengsukq.github.io/OpalDesk/overview.html) · [Web 接收端与局域网激活](https://lengsukq.github.io/OpalDesk/cast/) · [下载 Releases](https://github.com/lengsukq/OpalDesk/releases/latest) · [更新日志](CHANGELOG.md)

OpalDesk 是面向 Android 手机、平板和外接屏的桌面工作站。它在标准全屏应用任务与独立 VirtualDisplay 上管理窗口，由 OpalDesk 客户端绘制窗口边框、Dock、工作区和任务视图。项目优先使用 Shizuku/Sui、Wireless Debugging 或 ADB 启动 shell 守护进程，不要求常规使用 Root，也不依赖厂商私有 Freeform 窗口模式。

## 把 Android 设备变成真正的桌面工作站

- **一部手机，多种使用方式**：在手机/平板本机运行多窗口桌面，也可以连接 USB-C 外屏，或从另一台 Android 设备、Mac、Windows 和浏览器远程操作。
- **投屏之外的设备互联**：使用 OpalCast 连接设备、访问文件、同步剪贴板与通知；投屏结束后仍可保留后台连接（依平台支持）。
- **独立窗口，而非单纯镜像**：应用拥有独立虚拟屏，支持窗口布局、任务组、单应用显示配置及资源调度。

正式版：[1.0.38](https://github.com/lengsukq/OpalDesk/releases/tag/v1.0.38) · 内测版：[1.0.39-r2](https://github.com/Su163/OpalDesk/releases/tag/beta-v1.0.39-r2)（建议主机与控制端使用同一版本并重新激活引擎）。

## 两种工作模式，一套窗口引擎

| 普通桌面 | 台前调度（预览功能） |
| --- | --- |
| 自由窗口、桌面图标、小组件与 Dock | 独立任务组、专注工作区与自动隐藏 Dock |
| 自由拖动、缩放与窗口布局 | 拖拽吸附、智能分屏、组内布局记忆 |
| 个性化桌面与快捷方式 | 侧边任务组切换、应用中心添加并打开应用 |

通过控制中心、设置或 Dock 切换模式。台前调度拥有独立状态和布局策略，复用底层窗口引擎；当前仍需进一步真机验证，任务组布局记忆不等同于跨重启恢复。

## 平台与组件

| 组件 | 运行环境 | 用途 |
| --- | --- | --- |
| **OpalDesk Android 核心主机（被控端）** | Android 11–17（API 30–37） | 本机工作站、外接显示器、窗口和输入管理、跨设备发送端 |
| **OpalCast Android 控制端** | Android 5.0+（API 21+） | 独立 Android 接收 App；不需要启动 OpalDesk 守护进程 |
| OpalCast macOS 控制端 | macOS 14+ | 原生桌面接收端，支持 USB ADB 与局域网连接 |
| OpalCast Windows 控制端 | Windows 10/11 x64 | Tauri v2 桌面接收端，使用 WebView2 |
| OpalCast Web 控制端 | 支持所需 WebCodecs 的现代浏览器 | 无需安装桌面客户端；通过局域网连接 OpalDesk |
| Linux / 平板浏览器 | 支持所需 WebCodecs 的现代浏览器 | 使用 Web 接收端；具体编解码能力取决于浏览器和设备 |

主机端 Android 版本与 OpalCast 接收端的 Android 版本要求不同。暂不提供鸿蒙系统专项适配。外接显示器、无线显示、高刷新率、编码器和跨屏输入支持均取决于设备、ROM、连接方式与目标应用。

## 真机截图

以下画面来自页面标注的 Xiaomi Pad 8 Pro（Android 17）与 Xiaomi 14 Pro（Android 16），展示本机工作站、跨设备投屏和触控板界面。截图记录的是对应设备与版本，不代表所有机型上的兼容性或性能结果。更多画面见[真机画廊](https://lengsukq.github.io/OpalDesk/overview.html#gallery)。

<table>
  <tr>
    <td align="center"><img src="site/assets/screenshots/dex-workstation-light.jpg" alt="OpalDesk 本机桌面工作站实拍" /><br />本机桌面工作站</td>
    <td align="center"><img src="site/assets/screenshots/cast-desktop-phone-to-tablet.jpg" alt="OpalDesk 手机向平板投屏实拍" /><br />手机到平板投屏</td>
    <td align="center"><img src="site/assets/screenshots/phone-trackpad.jpg" alt="OpalDesk 手机触控板实拍" /><br />手机触控板</td>
  </tr>
</table>

## 能做什么

- **多窗口工作站**：在独立虚拟显示屏中运行应用，由客户端合成窗口 chrome、Dock、菜单栏、任务切换视图和工作区。支持拖动、缩放、吸附、最大化、窗口布局与已保存的任务布局。
- **自适应应用显示**：统一自动布局，无需手动选择手机、平板或桌面显示模式。窗口大小与界面缩放分别管理，大屏工作区预留足够的逻辑显示空间。支持响应式布局的应用可根据可用空间呈现单栏或多栏界面。
- **独立应用缩放**：从窗口标题栏或应用菜单打开显示设置，以百分比调整文字及控件大小，松开滑块即应用并记忆配置，也可恢复默认。窗口位置、大小和显示配置分别保存。
- **窗口资源管理**：后台窗口可保存 TaskSnapshot 并在使用时重新取得虚拟显示屏；恢复耗时会随设备和应用而变。
- **触控与输入**：转发触摸、键鼠、滚轮与手写笔输入；提供输入法显示策略、快捷键和自定义键鼠映射。特定 ROM 可能限制跨显示器事件，兼容回退是否可用也取决于设备权限。
- **外接显示器**：连接支持 DisplayPort Alt Mode 的 USB-C 扩展坞或显示器后，可使用独立外屏工作区。分辨率、方向和刷新率列表由设备及显示器决定；有线显示兼容模式默认关闭，按需开启。
- **跨设备连接**：手机与平板之间可共享桌面或单个应用。控制端统一为 OpalCast（Android、macOS、Windows、Web）。支持的音频、剪贴板、文件、通知、媒体和摄像头/麦克风功能依各端和已授权选项而定。
- **个性化与设置**：主题中心、全局配色、图标风格、主题方案保存、本机与外屏界面缩放、设置搜索定位，以及可选三指手势。
- **桌面工具**：包括统一应用搜索、Dock 与桌面快捷方式、窗口布局保存、桌面小组件、通知中心、控制中心及深浅主题。
- **免 Root 优先**：可通过设备内 Wireless Debugging、Shizuku/Sui 或电脑 ADB 激活。通过 Root 启动时，守护进程会在注册服务前尝试降权至 Android shell 身份；Root 增强设置为可选项。

### 已发布功能（1.0.37–1.0.38）

- **官方插件中心**：Moonlight 与 IPv6 公网远程控制采用独立签名插件、独立版本和声明式设置；插件独立安装和更新，普通局域网投屏无需安装插件。
- **多设备工作台**：一个 OpalCast 可维护多个后台设备连接，任一时刻只选择一台作为投屏目标。文件、通知和剪贴板操作按已验证设备归属；不同平台的连接方式与功能范围有所差异。
- **桌面体验**：窗口动效速度、关闭收缩幅度和玻璃通透度可调；增加区域截图、显示器名片与 Dock 计数器等工具。
- **传输与更新**：强化断点恢复和下载防覆盖，Android、macOS、Windows 接收端增加手动检查更新入口（Web 无安装器更新）。Windows 已提供安装包，具体功能和多设备真机兼容性仍因平台及设备而异。

- **原生输入与画质**：保留 Android 原生触摸、键盘、滚轮及手写笔事件语义；H.264/HEVC 默认，支持可选 AV1 硬件串流预览（依设备和接收端能力协商）。
- **独立息屏**：使用投屏内的息屏功能，硬件息屏失败时可使用伪息屏；不等同于系统锁屏。
- **AI 自动化（预览）**：本机 MCP 接口支持授权后的状态查询、窗口控制、截图和调试；通过 ADB 转发连接，详见 [MCP 使用说明](docs/automation-mcp-plan.md)。

### 1.0.39 内测新增

- **窗口与桌面**：单应用固定渲染分辨率与 DPI、窗口和实例布局记忆、窗口性能 HUD、Dock 顺序稳定、Pogo-Pin 触控板识别、任务组与 Helper 恢复优化。
- **跨设备互联**：设备独立工作台、USB 后台连接、投屏目标切换、设备归属隔离、统一文件任务与断点续传；Windows 新增内置 ADB 和便携 ZIP。
- **连接可靠性**：Moonlight 发现和低延迟优化；协商失败处理；原生接收端按完整证书身份保存信任，地址变化不等于新设备。纯 Web 端仍需要重新授权。
- **激活与反馈**：按实际 UID 检查启动目录，修复输入法组合输入与重复重启问题，反馈新增使用场景，Android 控制端也支持诊断日志和反馈关联。

上述为内测功能，不代表已通过所有设备的真机验收。具体变化见 [更新日志](CHANGELOG.md)。

## 快速开始

**手机 A 被控制，手机 B 控制 A：** A 安装 `OpalDesk_v<版本>.apk`，B 安装 `OpalCast_v<版本>.apk`。电脑控制 A 时安装 `OpalCast_v<版本>-macos.zip` 或 `OpalCast_v<版本>-windows-x64-setup.exe` / `.msi`，也可打开 [OpalCast Web](https://lengsukq.github.io/OpalDesk/cast/)。旧版电脑客户端曾使用 OpalDesk 名称；Android 两个包的名称不变。

1. 从 [GitHub Releases](https://github.com/lengsukq/OpalDesk/releases/latest) 下载 Android 主机 APK 并安装。
2. 打开 OpalDesk，按激活引导启动引擎。已配置 Shizuku/Sui 时优先使用；也可选择设备内 Wireless Debugging 或电脑 ADB。设备重启后通常需要重新激活。
3. 在 OpalDesk 控制台进入桌面工作站，打开应用并通过 Dock、窗口菜单或键盘快捷键管理窗口。
   - 窗口可自由拉伸、吸附、最大化或全屏；如文字过大或过小，可在标题栏的百分比按钮中调整应用界面缩放。
   - 若应用在尺寸变化后未及时更新布局，可通过窗口菜单的「重新加载应用」或关闭后重新打开；具体是否支持动态单双栏切换取决于应用。
4. 连接另一台接收设备时，让两台设备处于同一局域网，在互联页面选择接收端并确认配对。桌面浏览器也可直接打开 [Web 接收端](https://lengsukq.github.io/OpalDesk/cast/)。
5. 使用 USB-C 外接屏前，确认手机/平板支持有线视频输出；不支持 DP Alt Mode 的接口或扩展坞无法提供独立视频输出。

更多步骤与排障见 [使用指南](docs/USER_GUIDE.md)。

## 权限与兼容性说明

核心工作站不需要无障碍服务，也不使用悬浮标题栏拼接窗口。系统在具体功能启用时可能请求通知、局域网、蓝牙、通知读取、麦克风、摄像头或其他权限。接收端独立应用小窗需要接收设备授予悬浮窗权限；通话控制、通知同步和媒体回传也各自需要相应的可选权限。

不同设备对 VirtualDisplay、任务启动、外接显示器、刷新率和输入注入的实现有差异。受保护内容、拒绝副屏启动的应用、系统后台限制或 ROM 对隐藏平台接口的限制，可能造成黑屏、无法启动或输入不完整。兼容设置默认关闭，建议只在相应设备出现问题时开启。部分 OEM ROM 的任务启动和 Windows 伴侣端全屏仍需进一步验证。

应用的响应式布局由 Android 配置与应用自身实现共同决定。较大的界面缩放可能减少可用逻辑空间；部分应用需要重新加载才会切换布局。窗口引擎针对异常系统装饰层和状态栏 inset 提供受管任务范围内的兼容处理，不强制裁剪应用画面；实际效果因系统和应用而异。

网页上的多窗口模拟器和 3D 舞台是交互式产品示意，不会创建真实 Android VirtualDisplay，也不代表某台设备的帧率、唤醒耗时或兼容性测量。真机画廊中的截图来自页面标注的设备。

## 架构概览

- **bridge**：纯 Java Android shell 守护进程。管理窗口会话、VirtualDisplay 池、显示驱动、任务对账、输入路由、远程连接与 Binder/Socket 通信。
- **helper**：Android 主机 APK。提供控制台、Compose 工作区、窗口画面宿主、激活、桌面、外屏、跨设备和设置界面。
- **receiver**：单独的 OpalCast Android 接收 APK，面向 API 21 及以上设备。
- **macos / windows**：原生 Swift 6 macOS 客户端和 Tauri v2 Windows 客户端。
- **site**：GitHub Pages 产品展示、Web Cast 接收端与局域网激活页面。
- **plugins / shared/plugins**：官方插件独立源码、共享签名格式与 SDK 契约；正式模式下与主程序分离构建。
- **docs**：用户指南、Android 窗口引擎实现说明与国际化规范。

守护进程与主机 APK 通过经过签名校验的 Binder IPC 通信。应用画面通过 TextureView/SurfaceTexture 进入 Compose 工作区；窗口移动主要改变客户端的窗口几何，窗口尺寸变化在提交后调整对应显示屏。显示屏配额不足时，后台窗口可进入快照休眠。详细说明见 [Android 窗口引擎实现说明](docs/ANDROID_WINDOW_ENGINE_DESIGN.md)。

## 本地开发

环境要求：Android SDK（API 37 / Build Tools 37.0.0）、JDK 21；桌面客户端需要对应平台工具链。签名与设备连接按各脚本提示配置。

    # 调试 APK；构建过程中会同步 bridge 守护进程 JAR
    ./gradlew :helper:assembleDebug

    # 安装到已连接设备并启动守护进程
    ./scripts/dev-deploy.sh --logs

    # 构建 OpalCast Android 接收端
    ./scripts/build-receiver.sh

    # macOS 原生客户端
    cd macos/OpalDeskMac
    swift build

Windows 客户端需在 Windows 10/11 x64 环境中构建：

    cd windows
    npm run build

Android JVM 单元测试：`./gradlew :bridge:test :helper:testDebugUnitTest`。发行版签名流程见 [scripts/init-signing.sh](scripts/init-signing.sh)、[scripts/init-receiver-signing.sh](scripts/init-receiver-signing.sh) 及 [更新日志](CHANGELOG.md)。

## 项目文档

- [使用指南](docs/USER_GUIDE.md)
- [Android 窗口引擎实现说明](docs/ANDROID_WINDOW_ENGINE_DESIGN.md)
- [跨端国际化规范](docs/I18N_SPEC.md)
- [官方插件构建与发布](plugins/README.md)
- [官方插件注册与开发指南](plugins/REGISTRATION.md)
- [OpalCast 应用内更新](docs/OPALCAST_IN_APP_UPDATE.md)
- [OpalCast 四端布局与验收](docs/OPALCAST_UI_OPTIMIZATION_PLAN.md)
- [跨设备互联架构](docs/INTERCONNECT_ARCHITECTURE.md)
- [设备身份与信任](docs/device-trust.md)
- [原生输入路由](docs/native-peripheral-routing.md)
- [AV1 串流预览](docs/av1-beta.md)
- [AI MCP 自动化预览](docs/automation-mcp-plan.md)
- [更新日志](CHANGELOG.md)
- [Windows 客户端开发说明](windows/README.md)
- [第三方组件声明](THIRD_PARTY_NOTICES.md)

## 许可

OpalDesk 使用 MIT License。早期外接显示器探索源自 [ExtBridge](https://github.com/duppjuzo/ExtBridge)，当前项目有独立的包名、版本、客户端和实现。第三方组件声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
