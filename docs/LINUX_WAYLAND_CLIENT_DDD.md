# OpalDesk Linux 客户端 · DDD 领域模型文档（as-is）

版本 v1.0 · 2026-11-30 · 基于分支 `feat/linux-wayland-client`（HEAD `c4c45d7`）源码逆向梳理
配套文档：[LINUX_WAYLAND_CLIENT_DESIGN.md](LINUX_WAYLAND_CLIENT_DESIGN.md)（设计意图）· [LINUX_AGENT_TASK_SPLIT.md](LINUX_AGENT_TASK_SPLIT.md)（构建调度与契约 §3）

> **本文档性质**：as-is（对既有代码的领域建模描述，非 to-be 设计）。所有结论均给出 `文件:行号` 溯源锚点；架构变更时应同步更新（Golden Rule：代码改变架构的 PR 必须同 PR 改文档）。

---

## 目录

1. [领域愿景与子域划分](#1-领域愿景与子域划分)
2. [统一语言（Ubiquitous Language）](#2-统一语言)
3. [C4 架构图（L1 / L2 / L3）](#3-c4-架构图)
4. [限界上下文与上下文映射](#4-限界上下文与上下文映射)
5. [战术设计：各上下文领域模型](#5-战术设计)
6. [领域事件目录（全系统）](#6-领域事件目录)
7. [不变量总表](#7-不变量总表)
8. [架构决策记录（ADR）](#8-架构决策记录-adr)
9. [维护策略](#9-维护策略)

---

## 1. 领域愿景与子域划分

### 1.1 领域定义

**领域**：手机桌面 → Linux 桌面的低延迟镜像与反向交互（远程桌面串流的客户端侧）。

**核心价值主张**（来自设计文档 §2 的量化指标）：玻璃到玻璃延迟 < 100ms、vblank 锁相零撕裂、5% 丢包不卡顿、中文 IME 原生直打、双向剪贴板与文件拖拽。全部指标都由**会话编排层的策略**（而非任何单一技术组件）兑现，因此会话上下文是核心域。

### 1.2 子域划分

| 子域类型 | 子域 | 承载 crate | 判定理由 |
|---|---|---|---|
| **核心域** | 会话编排（Session Orchestration） | `opalcast-session` | 状态机、帧路由、解码自愈链、延迟统计、重连策略——低延迟体验的全部差异化策略都在这里（`crates/opalcast-session/src/lib.rs:1-62`） |
| **支撑域** | 呈现（Presentation） | `opal-wayland-shell` | 单槽最新帧、vblank 锁相、aspect-fit、dmabuf 协商——有定制策略但可复用模式（`shell.rs:4-7` 自述"决策逻辑在纯模块"） |
| 支撑域 | 输入映射（Input Mapping） | `opal-input` | XKB→Android keycode、坐标映射、IME 路由策略——移植自 macOS 参照实现，纯函数（`opal-input/src/lib.rs:1-31`） |
| 支撑域 | 桌面附加（Desk Extras） | `opal-deskextras` | 剪贴板同步策略、文件分片/重组状态机（`opal-deskextras/src/lib.rs:1-16`） |
| 支撑域 | 媒体解码（Media Decode） | `opal-video` / `opal-audio` | AnnexB→FFmpeg、AAC-LC→PCM——策略（自愈/零 jitter）在会话层，这里执行编解码 |
| **通用域** | 传输（Transport） | `opalcast-transport` | TLS/TOFU、UDP/FEC/punch——任何远现桌面场景可复用 |
| 通用域 | 协议编解码（Protocol Codec） | `opalcast-protocol` | OPD1/OPU1 字节级兼容层——无差异化价值但必须与三方逐字节一致 |
| — | 应用集成（Integration） | `src/`（bin `opaldesk-linux`） | 应用层 + 组合根 + 各基础设施的防腐桥接 |

### 1.3 领域故事（一次 `connect` 的领域叙事）

```
用户执行 connect → 应用层装配会话（SessionManager 分派 desktop/standalone 槽位）
→ 传输上下文建立 TLS(TOFU) 通道 → 会话状态机进入 AuthWait，发 HELLO
→ 设备回 AUTH_RESULT（含 UDP offer）→ 状态迁移 Active，启用 UDP punch
→ 设备下行 VIDEO_CONFIG/AUDIO_CONFIG → 会话层路由进 ConfigSlot → 解码线程重建管线
→ 视频帧经 cap-4 队列（awaiting-key 门控）→ FFmpeg 解码 → Dmabuf/Shm → 呈现层直附上屏
→ 用户输入经纯函数映射为 ControlCommand → 会话命令泵 → 控制通道上行
→ 剪贴板/文件/IME 事件经全局事件泵分派到各桥接线程
→ PING 判死 / 传输关闭 → 指数退避重连（≤5 次）→ RESIZE 重发 + IDR 自愈 → 或终态 Closed
```

---

## 2. 统一语言

团队词汇表（代码中实际使用的术语 → 含义 → 代码锚点）：

| 术语 | 含义 | 锚点 |
|---|---|---|
| **OPD1** | 18 字节大端帧容器协议（魔数 `OPD1`+type+flags+len+timestampUs） | `opalcast-protocol/src/frame.rs:21-30` |
| **OPU1** | UDP 媒体包容器（20B 头 + AES-GCM 密文分片） | `opalcast-transport/src/media.rs:45-53` |
| **WireFrame** | 线格式的内存表示（ty/flags/timestamp_us/payload） | `opal-contract/src/lib.rs:37-47` |
| **Session / 会话** | 一条到守护进程的串流连接及其全部状态（1 worker + 1 decode + 1 audio 线程） | `opalcast-session/src/spawn.rs:29-36` |
| **desktop / standalone_app** | 两种会话角色：整桌面镜像 vs 单应用弹出流 | `opalcast-session/src/config.rs:40-54` |
| **SessionRole / SessionState / Phase** | 请求角色 / 对外可观察状态 / worker 内部 select 相位（Backoff→AuthWait→Active） | `handle.rs:21-40`、`worker.rs:75-82` |
| **HELLO / AUTH_RESULT** | 握手载荷（客户端自述+串流请求 / 认证结果+UDP offer） | `opal-contract/src/lib.rs:137-210` |
| **Pairing / TOFU** | 首次使用信任：首连记录证书 SHA-256 指纹，复连不匹配即拒 | `opalcast-transport/src/trust.rs:17-135` |
| **UdpOffer / punch** | 设备下行的 UDP 媒体通道报价；客户端向其发包完成 NAT 打洞 | `opal-contract/src/lib.rs:201-210`、`transport.rs:1115-1238` |
| **FEC 世代（generation）** | 一帧的全部分片构成一代，齐数据片即解码，1000ms 无活动过期 | `media.rs:525-632` |
| **TCP fallback** | punch 超时 1500ms 或单帧超 64 数据片时回退 TCP 媒体路径 | `transport.rs:1072-1078`、`media.rs:237-239` |
| **DecodeSlot（cap-4 队列）** | 事件泵→解码线程的有界帧邮箱；Web 产量对齐的突发吸收器 | `opalcast-session/src/slots.rs:23-162` |
| **awaiting-key latch** | "丢弃=引用链断裂"锁存：任何丢帧/重置/解码错误后，增量帧在进入 FFmpeg 前被丢弃直到关键帧通过 | `slots.rs:43-47`、`decode.rs:9-14` |
| **IDR cooldown** | IDR 请求 1000ms 节流（Web `requestIdrThrottled` 对齐） | `decode.rs:32-33` |
| **LatestFrameSlot（单槽最新帧）** | 呈现端"永远只保留最新帧"策略（macOS 积压丢弃对齐） | `opal-wayland-shell/src/queue.rs:47-115` |
| **net_age_ms（相对趋势）** | 帧到达年龄的 EMA 归一化差值（两端口钟域不可比，绝对值无意义） | `opalcast-session/src/lib.rs:47-57` |
| **Logical space / buffer space** | 窗口逻辑（surface-local）坐标 vs 物理（buffer）像素——输入与 RESIZE 一律用逻辑空间 | `src/session_runner.rs:76-108` |
| **ClipboardPush / 回环抑制** | 双向剪贴板；FNV-1a 哈希 + 表单 tag 防止 A→B→A 无限循环 | `opal-deskextras/src/clipboard.rs:233-254` |
| **FileSender / FileReceiver** | 上传分片状态机 / 下载重组状态机（START→DATA*→END/ABORT） | `opal-deskextras/src/file_transfer.rs:267/641` |
| **SessionEnvelope** | 管理器给事件附加会话归属（session_id + app_package）的信封 | `opalcast-session/src/manager.rs:38-46` |
| **RESIZE_CONFIG → IDR 联动** | 每条 RESIZE_CONFIG 后必须立即请求 IDR（编码器按新尺寸重启需关键帧） | `worker.rs:386-400` |

---

## 3. C4 架构图

### 3.1 L1 系统上下文

```mermaid
graph TB
    User["👤 Linux 桌面用户"]
    Client["💻 opaldesk-linux<br/>OpalDesk Linux 客户端"]
    Phone["📱 OpalDesk 守护进程<br/>(Android, uid=2000)"]
    Compositor["🖥️ Wayland 合成器<br/>(wlroots / KDE / GNOME)"]
    Audio["🔊 PipeWire / ALSA"]
    Adb["🔧 adb (USB 模式, 可选)"]

    User -->|"键鼠/触摸/IME/拖拽"| Client
    Client -->|"镜像画面 + 音频"| User
    Client <-->|"OpalCast v1.3<br/>TLS(OPD1) + UDP(OPU1)"| Phone
    Client -->|"xdg-shell · linux-dmabuf-v1<br/>wlr-data-control · wl_data_device"| Compositor
    Client -->|"PCM16 (cpal)"| Audio
    Client -->|"adb forward → plain TCP"| Adb
```

### 3.2 L2 容器（crate 视图 = 部署单元）

```mermaid
graph TB
    subgraph App["应用层 bin: opaldesk-linux"]
        BIN["cli · frontend · session_runner<br/>input_bridge · clipboard_bridge<br/>transfer_bridge · config · latency"]
    end
    subgraph Core["核心域"]
        SESSION["opalcast-session<br/>状态机 · 帧路由 · 延迟统计"]
    end
    subgraph Supporting["支撑域"]
        SHELL["opal-wayland-shell<br/>窗口 · 单槽提交"]
        VIDEO["opal-video<br/>AnnexB→FFmpeg"]
        AUDIOC["opal-audio<br/>AAC→cpal"]
        INPUT["opal-input<br/>输入映射纯函数"]
        EXTRAS["opal-deskextras<br/>剪贴板 · 文件状态机"]
    end
    subgraph Generic["通用域"]
        TRANSPORT["opalcast-transport<br/>rustls TOFU + UDP/FEC"]
        PROTOCOL["opalcast-protocol<br/>OPD1/OPU1 编解码"]
    end
    CONTRACT["opal-contract<br/>发布语言 + 端口契约（冻结）"]

    BIN --> SESSION
    BIN --> SHELL
    BIN --> INPUT
    BIN --> EXTRAS
    SESSION --> TRANSPORT
    SESSION --> VIDEO
    SESSION --> AUDIOC
    SESSION -.-> PROTOCOL
    TRANSPORT --> PROTOCOL
    PROTOCOL --> CONTRACT
    TRANSPORT -.-> CONTRACT
    SESSION -.-> CONTRACT
    SHELL -.-> CONTRACT
    VIDEO -.-> CONTRACT
    AUDIOC -.-> CONTRACT
    INPUT -.-> CONTRACT
    EXTRAS -.-> CONTRACT
```

> 依赖方向单向无环（`LINUX_AGENT_TASK_SPLIT.md` §2）：`contract ← protocol ← transport`；`contract ← video/audio/shell/input/extras`；`session` 汇聚前四者；`bin` 依赖全部。

### 3.3 L3 组件 —— 会话上下文内部（核心）

```mermaid
graph TB
    subgraph MGR["SessionManager（多路复用器）"]
        DS["desktop 槽 ×1"]
        SS["standalone 槽 ×≤3 (按包名键)"]
        GE["全局事件流<br/>SessionEnvelope"]
    end
    subgraph SES["Session = 3 线程 (每会话)"]
        W["worker 线程<br/>select! 状态机<br/>Backoff→AuthWait→Active<br/>命令泵 · 事件泵 · PING 循环"]
        DEC["decode 线程<br/>awaiting-key 门控<br/>→ VideoDecoder → presenter"]
        AUD["audio 线程<br/>AAC 解码 → AudioSink<br/>连续错误降级"]
    end
    subgraph SLOTS["跨线程槽位（有界）"]
        Q1["DecodeSlot cap-4<br/>+ awaiting-key latch"]
        Q2["VideoConfigSlot<br/>(generation 信箱)"]
        Q3["AudioSlot cap-32<br/>丢旧保序"]
        Q4["AudioConfigSlot"]
        Q5["LatencyBook<br/>EMA 累加器"]
    end
    TR["FrameTransport 端口<br/>(transport 适配器实现)"]
    FE["前端 SessionHandle<br/>(命令发送 + 事件接收 ×1)"]

    W -->|"VIDEO_FRAME"| Q1 --> DEC
    W -->|"VIDEO_CONFIG"| Q2 --> DEC
    W -->|"AUDIO_FRAME"| Q3 --> AUD
    W -->|"AUDIO_CONFIG"| Q4 --> AUD
    W <--> Q5
    W <-->|"TransportEvent ↓ / send_control ↑"| TR
    FE -->|"ControlCommand"| W
    W -->|"SessionEvent"| FE
    W -->|"归件事件"| GE
    DEC -->|"DecodedFrame"| P["presenter 回调<br/>→ shell 窗口"]
```

### 3.4 L3 组件 —— 应用层 bin 内部

```mermaid
graph TB
    CLI["cli/commands<br/>connect · list-apps · latency-report"]
    SR["session_runner<br/>start_session + 全局事件泵"]
    FE["frontend<br/>Shell 事件泵 · RESIZE 合并(≥250ms)"]
    IB["input_bridge<br/>wl_seat→纯映射器→命令"]
    CB["clipboard_bridge<br/>wlr-data-control 双线程"]
    TB["transfer_bridge<br/>FileSender 泵 · 拖出 URI offer"]
    CFG["config<br/>client_id + per-host token<br/>(linux-client.json 原子写)"]
    MGR["SessionManager<OpalcastTransport>"]

    CLI --> SR
    CLI --> FE
    FE --> MGR
    SR --> MGR
    SR -->|"SessionEvent 分派"| CB
    SR -->|"FilePullChunk/FileAck"| TB
    SR -->|"token 持久化"| CFG
    IB -->|"SendMouse/Touch/Key/Text"| MGR
    CB -->|"ClipboardPush 命令"| MGR
    TB -->|"FileTransferChunk 命令"| MGR
```

---

## 4. 限界上下文与上下文映射

### 4.1 上下文清单

| # | 限界上下文 | crate | 语言核心 | 防线（#forbid 等） |
|---|---|---|---|---|
| 1 | **契约（共享内核/发布语言）** | `opal-contract` | WireFrame、数据模型、SessionEvent/ControlCommand、3 个端口 trait | `#![forbid(unsafe_code)]`、仅依赖 bytes+tokio::sync |
| 2 | **会话编排** | `opalcast-session` | Session/SessionManager/槽位/延迟 | `#![forbid(unsafe_code)]` |
| 3 | **协议编解码** | `opalcast-protocol` | OPD1 帧与全部载荷 | serde 模型私有，公开 API 只交换契约类型（`json_payloads.rs:8-10`） |
| 4 | **传输** | `opalcast-transport` | FrameTransport 实现、TOFU、OPU1/FEC | — |
| 5 | **视频解码** | `opal-video` | AnnexB 解析 + FFmpeg 适配 | FFI 隔离在 lib.rs，annexb.rs 纯函数 |
| 6 | **音频播放** | `opal-audio` | ASC 解析、重采样、cpal 适配 | 纯策略（asc/resample）与线程粘合（sink）分模块 |
| 7 | **呈现** | `opal-wayland-shell` | 窗口、单槽队列、pacing | 决策全在纯模块（queue/debounce/pacing/scaling/dmabuf/shm） |
| 8 | **输入映射** | `opal-input` | 路由策略、键码/坐标映射 | 无 Wayland 依赖、`#![forbid(unsafe_code)]` |
| 9 | **桌面附加** | `opal-deskextras` | 剪贴板策略、文件状态机 | `#![forbid(unsafe_code)]`、仅依赖 contract |
| 10 | **应用集成** | `src/` bin | CLI、事件泵、桥接 | `#![forbid(unsafe_code)]` |

### 4.2 上下文映射图（Context Map）

```mermaid
graph LR
    DAEMON["Android 守护进程<br/>(外部系统, 另一部署单元)"]
    MAC["macOS / Web 客户端<br/>(跨平台参照实现)"]
    PROTOCOL["协议编解码上下文"]
    CONTRACT["契约上下文<br/>(发布语言)"]
    SESSION["会话编排上下文<br/>(核心域)"]
    TRANSPORT["传输上下文"]
    MEDIA["媒体解码上下文<br/>(video+audio)"]
    SHELL["呈现上下文"]
    INPUT["输入映射上下文"]
    EXTRAS["桌面附加上下文"]
    BIN["应用集成上下文"]

    DAEMON <-->|"合作伙伴<br/>发布语言 = OpalCast v1.3<br/>(协议零扩展)"| PROTOCOL
    MAC -.->|"同源领域规则<br/>(行为参照)"| SESSION
    PROTOCOL -->|"一致主义者<br/>(直接复用契约类型)"| CONTRACT
    TRANSPORT -->|"实现端口<br/>FrameTransport"| CONTRACT
    SESSION -->|"顾客-供应商<br/>(消费端口+协议)"| TRANSPORT
    SESSION -->|"顾客-供应商"| MEDIA
    SESSION -->|"开放主机服务<br/>SessionEvent/ControlCommand"| BIN
    BIN -->|"防腐层桥接<br/>(wl_* → 纯函数)"| INPUT
    BIN -->|"防腐层桥接<br/>(wlr-data-control → 策略)"| EXTRAS
    BIN -->|"端口适配<br/>presenter = WindowHandle::present"| SHELL
    INPUT --> CONTRACT
    EXTRAS --> CONTRACT
    SHELL --> CONTRACT
    MEDIA --> CONTRACT
    SESSION --> CONTRACT
```

### 4.3 关系模式说明

| 关系 | DDD 模式 | 说明 |
|---|---|---|
| 守护进程 ↔ 协议上下文 | **Published Language + Partnership**（跨组织） | OpalCast v1.3 是平台无关发布语言；金样本跨语言对拍测试保证永不错位（设计文档 §5.1）。协议零扩展是硬约束 |
| 契约 ↔ 其余所有上下文 | **Shared Kernel + Open Host Service** | 冻结契约（§1.4 契约冻结规则）：Wave 0 后任何修改由调度者执行并广播受影响方 |
| 协议 → 契约 | **Conformist** | "contract 结构体直接复用，不得另立模型"（任务书 §5.1） |
| 会话 → 传输/视频/音频 | **Customer–Supplier（端口驱动）** | 会话定义需求（contract 端口），三个 crate 作为供应商实现适配器；测试注入内存 mock |
| 会话 → 应用层 | **Open Host Service** | SessionEvent/ControlCommand 双通道 + SessionEnvelope 归件，是会话上下文对外唯一协议 |
| 应用层 → Wayland/wlr/wl_data | **Anticorruption Layer（防腐层）** | `input_bridge`/`clipboard_bridge`/`transfer_bridge` 把外部协议事件翻译成纯领域策略调用；线格式细节不上漏 |
| macOS/Web 参照 → 各上下文 | **同源领域规则（行为参照）** | awaiting-key latch（Web `video_decoder.js`）、单槽最新帧（macOS 积压丢弃）、ASC 解析（macOS）、RS FEC（Java 逐字节移植）——领域规则有跨平台单一事实源 |

### 4.4 端口与适配器映射表（六边形视图）

| 端口（契约定义） | 适配器（实现） | 测试替身 | 驱动方向 |
|---|---|---|---|
| `FrameTransport`（`opal-contract/src/lib.rs:667-680`） | `OpalcastTransport`（rustls+UDP 三线程） | 内存 mock transport（session 测试） | 会话层驱动（被驱动端口） |
| `TransportConnector`（session 内部端口） | `OpalcastConnector` | mock connector | 会话层 |
| `VideoDecoder`（`lib.rs:772-786`） | `OpalVideoDecoder`（VAAPI 探测→软解兜底） | decoder_integration 测试 / mock | decode 线程 |
| `AudioSink`（`lib.rs:801-812`） | `CpalAudioSink`（PipeWire/ALSA） | 无声卡环境 skip | audio 线程 |
| `PresenterFn` | `WindowHandle::present` 闭包（frontend.rs:86-96） | headless no-op presenter（commands.rs:20-26） | decode 线程 → shell |
| `DecoderFactory` / `AudioSinkFactory` / `NowUs` | 默认工厂 / 注入时钟 | 测试确定性时钟 | 依赖注入缝 |
| `zwp_text_input_v3` / `wl_seat`（外部） | `input_bridge` → `opal-input` 纯函数 | `tests/input_probe.rs` | 驱动端口（UI → 领域） |
| `wlr-data-control`（外部） | `clipboard_bridge` → `ClipboardSync` 策略 | 表驱动单测 | 双向 |
| `wl_data_device`（外部） | `transfer_bridge` → `FileSender`/`FileReceiver` | no_bomb_allocations 测试 | 双向 |

---

## 5. 战术设计

### 5.1 会话编排上下文（核心域）

#### 聚合：Session（会话）

- **根**：会话状态机本体（worker 线程私有，外部只见 `SessionHandle{id, role}` 句柄，`handle.rs:100-106`）
- **标识**：进程内单调 `session_id`（`lib.rs:106-110`）
- **实体**：连接尝试（failures 计数）、在途 PING（`outstanding_ping`）、传输连接（每次重连新建）
- **值对象**：`SessionParams`（HELLO 请求+身份，`config.rs:118-216`）、`SessionTuning`（12 个策略旋钮，`config.rs:263-322`）、`SessionRole`、`SessionState`、`LatencyReport`
- **领域事件**：`SessionEvent` 全部 16 种（见 §6）
- **命令**：`ControlCommand` 全部 14 种（见 §6）

**对外可观察状态机**（`handle.rs:21-40` + `worker.rs:320-673`）：

```mermaid
stateDiagram-v2
    [*] --> Connecting: spawn_session
    Connecting --> PairingRequired: AUTH 静默超过 5s<br/>(提示, 连接保持)
    PairingRequired --> Active: AUTH ok
    Connecting --> Active: AUTH ok (90s 内)
    Connecting --> Reconnecting: 连接失败/超时
    PairingRequired --> Reconnecting: AUTH 90s 超时
    Active --> Reconnecting: PING 连续 3 次无 PONG<br/>/ 传输关闭 / 发送失败
    Reconnecting --> Connecting: 指数退避到期<br/>(base 1s·2^n, cap 16s, ≤5 次)
    Reconnecting --> Closed: 重连预算耗尽
    Connecting --> Closed: 配对被拒 (AUTH ok=false)
    Active --> Closed: 客户端 Disconnect / 命令通道关闭
    Closed --> [*]
```

**worker 内部相位**（`worker.rs:75-82`）：`Backoff`（睡眠→重连）→ `AuthWait`（HELLO 已发，等 AUTH_RESULT）→ `Active`（流媒体中）。AuthWait 期间仅 AUTH_RESULT 帧参与判定，其余帧忽略（`classify_auth_frame`，`worker.rs:804-819`）。

**关键领域行为（核心域差异化策略）**：

| 行为 | 规则 | 锚点 |
|---|---|---|
| RESIZE→IDR 联动 | 每条 `ResizeConfig` 发出后立即补发 `RequestIdr` | `worker.rs:383-400` |
| 断线自愈 IDR | 重连成功、UDP 打洞激活后都主动请求 IDR（新连接=引用链重启） | `worker.rs:613-636`、`448-462` |
| VIDEO_CONFIG 去重 | 守护进程周期性重发相同配置；解码器重置会断引用链且 IDR 仅在流首出现，故**仅配置真变化才重置** | `worker.rs:684-704` |
| PING 判死 | 2s 周期，先武装计时器再发探测；连续 3 次无 PONG 判死；陈旧 PONG（miss 计满后才到）忽略 | `worker.rs:536-575`、`739-750` |
| 指数退避 | `base·2^failures` 封顶 16s，`max_reconnects=5`；AUTH 成功即清零 failures | `worker.rs:98-105`、`588` |
| 死亡排水 | 连接死亡后限 100ms/64 事件重放通道尾部，只转发 `UdpActive`（前端不能丢失最后一次 UDP 状态翻转） | `worker.rs:107-152` |
| 命令丢弃语义 | 未连接时命令丢弃并告警（前端在下次 shell resize 时会重发 RESIZE）；`Disconnect` 不产生线上帧 | `worker.rs:211-252` |
| token 轮换 | AUTH 成功即更新共享 token（可能被轮换），事件在状态迁移**之后**发出（保证观察者顺序一致） | `worker.rs:586-621`、`808-813` |
| 音频降级 | 连续 30 次 AAC 解码错误或 sink 写失败 → 音频禁用（flush+释放），直到下一条 AUDIO_CONFIG 重建管线 | `audio.rs:71-118` |
| 延迟口径 | rtt=本地时钟 PONG 往返；net_age=到达偏移的 EMA(α=1/64) 相对趋势；fps EMA(α=0.2) | `slots.rs:277-374`、`lib.rs:47-57` |

#### 聚合：SessionManager（会话注册表，`manager.rs`）

- **不变量**：desktop 单槽（新 desktop 会话替换旧的）；standalone 按包名键、同包重连永远替换（即使满容量）；异包新会话超 `MAX_STANDALONE_SESSIONS=3` → `SessionError::CapacityExceeded`（报错降级，由调用方决定先关谁）
- **角色**：聚合集合 + 全局事件流（`SessionEnvelope` 归件）的单消费者分发器

#### 内部聚合：DecodeSlot（解码槽，`slots.rs:38-162`）

Web 产量对齐的突发吸收器（三件套之一）：

- 容量 4（`DECODE_SLOT_CAPACITY`），总吸收力 5 帧（1 解码中 + 4 排队），覆盖守护进程实测最差拖动突发（4 同瞬间帧）
- **关键帧永不因满被丢弃**：关键帧入队时清场（驱逐全部排队增量帧——关键帧重启引用链，旧增量已无价值）；容量仍超则驱逐最旧
- **丢弃 ⇒ 锁存**：任何丢弃/清空都置 `awaiting_key`；仅解码线程放行关键帧时清除
- 清空（reset/flush）语义等同丢弃（Web `reset()` 无条件置位）

#### 内部策略：解码线程自愈链（`decode.rs`）

三件套（cap-4 队列 + awaiting-key latch + 1000ms IDR cooldown，对应提交 `12eb721`）：

```mermaid
graph LR
    A["丢帧/重置/解码错误"] -->|"latch"| B["awaiting_key = true"]
    B -->|"增量帧"| C["进入 FFmpeg 前丢弃<br/>(FFmpeg 对帧号缺口静默渲染花屏)"]
    B -->|"节流 1000ms"| D["RequestIdr"]
    E["关键帧到达"] -->|"放行"| F["flush DPB → 解码 → 解除 latch"]
    G["新 VIDEO_CONFIG"] -->|"eager, 不受 latch 门控"| H["flush + configure<br/>+ 立即 IDR"]
```

### 5.2 协议编解码上下文（通用域，防腐层角色）

- **聚合根：无**（无状态编解码器集合）；**值对象**：`WireFrame`、`FrameDecoder`（增量喂包，容忍任意分片/粘包，`frame.rs:79-171`）
- 语义：把守护进程的"外部方言"（camelCase JSON、多版本缺省字段、1B 前导+JSON 的 AUTH、14B 二进制 RESIZE）翻译为契约类型；serde 模型私有化防泄漏（`json_payloads.rs:8-10`）
- 领域规则即翻译规则目录：HELLO 缺省镜像 daemon（1920×1080@240dpi/60fps/12000kbps）、`protocolVersion` 必须恰为 1、AUTH `ok = 前导字节 && json.ok`、未知帧类型默认跳过（前向兼容）、16MiB 上限、解码器先复位后报错（镜像 macOS）
- 交叉验证：daemon Java 编码器 golden bytes ↔ Rust roundtrip 对拍（`tests/wire_vectors.rs`、`golden_interop` 思路同源）

### 5.3 传输上下文（通用域，基础设施）

**隐式状态机一：连接生命周期**（`transport.rs:7-23`）：`连接中(DNS→TCP→TLS/Plain) → Connected(读/写/UDP 三线程) → Closed`。关闭幂等（swap 保证 Shutdown 与 `Closed` 事件至多一次）；三线程任一异常 → `Closed(reason)`。

**隐式状态机二：UDP 两阶段任务**（`transport.rs:1115-1238`）：

```mermaid
stateDiagram-v2
    [*] --> Punching: enable_udp(UdpOffer)
    Punching --> Relaying: 收到合法 punch 应答<br/>(session 匹配 + type 0x7F)
    Punching --> TcpFallback: 1500ms 超时 / DNS 失败
    Relaying --> Relaying: 1s punch keepalive 保 NAT<br/>跟随 peer 地址漂移
    TcpFallback --> [*]: tcp_fallbacks+1 · UdpActive(false)
    Relaying --> [*]: 连接关闭
```

**隐式状态机三：FEC 世代**（`media.rs:454-632`）：`pending`（数据片未齐）→ `complete`（≥data_shards 即解码+retire）或 `expired`（1000ms 无活动 → fec_failed+1）；retired 迟到/重复分片永不复活序列号；pending 上限 512 代（过载保护）、retired 表上限 1024。

**安全策略对象：TOFU 信任库**（`trust.rs`）：`TrustDecision { FirstUseRecorded, Trusted }`（近乎 Specification 模式）；不匹配 → 拒绝并附双方指纹；按 host 键与端口无关；host 消毒防路径穿越；临时文件+原子 rename 防半写；plain USB 模式完全跳过。

### 5.4 视频解码上下文（支撑域）

- **适配器**：`OpalVideoDecoder`（`lib.rs:141`），构造期一次性探测：`/dev/dri` 存在 **且** VAAPI `av_hwdevice` 创建成功 → 硬解；否则静默软解
- **值对象**：`DecodedFrame::{Dmabuf, Shm}`、`NalRange`、`ParameterSets`（annexb 纯函数：3/4B 起始码、关键帧=H264 IDR(5)/HEVC 19/20/21、完整性=SPS+PPS（HEVC 加 VPS））
- **规则**：`has_b_frames=0` 不追 PTS；`error_concealment=0` 坏帧冻结而非黑屏（返回 `Ok(None)` 保持最后好帧等 IDR）；一次 drain 多帧只留最新；`plane1_offset` 必须取自 DRM prime 描述符禁止 height 推算（1080→1088 对齐陷阱）；in-flight dmabuf 环（≤4）防 VA pool 复用写坏 fd
- 策略归属说明：**IDR 节流与重置时机属会话上下文**，本上下文只执行"configure→decode→flush"

### 5.5 音频上下文（支撑域）

- **值对象**：`AscInfo`（ASC ≥2B、freq index 13-15 拒绝、channelConfig 7→8、非 AOT=2 → Config 错误）
- **规则**：零 jitter buffer——`write_pcm16` 队列满即阻塞写者（容量 2048 设备帧 ≈42ms@48k）；underrun 补零不阻塞；设备错误唤醒阻塞写者；声道/速率协商评分制（I16>F32、同声道优先）；线性重采样；音频恒 1 parity（传输侧）

### 5.6 呈现上下文（支撑域）

- **聚合**：`Shell` → 窗口集合；`WindowHandle`（presenter API：`present(DecodedFrame) -> FrameReceipt`）
- **内部策略（纯模块，可脱离 Wayland 测试）**：
  - `LatestFrameSlot`：单槽最新帧，未呈现旧帧被替换计 `Superseded`；`FrameQueueStats` 可观测积压丢弃
  - `ResizeDebouncer`：deadline 锚定同尺寸**首次**到达；同尺寸重复不重置、变尺寸重置；`(0,0)` 提案拒绝
  - `FramePacer`：`should_commit = elapsed + 0.5 ≥ 1000/max_fps`；tick 历史 16 帧估刷新率
  - `commit_scaling`/`VideoFitPlan`：aspect-fit 信箱式适配；零尺寸流回退填满；**渲染与 `opal_input` 命中检测共用同一数学**
  - `attach_plan`：dmabuf 修改符协商；MOD_INVALID 规则；错误每窗口每类一次性上报 latch
- 呈现节奏：`wl_surface.frame` callback（vblank 锁相）驱动三选一提交：`Geometry / Repaint / Empty`

### 5.7 输入映射上下文（支撑域）

- **聚合**：`KeyboardRouter`（会话内有状态：修饰键表 + preedit 锁存 + 下行路由记忆）、`TouchTracker`（多指跟踪）
- **领域服务（纯函数）**：`classify`（路由决策）、`key_meta_state`（metaState 合成）、`evdev_to_android`（键码表）、`map_to_stream`/`aspect_fit_rect`（坐标映射）、`should_commit_via_input_text` 等
- **路由决策表**（`route.rs:82-132`，顺序敏感）：

| 优先级 | 输入条件 | 决策 |
|:---:|---|---|
| 1 | 修饰键/锁定键转换 | `Key`（硬件路径；可配置关闭） |
| 2 | preedit 活跃（IME 组词中） | 一律 `Suppress`（含 release 配对） |
| 3 | Ctrl/Alt/Meta 组合 | `SendKey`；唯一例外 AltGr 产出的非 ASCII 字符走文本 |
| 4 | 无组合键的可打印字符（含 Shift/AltGr 产出） | `SendText(COMMIT_PASTE)` |
| 5 | 无映射又无字符 | `Skip` |
| 6 | 文本路由的 release 半段 | 丢弃（`down_route_was_text` 记忆） |

- **metaState 合成**：瞬态修饰键同置通用 `*_ON` 与侧别位；lock 仅 key-down 翻转；Meta→Ctrl 提升仅当（提升开关开 ∧ Meta 按住 ∧ Ctrl 未按 ∧ 键属标准快捷键集）
- **坐标映射**：aspect-fit 居中；letterbox 条内 clamp 到最近流边；右下角映射 `stream-1` 而非 `stream`（严格/宽松双模式）
- **自动重复**：连续 Down 无 Up 计入 `repeat_count`；文本路径每次重复重发 commit

### 5.8 桌面附加上下文（支撑域）

#### 聚合：FileSender（上传，`file_transfer.rs:267`）

- **标识**：`transfer_id`（进程级单调分配器从 1 起）
- **值对象**：`SenderConfig`（分片 512KiB 默认 / 8MiB 上限、ACK 超时 15s、窗口默认无限——daemon 只 ACK END/失败；stop-and-wait 用 `in_flight:1` 显式开启）、`TransferProgress`
- **状态机**：

```mermaid
stateDiagram-v2
    [*] --> StartSent: open + poll_chunk<br/>(首 chunk 必为 START)
    StartSent --> Streaming: 窗口未满, 连发 DATA
    Streaming --> EndEmitted: payload 读尽
    EndEmitted --> Completed: END 的 ACK status=0
    Streaming --> Failed: 15s 滑动看门狗超时<br/>/ 本地读失败 / cancel
    EndEmitted --> Failed: ACK status!=0 不发 ABORT<br/>/ 超时 / cancel
    Failed --> [*]: ABORT 上行 (首因胜出)
    Completed --> [*]
```

- **不变量**：END 发出后 poll 一律 `WaitAck` 禁止 END 重发循环（曾致无界累积 OOM，:421-428）；无 outstanding 的 OK 视为陈旧重复忽略（防幻影窗口）；status!=0 时不发 ABORT（设备已知失败）

#### 聚合：FileReceiver（下载/拖出，`file_transfer.rs:641`）

- **实体**：`ActiveReceive`（按 tid，`.part` 临时文件 + 预留最终名）
- **状态机**（每传输）：`START`（建 `.part`+查容量+预留名）→ `DATA` 追加（受 4GiB 上限与声明尺寸双约束）→ `END`（fsync+rename 原子落盘）；任何违规 → 删临时文件 + `Rejected{abort}` 上行 ABORT；远端 ABORT/本地 abort → 清理+释放预留名
- **规则**：隐式开启（未知 id 的 DATA/END 带非空名可自动 START——拉流可能不发 START）；重复 START 替换前次；并发 ≤4；文件名安全化（只留最后路径成分、`../` 穿越免疫、控制字符删除、255B 按 UTF-8 边界截断、空退化 `file`）；路径冲突插 ` (N)`≤9999；**防空爆**：对端数字从不直接驱动分配

#### 聚合：ClipboardSync（剪贴板，`clipboard.rs:104`）

- 有界状态（非显式状态机）：`seq`（上行单调）、`last_remote_hash/last_uplink_hash`（FNV-1a+表单 tag 回环抑制）、`last_remote_seq`（对端最高序号，且会抬高本地上行计数器）、`last_remote_content`（重连重放）
- 决策出口：`WriteLocal / SuppressLoop / Empty / InvalidImage`（下行）；`Push / SuppressLoop / Empty`（上行）
- PNG 规则：magic 头校验 + ≤8MiB；非法图像有文本回退纯文本，无文本拒绝

### 5.9 应用集成上下文（bin）

- **应用服务**：`run_connect`（交互全功能）、`run_list_apps`（headless：首个 Connected 发 ListApps，等 AppList）、`run_latency_report`（headless 采样分位数）——三者共用 `start_session` + `spawn_event_loop`
- **事件泵**（`session_runner.rs:263-492`）：消费 `SessionEnvelope` 流——token 持久化、每次(重)连接重发 RESIZE_CONFIG（用最新窗口尺寸，fps×100）、窗口标题随 DeviceState 更新、剪贴板/文件/IME/延迟分派到各桥
- **RESIZE 合并**（`frontend.rs:240-297`）：交互拖动每 configure 一次 Resized，合流为 ≥250ms 一条 RESIZE_CONFIG；逻辑空间换算 `physical/scale`（0/NaN 回退 1.0，floor 1px）——曾经物理尺寸直喂导致点击缩小 2/3（回归测试 `session_runner.rs:530-549`）
- **持久化聚合**：`ClientConfig`（`client_id` 一次生成永不改——daemon 信任库以它为键；per-host token 表；损坏即重建）+ TOFU 信任库（传输上下文所有，文件按 host 消毒命名）
- **读模型**：`LatencyCollector`（分位数聚合）、`TransportStats`、`FrameQueueStats`

---

## 6. 领域事件目录

### 6.1 会话事件（SessionEvent——会话上下文 → 应用层的开放主机服务）

| 事件 | 载荷 | 触发者 | 消费行为 |
|---|---|---|---|
| `Connected(AuthInfo)` | 认证结果+设备名 | worker（状态迁移后） | 持久化轮换 token；重发 RESIZE_CONFIG + `send_on_connected` 命令 |
| `Disconnected(reason)` | 终态原因 | worker 终局 | 最后一个会话终止 → 置退出标志 |
| `PairingRequired{message}` | 提示文案 | AUTH 静默 5s / AUTH 拒绝 | stderr 提示用户去手机批准 |
| `DeviceStateChanged(Box<DeviceStateInfo>)` | 设备快照 | 下行 JSON 帧解码 | 更新窗口标题（设备名+电量） |
| `VideoConfigChanged(VideoStreamConfig)` | 视频流配置 | 下行（去重后） | 更新 stream_size；解码线程经 ConfigSlot 重建 |
| `AudioConfigChanged(AudioStreamConfig)` | 音频流配置 | 下行 | audio 线程经 ConfigSlot 重建管线 |
| `VideoFrame(WireFrame)` | 原始 AnnexB | `forward_raw_video` 开关（默认关） | 调试用 |
| `AudioFrame(Vec<u8>)` | 原始 AAC | `forward_raw_audio` 开关（默认关） | 调试用 |
| `ImeRequest{show, input_type}` | IME 可见性请求 | 下行 JSON | input_bridge 开关 text-input-v3 |
| `AppList(Vec<AppEntry>)` | 启动器目录 | 下行 JSON | list-apps 通道 / 未来 Dock |
| `ClipboardPush(ClipboardPayload)` | 设备剪贴板 | 下行二进制 | remote-push 写入线程 |
| `FilePullChunk(FileChunk)` | 拉取分片 | 下行二进制 | FileReceiver 状态机 → 落盘 → file:// URI offer |
| `FileAck{transfer_id, status}` | 上传确认 | 下行二进制 | FileSender::on_ack → 驱动 poll_chunk |
| `Latency(LatencyReport)` | 五元延迟指标 | PING 循环每 tick | 日志 / latency-report 收集 |
| `UdpActive(bool)` | UDP 通道状态 | punch 成功/回退/重连复位 | 日志（状态以本事件为准） |
| `SessionRole(String)` | 设备确认的角色 | AUTH 后 | 日志 |

### 6.2 传输事件（TransportEvent——传输上下文 → 会话上下文）

| 事件 | 发布者 | 消费者 |
|---|---|---|
| `Frame(WireFrame)` | TcpReader（TCP 路径）/ UdpTask（UDP 重组路径）；同通道内保序 | 会话事件泵 |
| `UdpActive(bool)` | UdpTask（punch 成功 / 回退） | 会话 → 转发 + 激活时请求 IDR |
| `Closed(String)` | 三个线程任一（swap 保证至多一次） | 会话 → 死亡排水 → 重连链 |

### 6.3 命令目录（ControlCommand——应用层 → 会话上下文）

| 命令 | 线上帧 | 语义要点 |
|---|---|---|
| `ResizeConfig{...}` | RESIZE_CONFIG（14B 二进制，fps×100） | worker 自动补发 RequestIdr；未连接时丢弃（重连时重发兜底） |
| `RequestIdr` | REQUEST_IDR | 解码自愈/UDP 切换/新连接的联动命令 |
| `Ping` | PING（8B，id=时间戳） | PING 循环专用；RTT 本地时钟口径 |
| `Disconnect` | **无线上帧** | worker 拆除传输进入终态 |
| `SetAudioEnabled(bool)` | — | 音频开关 |
| `SendMouse/SendTouch/SendKey` | INPUT_*（二进制） | 触摸 ≤16 指针；输入调试模式记录发送摘要 |
| `SendText{text, mode}` | INPUT_TEXT（9B 头+文本） | COMMIT_PASTE 直写焦点窗口 / SET_CLIPBOARD_ONLY；恒 seq=0 |
| `ClipboardPush(payload)` | INPUT_TEXT(SET_CLIPBOARD_ONLY) 搭载 | 剪贴板推送复用文本通道 |
| `FileTransferChunk(chunk)` | FILE_TRANSFER_CHUNK | START/DATA/END/ABORT 相位标志 |
| `FileOpRequest(req)` | FILE_OP_REQUEST（JSON，0x33） | 设备侧文件操作（v1.1 契约回填） |
| `ListApps` | LIST_APPS | 目录请求 |
| `WindowAction(cmd)` | WINDOW_ACTION（JSON） | standalone 窗口管理 |

---

## 7. 不变量总表

> 完整性从高价值规则出发；行号为 as-is 锚点。按上下文分组。

**契约层**
| # | 不变量 | 锚点 |
|---|---|---|
| C1 | OPD1 载荷 ≤16MiB（恰好 16MiB 合法，daemon 用 `>` 比较） | `protocol/src/frame.rs:27-30` |
| C2 | `protocolVersion` 必须恰为 1 | `json_payloads.rs:228-233` |
| C3 | `MAX_STANDALONE_SESSIONS=3`、`DEFAULT_CAST_PORT=19878` | `contract/src/lib.rs:819-824` |

**协议层**
| # | 不变量 | 锚点 |
|---|---|---|
| P1 | 帧解码错误前先复位解码器（镜像 macOS，防止错误后流错位） | `frame.rs:69-72` |
| P2 | 未知帧类型默认跳过（前向兼容），可切严格模式 | `frame.rs:74-77` |
| P3 | AUTH ok = 前导字节 && json.ok；UDP offer 仅当 udpMediaPort>0 | `json_payloads.rs:330-340` |
| P4 | RESIZE_CONFIG 是 14B 二进制非 JSON，fps 语义 = fps×100 | `binary_payloads.rs:184-192` |
| P5 | 触摸 ≤16 指针；剪贴板 PNG ≤8MiB；SendText 恒 seq=0 | `binary_payloads.rs:20-36` |
| P6 | Disconnect 无线上帧；ClipboardPush 搭载 INPUT_TEXT(SET_CLIPBOARD_ONLY) | `control.rs:96,122-133` |

**传输层**
| # | 不变量 | 锚点 |
|---|---|---|
| T1 | GCM IV 12B = `[sessionId u32][frameSeq u32][mediaType u8][0,0,0]`；密钥恰 16B | `media.rs:138-145,664-700` |
| T2 | 分片 ≤1180B；数据片 ≤64 否则必须回退 TCP；GF(2⁸) 本原多项式 0x11D、总分片 ≤255 | `media.rs:61-63`、`fec.rs:14-20` |
| T3 | parity：音频恒 1；视频 `ceil(data·pct/100)` 夹在 [1,16]；pct=0 → 0 | `media.rs:178-194` |
| T4 | punch 超时 1500ms 回退 TCP；keepalive 1s；世代过期 1000ms | `media.rs:63-69`、`transport.rs:58-63` |
| T5 | UDP socket 必须在 HELLO 前绑定（HELLO 广播端口） | `transport.rs:9-11` |
| T6 | TOFU：无记录→记录放行；匹配→放行；不匹配→拒绝（附双方指纹）；host 消毒 `[A-Za-z0-9._-]`；plain 模式跳过 | `trust.rs:61-135` |
| T7 | rustls `read_tls` 每次 ≤4096B 必须循环排水；出站缓冲 64KiB 上限配合循环写（支持 512KiB 文件块） | `transport.rs:525-540,1003-1048` |

**会话层**（核心域不变量）
| # | 不变量 | 锚点 |
|---|---|---|
| S1 | desktop 单槽替换；standalone 同包替换（满容量也允许）；异包超 3 拒绝 | `manager.rs:105-172` |
| S2 | standalone 会话必须非空包名（与 daemon HELLO 校验同源） | `config.rs:175-184` |
| S3 | DecodeSlot cap-4：关键帧永不丢弃（驱逐增量代替）；丢弃⇒锁存；锁存仅由关键帧放行解除 | `slots.rs:72-162` |
| S4 | IDR 请求 1000ms cooldown（防丢失风暴下的 IDR 洪泛） | `decode.rs:32-33,171-187` |
| S5 | VIDEO_CONFIG 未变化不重置解码器（防止全 P 帧无引用黑屏） | `worker.rs:684-704` |
| S6 | RESIZE_CONFIG 后必须紧跟 RequestIdr | `worker.rs:386-400` |
| S7 | PING 2s 周期、3 连失判死、陈旧 PONG 忽略、先武装计时器后发送 | `worker.rs:536-575` |
| S8 | 重连 ≤5 次、指数退避 1s·2ⁿ 封顶 16s、AUTH 成功清零计数 | `worker.rs:98-105,588` |
| S9 | 音频队列 cap-32 丢旧保序；连续 30 错误降级至下一 AUDIO_CONFIG | `slots.rs:164-229`、`audio.rs:97-118` |
| S10 | net_age_ms 是 EMA(1/64) 归一化相对趋势（跨时钟域绝对值无意义） | `session/src/lib.rs:47-57` |
| S11 | 每会话 3 线程（worker/decode/audio），worker 用 current-thread runtime（非 tokio::spawn） | `spawn.rs:40-120`、`worker.rs:14-16` |

**呈现/解码层**
| # | 不变量 | 锚点 |
|---|---|---|
| R1 | 单槽最新帧：未呈现旧帧被替换并计数（macOS 积压丢弃对齐） | `shell/src/queue.rs:47-115` |
| R2 | 一次 decode drain 多帧只留最新 | `video/src/lib.rs:396-421` |
| R3 | error_concealment=0：坏帧冻结保持最后好帧，不黑屏 | `video/src/lib.rs:304-313,428-441` |
| R4 | plane1_offset 取自 DRM prime 描述符，禁止 stride·height 推算 | `shell/src/dmabuf.rs:128-131` |
| R5 | in-flight dmabuf 环 ≤4（防 VA pool 复用写坏已导出 fd） | `video/src/lib.rs:80,552-578` |
| R6 | resize 防抖 deadline 锚定同尺寸首达；`(0,0)` 提案拒绝 | `shell/src/debounce.rs:11-68` |
| R7 | 渲染 fit 与输入命中检测共用同一 aspect-fit 数学 | `shell/src/scaling.rs:44-98` |

**输入层**
| # | 不变量 | 锚点 |
|---|---|---|
| I1 | preedit 活跃时一切硬件键 Suppress（含 release 配对） | `input/src/route.rs:98-100` |
| I2 | Ctrl/Alt/Meta 组合走 INPUT_KEY，AltGr 非 ASCII 例外走文本 | `route.rs:114-141` |
| I3 | 文本路由的 release 半段丢弃 | `route.rs:106-111` |
| I4 | 坐标 clamp：条内映射到最近流边；右下角 → stream-1 | `input/src/coords.rs:96-114` |
| I5 | Meta→Ctrl 提升三条件（Ctrl 未按 ∧ Meta 按住 ∧ 标准快捷键集） | `meta.rs:218-236` |

**附加功能层**
| # | 不变量 | 锚点 |
|---|---|---|
| X1 | DATA 片默认 512KiB、硬上限 8MiB（编码后必低于 16MiB 帧上限） | `extras/src/file_transfer.rs:38-42` |
| X2 | END 发出后禁止重发（防空爆——曾致 89GB 泄漏事故） | `file_transfer.rs:421-428` |
| X3 | 首因胜出（first failure wins）；已完成的 cancel 返回 None | `file_transfer.rs:520-540` |
| X4 | 接收端对端数字从不驱动分配；累计写入受 4GiB 上限；原子落盘 `.part`+fsync+rename | `file_transfer.rs:635-639,793-918` |
| X5 | 文件名安全化：路径穿越免疫、控制字符删除、255B UTF-8 边界截断、冲突插 (N)≤9999 | `file_transfer.rs:103-167` |
| X6 | 剪贴板回环抑制：FNV-1a+表单 tag 命中 remote/uplink hash 即抑制；seq 单调且对端序号抬高本地计数 | `clipboard.rs:132-254` |

**应用层**
| # | 不变量 | 锚点 |
|---|---|---|
| A1 | RESIZE_CONFIG 合并 ≥250ms；一律逻辑空间（物理直喂曾致点击缩 2/3 的真机 bug） | `frontend.rs:240-297`、`session_runner.rs:92-108` |
| A2 | 每次(重)连接重发 RESIZE_CONFIG（命令未连接时被丢弃的兜底） | `session_runner.rs:280-321` |
| A3 | client_id 一次生成永不改（daemon 信任库以它为键）；配置损坏即重建（信任态不存于此文件） | `src/config.rs:9-10,63-80` |
| A4 | 全部诊断走 `OPALDESK_LINUX_<TAG>:` stderr 前缀（与 daemon `OPALDESK_*` 风格对齐，支持 journalctl 联检） | `src/lib.rs:47-52` |

---

## 8. 架构决策记录 (ADR)

### ADR 索引

| ADR# | 标题 | 状态 | 日期 | 备注 |
|:---:|---|:---:|:---:|---|
| 001 | 冻结契约 crate 作为全 workspace 发布语言 | Accepted | 2026-11-29 | 任务书 §1.4；变更经调度者广播 |
| 002 | 每会话专用线程 + current-thread tokio（不用 tokio::spawn） | Accepted | 2026-11-29 | 源于 FrameTransport 契约的 Send 约束 |
| 003 | OpalCast v1.3 协议零扩展 + 金样本跨语言对拍 | Accepted | 2026-11-29 | 设计文档 §3/§5.1 |
| 004 | 静态泛型分发为主，传输 trait 非 dyn-safe | Accepted | 2026-11-29 | 例外：TransportConnector 对象安全 |
| 005 | TOFU 信任模型；USB 路径 plain（无 TLS/UDP） | Accepted | 2026-11-29 | 对齐 macOS TrustStore |
| 006 | 解码自愈三件套（cap-4 队列 + awaiting-key latch + 1000ms IDR cooldown） | Accepted | 2026-11-29 | Web 生产对齐，提交 `12eb721` |
| 007 | 音频零 jitter buffer（写满即阻塞 + 有界丢旧 + 连续错误降级） | Accepted | 2026-11-29 | 设计文档 §5.6 |
| 008 | 视频双路径输出（VAAPI→dmabuf 直附 / 软解→SHM 兜底） | Accepted | 2026-11-29 | v1.2 裁决：plane1_offset 禁止推导 |
| 009 | 纯决策模块与基础设施粘合同 crate 分层 | Accepted | 2026-11-29 | shell.rs 自述模式；三个适配器 crate 均遵循 |
| 010 | net_age_ms 采用 EMA 相对趋势口径 | Accepted | 2026-11-29 | 时钟域不可比 |
| 011 | 契约变更走调度者单点（v1.1 FILE_OP_REQUEST / fps×100 / v1.2 plane1_offset） | Accepted | 2026-11-29 | 任务书变更记录 §8 |

### ADR-001: 冻结契约 crate 作为全 workspace 发布语言

- **Context**：10 个 agent 并行开发 9 个 crate，任何接口漂移都会造成集成灾难；同时全部 crate 共享同一批领域类型（WireFrame、事件、命令、端口）。
- **Decision**：`opal-contract` 在 Wave 0 一次性实现并冻结（仅依赖 bytes+tokio::sync）；全部 crate 一致主义者地复用契约类型，**禁止另立平行模型**；契约修改只经调度者单点执行并广播受影响方。
- **Alternatives**：① 各 crate 自定义类型 + 集成期转换（被否：重复模型+转换层成本，正是 DDD 反对的重复语义）；② 开放契约随时改（被否：并行开发下等于无契约）。
- **Consequences**：+ 单一事实源、编译期锁定集成面、测试 mock 有权威签名；− 变更需走单点流程（v1.1/v1.2 两次回填实际发生：FILE_OP_REQUEST=0x33、fps×100 澄清、plane1_offset 扩展）。

### ADR-002: 每会话专用线程 + current-thread tokio runtime

- **Context**：冻结契约 `FrameTransport` 声明 `async fn send_control`，对泛型 `T` 编译器无法证明返回 future 是 `Send`，`tokio::spawn` 不可用。
- **Decision**：每会话 1 个 worker 线程跑 current-thread runtime，select! 驱动命令泵/事件泵/PING 循环；另加 decode/audio 线程（≤4 会话 × 3 线程）。保持泛型静态分发，无 `dyn`。
- **Alternatives**：① 修改契约为 `impl Future + Send`（被否：契约冻结期成本高，已留调度者裁决通道见 `contract lib.rs:661-666`）；② 多线程 runtime + Box::pin + Send 约束传播（被否：污染全部实现签名）。
- **Consequences**：+ 零 Send 泛滥、调度确定性、测试可注入时钟；− 每会话一线程成本（≤4 会话可接受）；decode/audio 反正需要专属线程（FFmpeg/cpal `!Send` 约束）。

### ADR-005: TOFU 信任模型；USB 路径 plain

- **Context**：无 CA、无预共享密钥，手机与 Linux 主机首连必须建立信任；USB(ADB forward) 场景链路本身已由 USB 调试授权保护。
- **Decision**：Wi-Fi 路径 rustls + 自定义 TOFU 校验器（链信任由 TOFU 替代、签名验证保留 ring）：首连记录 SHA-256 指纹入 `~/.local/share/opaldesk/trust/<host>`，复连不匹配即拒并附双方指纹；"忘记设备"= 删信任文件 + 删 token。USB 路径直连 `127.0.0.1:<adb-port>` 纯 OPD1，完全跳过信任库。
- **Alternatives**：① 系统 CA 体系（不适用：daemon 用自签证书）；② 每次弹出指纹确认（体验差）；③ USB 也走 TOFU（不必要：adb 授权已是信任根）。
- **Consequences**：+ 零配置首连、指纹不变即透明续连；− 指纹轮换需人工干预（文档化于 README）；信任态分散在两个文件（trust/ 与 linux-client.json）。

### ADR-006: 解码自愈三件套

- **Context**：FFmpeg 对 H.264 帧号缺口不报错而是静默渲染花屏；守护进程拖动时实测 4 同瞬间帧突发；丢帧/重置后引用链断裂。
- **Decision**：移植 Web 生产管线三件套——① cap-4 入队队列（关键帧永不因满被丢，入队时驱逐增量）；② awaiting-key latch（任何丢弃/清空/解码错误即锁存，增量帧在进 FFmpeg 前丢弃，关键帧放行时 flush DPB 并解除）；③ IDR 请求 1000ms cooldown。
- **Alternatives**：① 单槽"永远最新帧"直达解码器（Web 旧方案：突发即连环丢帧+花屏）；② 500ms cooldown（否决：丢失风暴下 IDR 洪泛）；③ 无 latch 纯靠解码错误回调（不足：FFmpeg 静默渲染不报错）。
- **Consequences**：+ 突发吸收、花屏根治、与 Web/macOS 行为一致（跨平台单一事实源）；− 低帧率静态画面下 IDR 恢复最坏延迟 ≈1s+关键帧间隔。

### ADR-007 / 008 / 009 / 010 / 011（简式）

- **ADR-007 音频零 jitter buffer**：写满即阻塞（背压回传导守护进程编码节奏）+ cap-32 丢旧 + 30 连错降级。备选：jitter buffer（否：增加延迟，与 <60ms 音画偏移目标冲突）。
- **ADR-008 双路径视频输出**：VAAPI 探测失败静默软解；dmabuf 直附零拷贝（无 GL/EGL）。v1.2 裁决补丁：`plane1_offset` 从 DRM prime 描述符如实填充（1080→1088 对齐陷阱致 1080p UV 偏移错误）。备选：GL 中转（否：多 2-3 个缓冲周期）。
- **ADR-009 同 crate 内纯模块/粘合分层**：决策逻辑放纯模块（queue/debounce/pacing/scaling/dmabuf/annexb/asc/route…），CI 无合成器/设备也能全测；基础设施粘合（Wayland Dispatch、FFmpeg FFI、cpal Stream `!Send` 隔离线程）紧贴其外。备选：策略独立成 crate（否：9 个 crate 已经是管理上限）。
- **ADR-010 net_age 相对趋势**：手机单调钟与客户钟无共同时基且 PONG 不回传设备钟，绝对年龄不可算。EMA(α=1/64) 归一化后增长趋势仍可见。备选：单向时钟估算（否：引入不可验证假设）。
- **ADR-011 契约单点变更**：v1.1（P 交付后回填 FILE_OP_REQUEST=0x33、fps×100 澄清、五处载荷事实纠正）与 v1.2（V/W 布局对齐裁决）均由调度者执行并全量广播。备选：提案-投票（否：单人+agent 团队，单点即最快收敛点）。

---

## 9. 维护策略

| 策略 | 频率 | 触发 |
|---|:---:|---|
| 本文更新 | 每次架构性 PR | 契约 §3 变更、crate 依赖方向变化、新增聚合/事件/不变量 |
| 不变量表行号刷新 | 契约或核心文件重构后 | `cargo` 重构提交 |
| ADR 追加 | 决策落地同 PR | 新的取舍点（含否决方案与理由） |
| C4 图审计 | 里程碑（M#）验收时 | 对照 `cargo metadata` 依赖图 |

**如何使用本文档**：
- 改会话行为 → 先读 §5.1 状态机与 S1-S11 不变量；改协议 → §5.2 + P1-P6；改传输 → §5.3 + T1-T7；
- 新增功能先在 §6 事件/命令目录里找现成载荷，契约冻结规则下走 ADR-011 单点变更流程；
- 测试定位：纯策略单测在各 crate `#[cfg(test)]` 与 `tests/`（表驱动），跨上下文行为在 `src/tests/e2e.rs`（mock daemon）。
