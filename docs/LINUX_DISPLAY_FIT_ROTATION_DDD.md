# OpalDesk Linux 客户端 · 显示铺满、旋转控制与上游兼容修复 · DDD 优化设计（to-be）

版本 v1.0（草案）· 2026-11-30 · 基于 `feat/linux-wayland-client`
配套：[as-is 领域模型文档](LINUX_WAYLAND_CLIENT_DDD.md) · [设计方案](LINUX_WAYLAND_CLIENT_DESIGN.md) · [任务划分](LINUX_AGENT_TASK_SPLIT.md)

> **方法**：DDD 战略设计（问题域重述 → 统一语言 → 限界上下文影响）→ 战术设计（值对象/聚合/命令/事件/状态机/不变量）→ 实施拆分（按现有 crate 所有权）→ ADR 草案。契约变更遵循 ADR-011 单点流程，**协议零扩展**（只给既有死字段赋予语义）。

---

## 1. 问题定义（用户痛点 → 领域事件重述）

| # | 痛点（用户语言） | 领域语言重述 |
|---|---|---|
| P1 | 初始显示不铺满（拉伸/黑边），用户不手动调整就无法达到"APP 推荐大小适配"的效果 | **初始几何协商缺失**：串流画布尺寸从未与"应用推荐显示档"协商，三方初始值互相矛盾（§2.1） |
| P2 | 无法控制 APP 是否旋转，旋转类应用出现同类不铺满 | **旋转控制链路死置**：协议两端均有 rotation 字段，但客户端恒发 0、守护进程解码后丢弃（§2.2） |
| P3 | （上游 v1.0.26 互通）UDP 媒体随机丢帧、音频乱序 | **上游契约语义漂移**：守护进程把 UDP 帧序号拆为音视频两条独立计数器并扩容分片上限，客户端隐式依赖的"seq 会话内全局唯一"不变量失效（§2.3） |

## 2. as-is 根因核查（全部带代码锚点）

### 2.1 P1 根因：三个初始几何来源互相矛盾 + 推荐档知识未接入

```mermaid
graph TB
    subgraph Client["Linux 客户端（启动时刻）"]
        A["shell 窗口默认<br/>1280×720<br/>shell.rs:82"]
        B["HELLO 串流请求<br/>1920×1080@240dpi<br/>session/config.rs:218-237"]
        C["UiShared 种子 window_size<br/>= 1920×1080（非真实窗口）<br/>session_runner.rs:179-180"]
    end
    A -->|"Connected 时用种子值发 RESIZE"| D["守护进程按 1920×1080<br/>重渲染画布"]
    C --> D
    A -.->|"真实窗口形状异步到达<br/>(Resized 事件)"| E["第二次 RESIZE<br/>启动期双重重配 + 黑闪"]
    D --> F["窗口形状 ≠ 流纵横比<br/>→ aspect-fit 黑边（不铺满）"]
```

**事实**：
1. `WindowConfig::default()` 初始窗口 **1280×720**（`opal-wayland-shell/src/shell.rs:82`）；frontend 用 `..WindowConfig::default()` 开窗（`src/frontend.rs:66-80`）。
2. HELLO 请求恒为 **1920×1080@240dpi**（`SessionParams::default`，`opalcast-session/src/config.rs:218-237`）；standalone 模式只改 role 不改尺寸（`config.rs:160-170`）。
3. `UiShared` 用 HELLO 参数**种子** window_size，`Connected` 事件泵用这个**可能过期的种子值**发 RESIZE_CONFIG（`src/session_runner.rs:179-180, 297-321`）——此时真实窗口可能是 1280×720、平铺任意形状或分数缩放后的其它纵横比。
4. **推荐档知识断层**：守护进程有完整的按应用推荐体系——`WindowProfile { DESKTOP(180dpi), PORTRAIT(≈412dp 宽,300dpi), TABLET(≈640dp,210dpi) }`（`bridge/.../compositor/WindowProfile.java`）；APP_LIST 已携带 `profileType`（`contract lib.rs:323`）。但 Linux 端**只在 list-apps 打印**（`src/commands.rs:139`），从未用于开窗/RESIZE。macOS 参照实现已有成熟方案：`PopoutAspectPreset`（手机 420×840 / 折叠 640×820 / 平板 920×640）+ `DisplayResolutionPreset.matchWindow`（自适应窗口）+ `PopoutStreamGeometry.smallestWidthDp`（`macos/.../DisplayPresets.swift`）。
5. **standalone 双层黑边**：竖屏应用（微信等）被客户端塞进 1920×1080 横屏画布（`resolveStandaloneStreamSpec` 尊重请求 W×H，`DisplayGeometryUtil.java:154-200`）→ 手机侧兼容模式在横屏画布内 letterbox（**流内黑边**）→ 客户端窗口再 aspect-fit（**窗内黑边**）。

### 2.2 P2 根因：rotation 字段端到端死置

| 链路环节 | 现状 | 锚点 |
|---|---|---|
| 客户端发送 | 三处硬编码 `rotation: 0` | `src/session_runner.rs:316`、`src/frontend.rs:265,340` |
| 客户端消费 | `VideoStreamConfig.rotation` / `DeviceStateInfo.rotation` **零消费**（shell/scaling/coords 均不感知旋转） | `contract lib.rs:233-234,264-265`（定义即终点） |
| 守护进程接收 | RESIZE 解码含 rotation，但 `reconfigureSession` 硬编码 `int nextRot = 0` | `OpalCastSessionPayloads.java:456-457`（解码）→ `OpalCastDisplayModeCoordinator.java:353`（丢弃） |
| 守护进程发送 | VideoConfig.rotation 恒 0，合成器层不感知旋转 | `OpalCastMediaPayloads.java:46`（编码通道存在，生产端不填） |

应用旋转（视频播放器横屏、横版游戏）时：画布方向不变，内容在画布内旋转/兼容缩放 → 流内黑边或拉伸，客户端无法请求"把画布转成竖屏"。

### 2.3 P3 根因：上游契约语义漂移（v1.0.25/26，上游提交 `3c17d26` / `189f07e`）

**漂移事实**（守护进程侧，均为上游已发布行为）：

| 漂移点 | 旧行为（Linux 客户端实现时的隐式前提） | 新行为 | 锚点 |
|---|---|---|---|
| UDP 帧序号空间 | 会话内**全局唯一**（音视频共享一条计数器） | **按媒体类型独立**（video/audio 各一条） | `OpalCastUdpMediaChannel.java`：`frameSeqCounter` → `videoFrameSeqCounter` / `audioFrameSeqCounter` |
| 单代分片容量 | 数据片 ≤64、校验片 ≤16（UDP 单帧上限 ≈75KB） | ≤192 / ≤32（≈226KB，超限由发送侧回 TCP） | 同文件 `MAX_DATA_SHARDS` / `MAX_PARITY_SHARDS` |
| 视频通道切换 | UDP 激活后媒体帧基本恒走 UDP | UDP 发送失败后**整个 GOP 粘滞 TCP**（防 UDP 小帧超越 TCP 大帧损坏解码） | `ClientSession.java` `tcpVideoStickyUntilKeyFrame` |
| 编码器 | GOP 15s + INTRA_REFRESH + COLOR_RANGE FULL | **GOP 3s**、去 INTRA_REFRESH、COLOR_RANGE **LIMITED** | `RemoteVideoEncoderConfig.java` |
| 音频序号交付 | 接收端无单调守卫 | Android 接收端新增 `lastDeliveredAudioSeq` 丢弃守卫 | `OpalCastUdpReceiver.kt`（`189f07e`） |

**客户端失效点**（Linux 侧缺陷）：

1. **retired 表 seq 碰撞（必修）**：`MediaReassembler.retired` 为 `HashMap<u32, u8>` 单 seq 键（`opalcast-transport/src/media.rs:476`）——generation 键虽是 `(media_type, seq)` 复合，但"迟到/重复分片永不复活序列号"的退役判定只看 seq。新计数器下"视频 seq N 与音频 seq N 同时存在"成为常态，先完成的代会把另一媒体类型同 seq 的代**静默丢弃**（`skipped_retired++`，`media.rs:535`）→ 随机音频/视频丢帧。与 v1.0.26 守护进程互通时该缺陷**活跃**。
2. **音频交付无单调守卫**：`AudioSlot` 是纯 FIFO（`opalcast-session/src/slots.rs:164`）；丢片世代晚于后继代完成时音频乱序播放。Android 端已加守卫，Linux 未对齐。
3. **分片常量语义过时（无功能损坏）**：接收路径 `Generation` 动态分配无 64 上限（`media.rs:440`），192+32=224 片在 GF(2⁸) ≤255 索引空间内可正常重组；仅 `media.rs:63-65` 常量与注释停留在旧契约，易误读为接收上限。

## 3. 战略设计

### 3.1 子域归属

本改进落在**核心域（会话编排）**的几何协商职责 + **呈现上下文**的窗口形状能力 + **应用层**的协调服务；P3 兼容修复落在**传输上下文（通用域）**；协议上下文仅做翻译语义增补，守护进程侧为最小配套（消费既有字段）。符合"低延迟体验的差异化策略集中在会话层"的核心域定位。

### 3.2 统一语言增补

| 术语 | 定义 | 对应现实 |
|---|---|---|
| **DisplayProfile（显示档）** | 按应用分类的推荐显示形态：`Desktop / Tablet / Portrait`，含推荐短边 dp 与推荐 DPI | 守护进程 `WindowProfile`（412dp/640dp/桌面密度）；APP_LIST `profileType` 字符串 |
| **StreamGeometry（流几何）** | 值对象 `(width, height, dpi, rotation)`；**有效纵横比** = rotation∈{90,270} ? h/w : w/h | `VideoStreamConfig` 的语义化 |
| **FitPolicy（铺满策略）** | `MatchWindow`（流随窗口，默认桌面）/ `MatchProfile`（流随应用推荐档，默认 standalone）/ `Free`（用户手调）/ `Fill`（拉伸，仅显式启用） | 新概念 |
| **OrientationPolicy（旋转策略）** | `FollowApp`（跟随应用旋转，默认）/ `LockPortrait` / `LockLandscape` | 新概念 |
| **DisplayCoordinator（显示协调器）** | 应用层应用服务：几何协商的**唯一决策点**（初始开窗、窗口 resize 联动、旋转联动、首发 RESIZE） | 收敛现散于 frontend/session_runner 的三处直发 RESIZE |
| **几何协商（Geometry Negotiation）** | 三个流程统称：初始协商 → 窗口联动 → 旋转联动 | 新领域流程 |
| **SeqSpace（序号空间）** | UDP 帧序号的唯一性边界 = `(media_type, frame_seq)` 二元组；seq 仅在媒体类型内单调（上游 v1.0.26 起） | 上游 `3c17d26` 隐式前提的显式化 |

### 3.3 上下文影响图

```mermaid
graph LR
    subgraph 协议零扩展
        PT["协议上下文<br/>+profileType→DisplayProfile 翻译<br/>+rotation 语义注释"]
    end
    subgraph 核心域改动
        SES["会话上下文<br/>SessionParams+orientation_policy<br/>+fit_policy"]
    end
    subgraph 呈现改动
        SHELL["呈现上下文<br/>+current_logical_size()<br/>+set_size_bounds()"]
    end
    subgraph 应用层改动
        DC["DisplayCoordinator<br/>(新应用服务, 唯一 RESIZE 决策点)"]
        CFG["ClientConfig<br/>+per-app 显示档缓存"]
        CLI["cli<br/>+--fit --orientation --profile"]
    end
    DAEMON["守护进程(配套, 非本仓)<br/>reconfigureSession 消费 rotation<br/>~2 处改动"]
    TR["传输上下文<br/>retired 复合键 · 音频单调守卫<br/>分片常量对齐"]

    TR -.-> SES
    DC --> SES
    DC --> SHELL
    DC --> CFG
    CLI --> DC
    SES -->|"ResizeConfig.rotation 激活"| DAEMON
    DAEMON -->|"VideoConfig.rotation 激活"| SES
    PT -.-> SES
```

## 4. 战术设计

### 4.1 新增/改造值对象（建议落点：`opal-input` 同级的纯策略，或 session config）

```rust
/// 应用推荐显示档（翻译自 APP_LIST profileType，防腐边界在 protocol 层）
pub enum DisplayProfile { Desktop, Tablet, Portrait }
impl DisplayProfile {
    /// 推荐开窗逻辑尺寸（对齐 macOS PopoutAspectPreset 的桌面窗当量）
    pub fn recommended_window_size(&self, work_area: (u32, u32)) -> (u32, u32);
    /// 推荐串流短边 dp（对齐 daemon WindowProfile 语义）
    pub fn recommended_short_edge_dp(&self) -> u32;   // 412 / 640 / 桌面档
    pub fn recommended_dpi(&self) -> u32;             // 300 / 210 / 180（daemon 同源）
}

/// 流几何（VideoStreamConfig 语义化投影）
pub struct StreamGeometry { pub width: u32, pub height: u32, pub dpi: u32,
                            pub rotation: Rotation }      // 0/90/180/270 顺时针
impl StreamGeometry { pub fn effective_aspect(&self) -> Rational; }

pub enum FitPolicy { MatchWindow, MatchProfile, Free, Fill }
pub enum OrientationPolicy { FollowApp, LockPortrait, LockLandscape }
```

### 4.2 新增应用服务聚合：DisplayCoordinator（bin 应用层）

- **职责**：持有每会话 `DisplayState { fit_policy, orientation_policy, stream: StreamGeometry, window_logical, profile: Option<DisplayProfile> }`；所有 `ResizeConfig` 命令只能经它发出（不变量 G4）
- **命令入口**（来自三处，收敛为一）：shell `Resized` 事件、`SessionEvent::VideoConfigChanged`（含旋转变化检测）、CLI 标志
- **决策出口**：`FitDecision { content_rect, resize: Option<ResizeTarget>, window_shape: Option<(u32,u32)>, idr: bool }`

**FitDecision 决策表**（纯函数，表驱动可测）：

| fit_policy | orientation_policy | 旋转发生时（90↔270 尺寸翻转） | 窗口 resize 时 |
|---|---|---|---|
| MatchWindow（桌面默认） | FollowApp | 忽略流旋转（桌面画布不旋），无动作 | 发 RESIZE(窗口逻辑尺寸)，自动 IDR（现状机制） |
| MatchProfile（standalone 默认） | FollowApp | **发转置 RESIZE**（w↔h 互换）+ 窗口形状跟随（min=max）+ IDR | 发 RESIZE(新窗口尺寸) 但**纵横比吸附**到流有效纵横比（±2dp 容差） |
| MatchProfile | LockPortrait/LockLandscape | 忽略应用旋转；**发 RESIZE(rotation=锁定值)** 请求守护进程锁画布方向（daemon 配套） | 同上，纵横比吸附到锁定方向 |
| Free（`--fit free`） | FollowApp | 仅更新流几何，无动作（用户全权） | 发 RESIZE，不吸附 |
| Fill（`--fit fill`） | 任意 | — | — 渲染层拉伸铺满；**输入映射同步用拉伸矩阵**（保持 R7 共用几何不变量） |

### 4.3 旋转联动状态机（DisplayCoordinator 内，每会话一份）

```mermaid
stateDiagram-v2
    [*] --> Steady: 初始协商完成
    Steady --> Evaluating: VideoConfigChanged<br/>(尺寸或 rotation 变化)
    Evaluating --> Steady: 决策=无动作<br/>(rotation 未变/被锁定)
    Evaluating --> Rotating: 决策=跟随<br/>(尺寸翻转确认, 防抖 300ms)
    Rotating --> Steady: 发转置 RESIZE + 窗口形状跟随<br/>+ RequestIdr + 更新 stream 几何
    Evaluating --> Locking: 决策=锁定策略命中
    Locking --> Steady: 发 RESIZE(rotation=锁定值)<br/>(daemon 支持) 或降级为忽略
```

### 4.4 新增/激活事件

| 事件 | 变更 | 说明 |
|---|---|---|
| `SessionEvent::VideoConfigChanged` | **开始消费 `.rotation`** | 触发旋转状态机（字段已在协议内，零扩展） |
| `SessionEvent::DeviceStateChanged` | 开始消费 `.rotation` | UI 指示 + mirror 模式旋转跟随参考 |
| `SessionEvent::AppList` | 开始消费 `profile_type` → `DisplayProfile` | standalone 推荐档来源 |
| `FitDecisionApplied`（bin 内部新事件） | 记录 `{session, from, to, action}` | 观测/日志/回归测试断言点，不上协议 |

### 4.5 命令变更

| 命令 | 变更 | 守护进程配套 |
|---|---|---|
| `ResizeConfig{..rotation}` | `rotation` 从恒 0 变为策略输出：`0=不动，90/270=请求画布转向` | `OpalCastDisplayModeCoordinator.reconfigureSession` L353 `nextRot = 0` → 尊重 `cfg.rotation`（clamp 到 {0,90,180,270}），standalone 与 mirror 两分支同样处理 |
| 无新命令 | — | 协议零扩展（ADR-014） |

### 4.6 新增不变量（并入 as-is 文档 §7 "G 组"）

| # | 不变量 | 理由 |
|---|---|---|
| G1 | 一切 fit/坐标映射计算必须使用**有效纵横比**（rotation∈{90,270} 时取转置） | 旋转引入后 `coords.rs`/`scaling.rs` 现有 w/h 直除算法失效；守护 R7"渲染与输入共用同一数学" |
| G2 | 初始窗口尺寸必须来自协商（桌面=工作区 16:9 内接；standalone=DisplayProfile 推荐档），禁止硬编码默认值直达 shell | 消除 1280×720 / 1920×1080 双源矛盾 |
| G3 | `Connected` 首发 RESIZE 必须携带**真实**窗口逻辑尺寸（从 shell 读当前值，禁止用种子值） | 消除启动期双重重配 + 黑闪 |
| G4 | 所有 RESIZE_CONFIG 只能由 DisplayCoordinator 发出；frontend / session_runner / 事件泵中现存三处直发点全部收编 | 单一决策点，消灭互相覆盖 |
| G5 | `Fill`（拉伸）仅在用户显式选择时可用，且必须同时作用于输入映射矩阵 | 默认拉伸破坏触摸命中精度与 R7 |
| G6 | rotation 语义全链路统一：顺时针度数（0/90/180/270）；RESIZE.rotation=0 表示"维持现状"，>0 表示"请求设为该方向" | 两端字段从未有过共同语义，先定义再激活 |
| G7 | standalone 的窗口纵横比必须始终吸附（±2dp 容差）到流有效纵横比或锁定方向之一 | "铺满"的领域定义 |

### 4.7 新增不变量：兼容性（C 组，P3）

| # | 不变量 | 理由 |
|---|---|---|
| C1 | UDP 序号唯一性边界 = **`(media_type, frame_seq)` 二元组**；一切去重/退役/守卫状态必须以复合键存储，禁止单 seq 键 | 上游计数器分离后 seq 仅在媒体类型内单调（SeqSpace 定义） |
| C2 | 媒体帧交付点必须执行按媒体类型的 seq 单调守卫：晚完成的旧世代帧丢弃并计数 | 对齐 Android `lastDeliveredAudioSeq`；`AudioSlot` FIFO 不重排，乱序即可闻卡顿 |
| C3 | 接收路径分片几何容量由 `data_shards + parity_shards` 动态决定，仅校验总分片 ≤255（GF(2⁸) 索引空间）与过载守卫；上限常量只属于发送路径 | 上游已扩容至 192/32，接收路径不得复用发送常量做校验 |
| C4 | 客户端不得假设"UDP 激活后视频帧只来自 UDP"：媒体帧可中途在 TCP/UDP 间切换（GOP 粘滞语义），两路帧统一经 `TransportEvent` 通道交付 | 上游 `tcpVideoStickyUntilKeyFrame`（现有实现已满足，显式化防止未来回归） |

## 5. 实施设计（四个工作流，按现有 crate 所有权拆分；T0 兼容修复最高优先级）

### T0 · 上游兼容修复（先行，独立于 T1–T3 可单独交付）

> 与 v1.0.26 守护进程互通时 P3 缺陷活跃。全部改动集中在 `opalcast-transport`（+ 少量 `opalcast-session` 音频交付路径），预计 ~40 行 + 测试，不动协议字节格式。

**改动清单**：

1. **`retired` 复合键化**（C1）：`HashMap<u32, u8>` → `HashSet<(u8, u32)>`；`retire()` / `accept()` 的 contains/insert/remove 同步改键（`retired_order: VecDeque<(u8, u32)>` 本就是复合元组，仅去重键修正）。
2. **交付点单调守卫**（C2）：`UdpTask::handle_media` 交付 `ReassembledFrame` 前按 `media_type` 检查 `last_delivered_seq`（视频/音频各一），`seq <= last` 丢弃并计入新诊断 `stale_delivered`。
3. **常量对齐**（C3）：`media.rs:63-65` 常量更新为 192/32 并注明"仅发送路径；接收容量动态"；`resolve_parity_count` 的 16 夹取同步为 32（发送路径一致性）。

**兼容矩阵**：

| 守护进程版本 | T0 后的客户端行为 |
|---|---|
| 旧（共享计数器、≤64/16 分片） | 复合键退化为旧语义（seq 全局唯一 ⇒ (type,seq) 亦唯一），零回归 |
| 新 v1.0.26+（独立计数器、≤192/32） | retired 不再互杀；75~226KB 大关键帧 UDP 正常重组；音频不再乱序 |

### T1 · 初始铺满协商（纯 Linux 端，零协议/零 daemon 变更）

### T1 · 初始铺满协商（纯 Linux 端，零协议/零 daemon 变更，先行）

```mermaid
sequenceDiagram
    participant U as 用户/CLI
    participant DC as DisplayCoordinator
    participant SH as 呈现(shell)
    participant SES as 会话(worker)
    participant D as 守护进程

    U->>DC: connect(--mode app --pkg X)
    DC->>SH: 开窗(尺寸=Profile推荐档或工作区内接)
    DC->>SES: spawn(HELLO 1920×1080 占位)
    SES->>D: HELLO
    D-->>SES: AUTH ok
    SES-->>DC: Connected
    DC->>SH: 读真实逻辑尺寸(G3)
    DC->>SES: RESIZE(真实尺寸) + RequestIdr(现状机制)
    Note over DC,SES: standalone 补充协商：
    DC->>SES: ListApps (send_on_connected 机制)
    SES->>D: LIST_APPS
    D-->>SES: APP_LIST(profileType)
    SES-->>DC: AppList
    DC->>DC: profile→DisplayProfile→推荐档
    DC->>SH: set_size_bounds(推荐纵横比)
    DC->>SES: RESIZE(推荐档尺寸)
    D-->>SES: VIDEO_CONFIG(新尺寸) → 天然铺满
```

- **改动点**：bin 新增 `display_coordinator.rs`；`session_runner.rs` 三处 RESIZE 直发收编（G4）；`frontend.rs` 开窗尺寸改由协调器计算（G2）；shell 增 `WindowHandle::current_logical_size()` + `set_size_bounds(Option<(min,max)>)` 两个小 API（`shell.rs` WindowHandle 命令表扩展）。
- **对老守护进程完全兼容**：不发 rotation，只发普通 RESIZE。

### T2 · 旋转跟随与锁定（Linux 端 + daemon 最小配套）

- **Linux 端**：消费 `VideoConfigChanged.rotation`/尺寸翻转 → 旋转状态机（§4.3）→ 按 `OrientationPolicy` 输出转置 RESIZE 或锁定 RESIZE；`CanvasGeometry`/`commit_scaling` 按 G1 采用有效纵横比。
- **daemon 配套（跨端任务，~2 处）**：`OpalCastDisplayModeCoordinator.java:353` 尊重 `cfg.rotation`；VirtualDisplay/组合层按 nextRot 应用方向（standalone 与 mirror 分支）。`VideoConfig.rotation` 随实报。
- **降级矩阵**：

| daemon 版本 | Linux 端行为 |
|---|---|
| 旧（忽略 rotation） | FollowApp 仍可用（纯客户端：转置 RESIZE 让画布换方向）；Lock 策略自动降级为 FollowApp 并日志提示 |
| 新 | FollowApp + Lock 全量可用 |

### T3 · 用户控制面（CLI + 持久化）

- CLI：`--fit aspect|window|profile|fill`（默认随模式：desktop→window，app→profile）、`--orientation follow|portrait|landscape`、`--profile auto|desktop|tablet|portrait`（覆盖 APP_LIST 判定）。
- `ClientConfig` 聚合扩展：`display_prefs: { per_host: {…}, per_app: { pkg → {fit, orientation, profile} } }`（原子写复用现有 save；"忘记设备"语义不变）。
- 未来 UI（Dock/F11 菜单）直接复用 DisplayCoordinator 的命令入口，无需再动领域层。

## 6. 测试策略

| 层 | 用例 |
|---|---|
| 传输兼容（T0） | 音视频同 seq 交错序列（V42 代完成 → A42 分片到达，A42 必须完整重组）；世代乱序完成下音频交付单调；192+32 分片代重组（RS 用例扩参）；旧守护进程 golden 向量回归（`tests/golden_interop.rs` 不变即通过） |
| 纯函数（表驱动） | FitDecision 决策表全组合；有效纵横比（G1）与 1080→转置边界；推荐档尺寸计算（工作区夹取）；旋转防抖（300ms 内连续翻转只发一次） |
| session mock | `VideoConfigChanged` 尺寸翻转序列 → 恰好一条转置 RESIZE + 一条 IDR（复用 `tests/common` mock transport）；rotation 恒定时零多余 RESIZE |
| e2e mock-daemon | standalone：AppList(PORTRAIT) → 开窗/RESIZE 尺寸断言（`tests/e2e.rs` 扩展）；CONNECTED 首发携带真实窗口尺寸（G3） |
| 真机验收 | 微信 standalone 竖屏铺满零黑边；视频类 app 旋转 → 窗口形状/画布 1s 内跟随；`--orientation landscape` 锁定后微信横屏铺满；30 分钟无旋转抖动 |

## 7. ADR 草案（并入主文档 §8）

| ADR# | 标题 | 状态 |
|:---:|---|:---:|
| 012 | 铺满策略：桌面默认 MatchWindow、standalone 默认 MatchProfile；Fill 仅显式启用 | Proposed |
| 013 | 旋转控制权：客户端 DisplayCoordinator 单点裁决，daemon 仅执行 `RESIZE.rotation`；默认 FollowApp | Proposed |
| 014 | 协议零扩展：rotation 复用既有死字段赋予语义、profileType 复用 APP_LIST；拒绝新增帧类型 | Proposed |
| 015 | 上游契约语义漂移防御：客户端只依赖已发布的协议语义；一切隐式前提（如 seq 全局唯一、分片上限）必须显式化为复合键/守卫/不变量（C 组），并在上游合并后核对金样本 | Proposed |

## 8. 验收标准（对照设计文档 §7 里程碑风格）

- [ ] 冷启动 `connect`（desktop）：无用户调整，窗口与流纵横比一致，零黑边，启动期只有一次 RESIZE 重配（无黑闪）；
- [ ] 冷启动 `connect --mode app --pkg <竖屏应用>`：开窗即竖屏推荐档，流内零兼容 letterbox，窗内零黑边；
- [ ] 旋转类应用：方向变化 → 画布/窗口 ≤1s 跟随，无持续 RESIZE 抖动（日志计数 ≤2 条）；
- [ ] `--orientation portrait` 锁定：旋转类应用被强制竖屏画布且铺满；
- [ ] 输入命中精度不回退：拉伸模式下窗口中心映射仍为流中心（`session_runner.rs:530-549` 回归语义在旋转/拉伸下保持）；
- [ ] （T0）与 v1.0.26 守护进程 UDP 互通 30 分钟：音频零乱序卡顿、无 retired 互杀丢帧（`internal_rejection_counts` 口径核查）；75~226KB 关键帧 UDP 路径完整重组；
- [ ] `cargo test --workspace` 全绿，FitDecision/Orientation 纯函数覆盖率 100% 分支。

## 9. 影响面与风险

| 风险 | 对策 |
|---|---|
| Wayland 客户端不能自由 resize 自己的 toplevel | 用 `set_size_bounds(min=max)` 引导 + 允许合成器拒绝（降级为窗内 letterbox，流已铺满） |
| daemon `nextRot` 激活涉及 VirtualDisplay 旋转的兼容性（部分 app 不响应） | 锁定策略失败自动降级 FollowApp；daemon 侧保留 rotation 白名单 {0,90,180,270} 与 per-session 回退 |
| APP_LIST 协商增加首帧延迟（1 RTT） | profile 缓存于 ClientConfig 后第二次起零额外延迟；desktop 模式不走此路径 |
| 三处 RESIZE 直发点收编引入回归 | G4 收编是纯搬迁；e2e 断言 Connected 首发 RESIZE 次数 = 1 |
| 上游再次漂移协议隐式语义（seq 空间 / 分片上限 / 通道切换） | T0 固化为 C 组不变量 + 金样本对拍（ADR-015 防御流程）；上游 cast 提交纳入合并前检查清单 |
