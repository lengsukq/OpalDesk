# OpalDesk Linux Wayland 原生客户端设计方案

设计定稿 · 2026-11-29

## 1. 背景:Web 端的延迟与割裂感根因

现有 Web 被投屏端(`site/cast/`)的链路为:`wss://`(TCP+TLS)单条 WebSocket 二进制消息传完整视频帧 → WebCodecs 解码 → `requestAnimationFrame` 节流渲染 canvas → 浏览器合成器 → Wayland/X11 合成器。Linux 桌面上实测延迟高、画面割裂感强,根因分四层:

| 层 | 问题 | 证据 |
| --- | --- | --- |
| 传输 | 走 TCP:丢包重传队头阻塞、拥塞退避;1080p 关键帧单帧可达数百 KB,一条 WS 消息即一帧,任何网络抖动直接变成排队延迟 | `site/cast/js/cast_session_transport.js` 仅有 WebSocket 路径 |
| 无 UDP/FEC | 守护进程已有 OPU1 UDP 媒体通道(AES-128-GCM + GF(2^8) Reed-Solomon FEC、DSCP EF),但浏览器拿不到裸 UDP,Web 端完全用不上 | `bridge/.../stream/OpalCastUdpMediaChannel.java` |
| 解码渲染 | WebCodecs 解码后靠 rAF 节流渲染 canvas,帧节奏与解码完成时间错位 → 撕裂感/跳帧;浏览器内部还有一层合成 | `site/cast/js/video_decoder.js` |
| 合成层级 | 手机编码 → 浏览器合成 → 桌面合成器,至少多 2~3 个缓冲周期 | — |

macOS 原生端(`macos/OpalDeskMac`)走的是另一条通路:裸 TLS 流(`OpalCastFrameTransport.raw()`)+ VideoToolbox 零拷贝 + `AVSampleBufferDisplayLayer` 的 `DisplayImmediately`(无效 PTS、不追时钟、解码队列只留 ≤1 帧积压、坏帧即 IDR 重载)。Linux 客户端的目标就是复刻这条低延迟通路并原生化窗口。

## 2. 目标与量化指标

- **延迟**:Wi-Fi 局域网玻璃到玻璃(glass-to-glass)< 80ms(M1 阶段 < 100ms 即可),对比 Web 端当前 200ms+;
- **流畅**:vblank 锁相渲染,零撕裂;Wi-Fi 5% 丢包下不卡顿(UDP+FEC 生效后);
- **窗口**:每个 OpalDesk 窗口 = 1 个原生 `xdg_toplevel`(M3 起),移动/缩放/最大化/焦点全部交给本机 Wayland 合成器;
- **首版功能面**:视频 + 鼠标键盘 + 音频转发 + 双向剪贴板 + 中文 IME 文本桥 + 文件拖拽传输;
- **架构约束**:守护进程零改动(最多 `clientPlatform="linux"` 一处字符串放行),全部新代码在 `linux/` 新目录内,不触碰 `bridge/`、`helper/`、`macos/`、`windows/` 现有模块。

## 3. 总原则:复用 OpalCast v1.3,协议零扩展

协议(`bridge/.../stream/OpalCastProtocol.java`)是平台无关的 18 字节 `OPD1` 大端帧格式,`HELLO` 中 `clientPlatform` 仅为信息字符串。Linux 端作为新平台接入:

| 能力 | 协议现成支撑 |
| --- | --- |
| 低延迟传输 | `AUTH_RESULT` 已携带 `udpMediaPort/udpSessionId/udpKeyBase64/udpFecPct`,OPU1 UDP 通道 + punch 握手 + RS FEC(64 数据 + 16 校验分片、1180B 分片、AES-128-GCM、DSCP EF) |
| 整桌面流 | `SESSION_ROLE_DESKTOP` |
| 每窗独立流 | `SESSION_ROLE_STANDALONE_APP`(macOS Popout 已验证,`PopoutWindowManager` 同时 3 窗) |
| 窗口操作 | `TYPE_WINDOW_ACTION`(popout/关闭/最小化/分屏等) |
| 尺寸协商 | `TYPE_RESIZE_CONFIG`(width/height/dpi/fps/bitrate) + `TYPE_REQUEST_IDR` |
| 输入 | `TYPE_INPUT_MOUSE/TOUCH/KEY/TEXT`(16 指针触摸、绝对坐标鼠标) |
| IME 桥 | `TYPE_IME_REQUEST`(下行) + `TYPE_INPUT_TEXT`(`TEXT_MODE_COMMIT_PASTE`)上行 |
| 剪贴板 | `TYPE_CLIPBOARD_PUSH`(文本 + PNG 图片)双向 |
| 文件 | `TYPE_FILE_TRANSFER_CHUNK`(START/DATA/END/ABORT + ACK)、`TYPE_FILE_OP_REQUEST/RESPONSE`、`TYPE_FILE_PULL_CHUNK` |
| 音频 | `TYPE_AUDIO_CONFIG/FRAME`(AAC-LC + AudioSpecificConfig) |
| 应用目录 | `TYPE_APP_LIST`(含 `iconPngBase64` 图标) |
| 延迟测量 | 帧头自带 `timestampUs`,`TYPE_PING/PONG` 测 RTT |

## 4. 架构总览

```mermaid
flowchart LR
    subgraph Phone["OpalDesk 守护进程 (Android, uid=2000)"]
        VDEnc["每窗口 VirtualDisplay → MediaCodec H.264/HEVC 编码"]
        Srv["RemoteStreamServer :19878\nTLS 嗅探 + WS + UDP OPU1"]
    end

    subgraph Linux["OpalDeskLinux (Rust, Wayland 原生)"]
        subgraph Transport["传输层"]
            TLS["TLS/TCP 控制通道\nrustls + TOFU"]
            UDP["UDP OPU1 媒体通道\nAES-GCM + RS FEC + punch"]
        end
        subgraph Core["会话与解码"]
            Sess["会话状态机\ndesktop / standalone_app ×N"]
            Dec["AnnexB → FFmpeg VAAPI 硬解\nhas_b_frames=0"]
            Dmabuf["dmabuf / SHM 帧输出\n单槽队列永远最新帧"]
        end
        subgraph Wayland["Wayland 前端"]
            Win["xdg_toplevel ×N\nlinux-dmabuf-v1 直接 attach\nwl_callback vblank 锁相"]
            Inp["pointer/keyboard/touch\nXKB → Android keycode"]
            Ime["text-input-v3 → TYPE_INPUT_TEXT\nfcitx5 / ibus 原生输入法"]
            Clip["wlr-data-control 剪贴板"]
            Drop["wl_data_device 文件拖拽"]
            Aud["symphonia AAC-LC\ncpal → PipeWire"]
        end
    end

    VDEnc --> Srv --> TLS --> Sess
    Srv --> UDP --> Dec --> Dmabuf --> Win
    Win --> Inp --> Sess
    Ime --> Sess
    Clip <--> Sess
    Drop <--> Sess
    Dec --> Aud
    Sess -->|"RESIZE / IDR / WINDOW_ACTION"| TLS
```

## 5. 模块设计

### 5.1 协议层(opalcast-protocol)

- 移植 `OPD1` 18 字节帧头(魔数/类型/flags/payloadLen/timestampUs,大端)与全部会话用到的二进制 payload(约 15 个结构);
- **跨语言金样本测试**:利用 `bridge/test` 已有 JVM 单测思路,由 Java 端编码器输出 golden bytes,Rust 端 roundtrip 对拍,协议永不错位;
- 帧类型分四组:会话(HELLO/AUTH/DEVICE_STATE/RESIZE/APP_LIST)、输入(MOUSE/TOUCH/KEY/TEXT/CLIPBOARD)、媒体(VIDEO_CONFIG/FRAME、AUDIO_CONFIG/FRAME、IME_REQUEST)、文件与窗口操作。

### 5.2 传输层(opalcast-transport)

- **TCP 控制通道**:rustls + 自定义 TOFU 证书校验(指纹首连入库,对齐 macOS TrustStore 行为),`TCP_NODELAY`,承载输入/剪贴板/文件/全部控制帧;
- **UDP 媒体通道**:逐字节移植 `OpalCastUdpMediaChannel` + `ReedSolomonFec.java`(保证字节级互通,不引入第三方 FEC crate),单代即时重组、乱序容忍、超代回退 TCP;
- 传输抽象 trait 统一"帧收发",会话层不感知底层是 TLS 还是 UDP。

### 5.3 解码渲染(核心低延迟路径)

| 环节 | 方案 | 预算 |
| --- | --- | --- |
| 解封装 | 移植 `AnnexBParser.swift` → Rust | ~0 |
| 解码 | ffmpeg-sys-next + `AV_HWDEVICE_TYPE_VAAPI`,`has_b_frames=0` 关重排 | 3~8ms |
| 上屏 | `VASurface` → `vaDeriveImage` → dmabuf fd → `linux-dmabuf-v1` 直接 attach,**视频路径无 GL/EGL、无 CPU 拷贝**;缩放交给 `viewport` + fractional-scale-v1 | ~1ms |
| 节奏 | 解码线程产帧进**单槽队列**(永远覆盖旧帧),`wl_surface.frame` callback(vblank 锁相)驱动 commit;积压 >1 帧丢旧帧;500ms 无帧主动 `TYPE_REQUEST_IDR` | 1 帧 |
| 兜底 | 无 VAAPI 环境:`sws_scale` → SHM `wl_buffer`,同一 trait 两实现 | +5~10ms |
| 自愈 | 解码器失败/流断:flush + IDR 请求(对齐 macOS `VideoDisplayRenderer` 行为) | — |

### 5.4 窗口模型(分阶段,两种模式长期共存)

- **M1 整桌面画布**:1 个 `desktop` 会话 → 1 个 `xdg_toplevel` 渲染整个合成画布,输入按画布坐标映射(移植 `CoordinateMapper.swift`);
- **M3 每窗一原生窗口**:每窗 1 个 `standalone_app` 会话 → 1 个 `xdg_toplevel`,画面即该窗口自己的流(窗口内容本就来自独立 VirtualDisplay);装饰用 `xdg-decoration`(服务端装饰优先);尺寸变化 = `RESIZE_CONFIG` + 等新尺寸 IDR 首帧;
- 两种模式可混用;并发 popout 数量可配置(macOS 端上限 3,Android 端并发编码器实例有限,协商失败自动降级为桌面画布模式)。

### 5.5 输入与 IME

- 鼠标/滚轮:wl_pointer → `TYPE_INPUT_MOUSE`(绝对坐标);触摸:wl_touch → `TYPE_INPUT_TOUCH`;
- 键盘:XKB keycode → Android keycode(移植 `KeyCodeMapper.swift`,metaState 同理);
- 中文 IME:`text-input-v3` 接 fcitx5/ibus,IME commit string → `TYPE_INPUT_TEXT`(`COMMIT_PASTE`)直写手机焦点窗口;下行 `TYPE_IME_REQUEST` 时聚焦本机输入区。

### 5.6 音频 / 剪贴板 / 文件

- 音频:`symphonia`(纯 Rust AAC-LC,零 C 依赖)→ `cpal` → PipeWire,无 jitter buffer;
- 剪贴板:`wl-clipboard-rs`(wlr-data-control)双向同步文本与 PNG;
- 文件:`wl_data_device` 拖入 → `TYPE_FILE_TRANSFER_CHUNK` 分片上传 + ACK;拖出走 `FILE_PULL_CHUNK` 拉取后作为 drag payload 提供。

### 5.7 启动器 Dock(M5)

`TYPE_APP_LIST` + 图标渲染一个轻量原生启动器(iced),点击 = 发起 `standalone_app` 会话或桌面模式窗口操作。

## 6. Rust Workspace 结构

```text
linux/OpalDeskLinux/
├── Cargo.toml                  # workspace
├── crates/
│   ├── opalcast-protocol/      # OPD1 帧 + payload 编解码 + 金样本测试
│   ├── opalcast-transport/     # TLS(TOFU) 裸流 + UDP OPU1/FEC + punch
│   ├── opalcast-session/       # 会话状态机: desktop / standalone_app / IDR / 重连
│   └── opal-video/             # AnnexB + FFmpeg VAAPI 硬解 → dmabuf/SHM
└── src/ (bin: opaldesk-linux)  # Wayland 前端: 窗口/输入/IME/剪贴板/拖拽/音频
```

依赖选型:`wayland-client` + `smithay-client-toolkit`、`xkbcommon`、`wl-clipboard-rs`、`rustls`、`tokio`、`aes-gcm`、`ffmpeg-sys-next`、`symphonia`、`cpal`、`iced`(仅 Dock UI)、`clap`。

## 7. 里程碑与验收

| 阶段 | 内容 | 验收标准 |
| --- | --- | --- |
| **M0** (0.5 周) | workspace 脚手架、协议 crate + 金样本测试、TLS TOFU 连上真机 | CLI 输出 DeviceState,协议对拍全绿 |
| **M1** (1~2 周) | desktop 会话:AnnexB→VAAPI→dmabuf 直附 + frame callback 节奏 + 鼠标键盘 | 玻璃到玻璃 <100ms、零撕裂、30 分钟稳定 |
| **M2** (1 周) | UDP+FEC+积压丢弃+IDR 自愈 + 音频转发 | Wi-Fi 5% 丢包不卡顿,延迟 <80ms,音画偏移 <60ms |
| **M3** (1~2 周) | standalone_app 多会话、每窗 xdg_toplevel、装饰/缩放/焦点全原生 | 桌面流 + 3 popout 并存,手机端无编码失败 |
| **M4** (1~2 周) | 剪贴板双向 + IME 文本桥 + 文件拖拽 → **首版功能齐** | 中文直打、跨端复制粘贴、拖拽传文件 |
| **M5** (1 周) | 启动器 Dock、打包 deb/AppImage/Flatpak、CI | 对齐 Windows 端功能面 |

延迟量化工具内建:帧头 `timestampUs` + `TYPE_PING/PONG` RTT + 解码/commit 分段打点,M1 起输出玻璃到玻璃报告,与 Web 端同机对比。

## 8. 风险与对策

| 风险 | 对策 |
| --- | --- |
| Android 并发编码器上限(桌面 + 3 popout = 4 路) | 客户端协商式上限;某路创建失败自动降级"桌面画布 + 提示" |
| GNOME fractional scaling 下 dmabuf format/modifier 协商 | SHM 兜底路径从 M1 第一天保留 |
| ffmpeg-sys-next 构建负担 | CI vendored 编译;发布包仅链 libavcodec/libavutil/libva |
| `clientPlatform="linux"` 被守护进程平台分支拒绝 | M0 连真机第一时间验证;如需放行仅改 `OpalCastCompositorBridge` 一处 |
| NVIDIA 无 VAAPI | 首版明确面向 Intel/AMD;NVDEC/Vulkan Video 后续版本 |
