# OpalDesk 官方插件

插件源码与 OpalDesk 共用一个仓库，但正式模式下独立编译、下载、验证和加载。
用户不需要安装第二个 APK，也不需要在手机上编译源码。

用户可从主端插件中心安装官方扩展：[Moonlight 1.0.0](https://github.com/lengsukq/OpalDesk/releases/tag/plugins-moonlight) · [IPv6 1.0.0](https://github.com/lengsukq/OpalDesk/releases/tag/plugins-ipv6)。普通局域网投屏无需安装插件。请使用与主机兼容的签名包；安装和启用为独立操作。

开发者请先阅读 [官方插件注册与开发指南](REGISTRATION.md)，其中包含 SDK 契约、设置项声明、专用面板注册及新增插件 ID 的完整步骤。

## 目录与运行边界

- `plugins/moonlight/src/`：HTTP/HTTPS、配对与信任管理、RTSP/SDP、mDNS 注册、专属媒体会话、音视频封包与传输、输入协议、Concentus 回退编码及 SDK 入口。
- `plugins/ipv6/src/`：公网 IPv6 地址发现、连接策略和 SDK 实现入口。
- `plugins/ipv6/helper/src/`：Cloudflare、阿里云 DNS、DNSPod、DuckDNS 的服务商协议及请求签名。
- `shared/plugins/src/`：Daemon 与 Helper 共用的签名验证、包解析及 DDNS 插件接口。
- `bridge/.../plugin/sdk/`：宿主接口（Host API 1）。
- `bridge/native/`：Moonlight ENet、Opus、FEC 原生构建源。

正式构建不包含上述插件实现类及 Moonlight 原生库；预览模式可以内置实现。
核心保留桌面资源、编码表面、输入、TLS 鉴权及硬性安全限制。
Moonlight 核心保留宿主租约、硬件与输入适配、JNI 绑定、FEC Java 回退、
协议 DTO、安全的 LAN 地址检查及轻量启停调度；专属协议与 Concentus 在插件内。
IPv6 的 DDNS 服务商代码也在插件中，由 Helper 按需加载同一个签名包，
独立使用构建时固定的公钥验签并校验当前安装版本。包的 IPC 传输上限为
256 KiB，只允许读取已提交的 IPv6 版本；不接受调用者提供的文件路径。
凭据存储、配置校验、限定服务商的 HTTPS 传输和配对安全校验仍在宿主。
凭据不会传给 Daemon。插件未安装、公网未启用或正在更新卸载时，
DDNS 不启动更新任务，退出活跃状态后释放插件实例及网络回调。

## 独立构建

```bash
bash scripts/verify-android.sh :bridge:stageMoonlightPluginPayload :bridge:stageIpv6PluginPayload
```

产物：
- `bridge/build/plugins/moonlight/plugin.dex`
- `bridge/build/plugins/moonlight/libopal_enet.so`
- `bridge/build/plugins/ipv6/plugin.dex`

`.oplugin` 是 OpalDesk 自定义签名代码容器，不是 APK 或 Android 应用包。
下载后由 Daemon 验证，再通过 InMemoryDexClassLoader 加载固定 SDK 入口。
Moonlight 和 IPv6 公网实现运行于 Daemon，IPv6 的 DDNS 实现运行于 Helper。
签名插件属于官方受信任代码，并不是第三方插件沙箱。

## 签名格式

外层 OPL1 包含：magic、长度前缀 ASCII ID、int64 版本、int32 Host API、
长度前缀 ASCII ABI、int64 载荷长度、长度前缀 SHA-256、uint16 签名长度、
DER 签名和载荷。所有整数为大端序。

签名为 SHA256withECDSA，覆盖以 LF 分隔并结尾的 ASCII 字段：
`OpalDeskPlugin/1`、ID、版本、API、ABI、长度、SHA-256。
插件载荷使用 OPC2：四字节 magic、int32 DEX 长度、int32 native 长度，
然后依次为 DEX（最大 2 MiB）和可选 ARM64 ELF（最大 4 MiB）。
IPv6 必须为零 native 长度；Moonlight 必须包含 DEX 和 native。
宿主公钥在构建时固定；包和目录索引不能提供信任密钥。

```bash
python3 scripts/package-official-plugin.py \
  --id moonlight --version-name 1.0.0 --abi arm64-v8a \
  --dex bridge/build/plugins/moonlight/plugin.dex \
  --native bridge/build/plugins/moonlight/libopal_enet.so \
  --key /path/to/private-release-key.pem \
  --output dist/opaldesk-moonlight.oplugin

python3 scripts/package-official-plugin.py \
  --id ipv6 --version-name 1.0.0 --abi any \
  --dex bridge/build/plugins/ipv6/plugin.dex \
  --key /path/to/private-release-key.pem \
  --output dist/opaldesk-ipv6.oplugin
```

不要提交私钥。安装只接受经过身份认证的 Helper 提供的只读文件描述符，
并校验索引、包签名、摘要、兼容性和固定类入口。安装完成不等于启用服务。
Moonlight 原生库加载后，更新与卸载前必须重启引擎；IPv6 更新前需要关闭公网连接。
IPv6 卸载只关闭公网连接，不关闭局域网监听。

## 插件页面与设置注册

手机控制台提供独立的「插件」页面，DeX 设置提供「插件中心」分类。
安装、更新、卸载与配置入口统一收口，不在显示、互联页面重复维护。
Helper 的 `OfficialPluginCatalog` 集中登记官方插件 ID、展示名称、固定发布渠道、
下载大小限制、版本状态及会话变更约束；页面、下载器和更新检查复用该目录。

插件实现通过 SDK 的 `settings()` 返回 `PluginSettings` 声明：
每个 Option 包含稳定 ID、类型、中英文标题及说明。支持 INFO（说明）、
SECTION（分组标题）、HOST_PANEL（宿主面板）、SWITCH（开关）、SELECT（选项）、
SLIDER（整数范围及步长）、INPUT（非敏感文本）、ACTION（恢复默认设置）。
面板由宿主按 `pluginId.optionId` 注册渲染器。通用组件无需注册专用渲染器。
Moonlight 注册 streaming 及详细诊断开关；IPv6 注册 public_access、ddns、
待配对数量上限及邀请有效期。IPv6 参数在下次开启公网访问时应用，
不会突破宿主 TLS 安全上限。
宿主校验数量、字段长度、重复 ID 和跨插件面板权限，不接受任意类名或 UI 代码。
安装前验证声明，已安装插件按需读取配置描述，未安装插件不会执行代码或注册面板。
插件卸载/更新清除声明缓存；公网与配对操作仍遵守原有权限及手机主屏限制。

通用配置由 Daemon 按插件 ID 分文件、原子持久化；正式/预览配置隔离。
读写绑定已安装版本，校验设置类型及取值。未知字段不生效，失效取值回退默认，
配置在卸载及重装后保留，可通过恢复默认清除。恢复默认不修改配对信任、DDNS 凭据。
INPUT 不用于保存密码或 Token；ACTION 当前只允许宿主执行恢复默认，
不接受任意命令。新增官方插件仍须在宿主登记其受信任 ID、装载适配及需要的
专用面板渲染器，通用页面无需新增导航分支。

## 版本与更新

每个插件独立使用 MAJOR.MINOR.PATCH，版本编码为
`MAJOR * 1000000 + MINOR * 1000 + PATCH`，各段 0–999。
Host API 1 与插件业务版本独立。不同内容不能复用同一版本号。
这是首个正式插件 SDK 版本，不支持此前开发测试格式，也不提供迁移层。

每次打包生成完整 `.oplugin` 与对应 `.oplugin.manifest`（签名头）。
插件中心自动或手动检查轻量索引，显示当前版本、最新版本及更新状态；
安装时再次验证索引与实际包一致。独立持久化版本/摘要记录及待安装事务，
支持安全修复、中断恢复、防降级和拒绝同版本不同内容。

## 发布流程

使用 GitHub Actions `plugins-release.yml` 选择插件及版本后独立构建。
设置 Repository Variable `OPALDESK_PLUGIN_PUBLIC_KEY`（Base64 DER EC 公钥）
和 Secret `OPALDESK_PLUGIN_SIGNING_KEY`（对应 PEM 私钥）。
默认构建（含本地 R 版）使用 `official` 模式和仓库内的公开验证公钥
`plugins/official-public-key.txt`；CI 公钥变量必须与其一致，私钥不得提交。
正式构建不允许同时内置 Moonlight 原生库。仅用于开发的预览构建需显式指定
`-PofficialPluginMode=preview -PgameStreamNative=true`（并且不传官方公钥）。
轮换公钥时必须同步更新仓库公钥、CI 变量及已签名插件资产。

| 插件 | 固定 Release tag | 资产 |
| --- | --- | --- |
| Moonlight | plugins-moonlight | opaldesk-moonlight.oplugin 及 .manifest |
| IPv6 | plugins-ipv6 | opaldesk-ipv6.oplugin 及 .manifest |

先发布包再发布与其对应的 manifest。独立插件 release 不应成为主 APK 最新版本。
工作流仅生成待审核产物，不自动公开发布。

主 APK 正式发布前会运行 `scripts/verify-published-plugins.sh`：通过实际公开下载地址
获取两个包及签名头，并使用宿主构建公钥验证签名、摘要、SDK/ABI 和核心代码隔离。
缺失资产、未公开的 Release、签名不匹配或包内容不兼容都会阻止主 APK 发版。

## 验证

```bash
bash scripts/verify-official-plugin-build.sh
# 仅验证 Daemon、独立 DEX、签名与核心类隔离（不构建 Helper）
bash scripts/verify-official-plugin-build.sh --bridge-only
```

使用临时测试密钥验证正式构建、签名头/包一致性、两个 DEX 的实际类定义，
以及正式 daemon JAR 与 Helper APK 中不包含插件实现类、Concentus 或 Moonlight 原生库。
该脚本会生成测试公钥绑定的本地 Debug APK，不可作为正式发布包。
仍须进行 Android 真机动态加载、Moonlight 端到端互操作、IPv6 公网访问、
更新/卸载及主线投屏性能回归后才能发布。
