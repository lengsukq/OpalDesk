# 官方插件注册与开发指南

适用于当前 Host API 1。此规范针对 OpalDesk 仓库内的官方插件，不是第三方任意代码插件平台。现有实现仅信任 `moonlight` 与 `ipv6`；新增插件 ID 需要宿主代码和构建流程配合更新。给现有插件新增通用设置项通常不需要修改导航或渲染器。

## 1. 注册结构

| 层级 | 位置 | 职责 |
| --- | --- | --- |
| 插件身份与签名 | `shared/plugins/src/.../plugin/OfficialPluginVerifier.java`、`OfficialPluginPackage.java`、`OfficialPluginCodePayload.java` | 固定可信 ID、Host API、ABI、版本、长度及签名格式 |
| SDK 契约 | `bridge/src/io/github/lengsukq/opaldesk/daemon/plugin/sdk/` | 宿主与插件共享的接口、设置描述；不复制到独立插件 DEX |
| 插件实现 | `plugins/<id>/src/`；IPv6 的 Helper 实现在 `plugins/ipv6/helper/src/` | 实现固定入口及业务功能 |
| 宿主运行时 | `bridge/src/.../plugin/PluginCodeRuntime.java`、`OfficialPluginRuntime.java`、`OfficialPluginStore.java` | 验签后的装载、启停、安装事务与版本管理 |
| 配置权限与存储 | `bridge/src/.../plugin/PluginSettingsPolicy.java`、`PluginConfigStore.java` | 面板白名单、版本绑定与配置校验 |
| UI 目录 | `helper/src/.../plugins/OfficialPluginCatalog.kt` | 名称、下载地址、大小限制、版本及可用状态 |
| 设置渲染 | `helper/src/.../ui/PluginSettingsRenderer.kt` | 根据声明渲染通用设置，分派宿主专用面板 |

流程：官方目录 → 下载签名头及包 → 宿主校验 ID / API / ABI / 版本 / 签名 / 摘要 → 固定入口装载与设置声明校验 → 安装提交 → 插件中心读取配置 → 用户确认启用。

正式模式通过 `InMemoryDexClassLoader` 加载已验证 DEX，要求入口实际来自该加载器并实现对应契约。预览模式可以内置实现。签名代码拥有宿主进程权限，并不运行在第三方安全沙箱中。

## 2. 已注册插件

| ID | Daemon 入口（包名 `io.github.lengsukq.opaldesk.extensions` 下） | SDK | ABI |
| --- | --- | --- | --- |
| `moonlight` | `moonlight.MoonlightExtensionImpl` | `MoonlightExtension` | `arm64-v8a` |
| `ipv6` | `ipv6.Ipv6ExtensionImpl` | `Ipv6Extension` | `any`（无 native） |

IPv6 另有 Helper 入口 `io.github.lengsukq.opaldesk.extensions.ipv6.DdnsProviderImpl`，实现 `shared/plugins/src/.../plugin/sdk/DdnsProviderExtension.java`，由 `DdnsPluginRuntime.kt` 验证并加载同一签名包。DDNS 凭据由宿主管理，不进入通用设置或 Daemon。

每个 Daemon 入口返回 `apiVersion() == 1`，并实现 `settings()`；使用现有 SDK 能力，不让插件自行拼接宿主 UI 或绕过宿主安全检查。新增选项需要由实际业务读取并使用，只有声明不会自动改变运行逻辑。

## 3. 给现有插件注册设置项

在对应 `*ExtensionImpl.java` 的 `settings()` 中返回 `new PluginSettings(List.of(...))`。以下是 IPv6 已有的通用设置示例（修改时复用现有 ID，不要重复添加）：

```java
import io.github.lengsukq.opaldesk.daemon.plugin.sdk.PluginSettings;
import java.util.List;

@Override
public PluginSettings settings() {
    return new PluginSettings(List.of(
        new PluginSettings.Option(
            "pending_limit", PluginSettings.Kind.SELECT,
            "待配对连接上限", "Pending pairing limit",
            "限制尚未认证的公网连接数量", "Limit unauthenticated public connections",
            "4", List.of(
                new PluginSettings.Choice("1", "1", "1"),
                new PluginSettings.Choice("2", "2", "2"),
                new PluginSettings.Choice("3", "3", "3"),
                new PluginSettings.Choice("4", "4", "4")
            ), 0, 0, 0),
        new PluginSettings.Option(
            "invite_minutes", PluginSettings.Kind.SLIDER,
            "配对二维码有效期（分钟）", "Pairing QR lifetime (minutes)",
            "下次开启公网访问时生效", "Applies next time public access starts",
            "5", List.of(), 1, 5, 1)
    ));
}
```

此片段只展示两个通用选项；实际 IPv6 实现还包含专用面板、分组和恢复默认操作，不应将整个现有列表替换成示例。`Ipv6ExtensionImpl.limits(Map<String, String>)` 读取这些值，宿主仍保留硬性安全上限。

| Kind | 用途 | 值与行为 |
| --- | --- | --- |
| `INFO` | 说明文字 | 不保存值 |
| `SECTION` | 分组标题 | 不保存值 |
| `HOST_PANEL` | 宿主专用 UI | 必须同时通过 Daemon 白名单和 Helper 渲染器注册 |
| `SWITCH` | 开关 | 字符串 `true` 或 `false` |
| `SELECT` | 单选 | 默认值和保存值必须在 `Choice.value` 中 |
| `SLIDER` | 整数滑块 | `min`、`max`、`step`；松手提交，拖动期间显示草稿 |
| `INPUT` | 非敏感短文本 | `max` 为最大长度，点击应用提交 |
| `ACTION` | 恢复默认 | 当前只支持 ID `reset_settings`，确认后提交空字符串 |

### 字段约束

- 每个插件最多 16 个选项；ID 使用 `[a-z][a-z0-9_]{0,47}`，同一插件内唯一。发布后应保持稳定。
- 中英文标题必填，各最多 80 字符；说明可空，各最多 300 字符；默认值及输入值最多 256 字符；拒绝 ISO 控制字符。
- `SELECT` 最多 8 个互不重复的值；Choice 的值和中英文标题各最多 48 字符且非空。其他类型不能带 choices。
- `SLIDER` 范围在 -100000 到 100000，min < max，step ≥ 1，范围必须能被 step 整除且不超过 1000 步；值使用规范十进制整数字符串。
- `INPUT` 的 max 为 1–256；禁止将密码、Token、私钥等写入通用配置。

## 4. 注册专用面板

只有现有通用组件不足以表达复杂功能时才使用 `HOST_PANEL`。注册必须同时修改三处：

1. 插件 `settings()` 声明 `Option("panel_id", Kind.HOST_PANEL, ...)`。
2. `PluginSettingsPolicy.java` 的 `PANELS` 为该插件 ID 加入 `panel_id`。不得授权其他插件的面板。
3. `PluginSettingsRenderer.kt` 的 `panelRenderers` 以 `pluginId.optionId` 为键，注册宿主 Compose 函数。函数接收 `(connected, isZh, values)`；连接状态、权限、忙碌状态和会话生命周期仍由宿主管理。

现有白名单：`moonlight.streaming`（串流与配对、详细诊断开关）；`ipv6.public_access`（公网访问及配对二维码）；`ipv6.ddns`（公网开启且在手机主屏时才显示可操作的 DDNS 配置）。未注册面板不可通过宿主声明校验；缺少 UI 渲染器时显示不支持提示。通用设置只需要声明，无须在两个注册表中重复登记。

## 5. 配置与生命周期

- 手机控制台「插件」和 DeX 设置「插件中心」使用同一官方目录及设置渲染逻辑。通用配置修改须在引擎连接、手机主屏可操作且无并行保存时进行。
- Helper 通过 `BridgeClientOfficialPlugins.kt` 读取或修改指定插件 ID、已安装版本、选项 ID 和字符串值，提交后重新读取确认；Daemon 校验值类型及当前安装版本。
- 配置按插件 ID 原子持久化，正式与预览配置隔离。未知字段不生效，失效值回退默认。卸载与重装保留通用设置；恢复默认不清除信任设备或 DDNS 凭据。
- 安装不等于开启串流或公网；更新与卸载使旧声明缓存失效。Moonlight 原生库已加载时须重启引擎后更新或卸载；IPv6 更新前关闭公网访问，卸载不会关闭局域网监听。
- 新设置应明确是立即生效、下次会话生效还是需要重启。不得在每帧投屏或输入路径做额外磁盘、网络或设置解析。

## 6. 新增官方插件 ID

当前没有运行时自注册任意 ID 的机制。新增独立插件需完成宿主适配：

1. 设计稳定 ID、SDK 接口、固定入口、所需权限、资源所有权和释放时机。
2. 在可信 ID、包解析与兼容性策略中显式登记；扩展装载、安装/卸载、状态与设置 IPC、配置策略及测试。默认拒绝未知 ID。
3. 将实现置于独立源码目录，更新 `bridge/build.gradle.kts` 的源集、独立 DEX/native 打包和宿主排除规则；不得将插件业务实现偷偷编入正式宿主。
4. 注册 `OfficialPluginCatalog` 的下载渠道、版本和状态字段、大小限制、安装/更新约束。专用面板按第 4 节注册；普通设置复用通用渲染器。
5. 扩展 `scripts/package-official-plugin.py`、`verify-official-plugin-artifacts.py`、`verify-published-plugins.sh` 与 `.github/workflows/plugins-release.yml` 中的受支持 ID、ABI、资产和发布验证。当前脚本只支持两个已有插件，不能直接传入任意 ID。
6. 补充测试与真机验收；按独立版本发布。新增 SDK 契约不兼容时须提升 Host API 并协调宿主版本，不能静默改变现有契约。

## 7. 版本、签名与发布验收

版本号独立采用 MAJOR.MINOR.PATCH（各段 0–999），编码 `MAJOR * 1000000 + MINOR * 1000 + PATCH`，必须大于 0。修改包内容需提升版本；拒绝降级及同版本不同摘要。

完整打包、生产公钥与签名密钥配置、固定 Release tag 及公开资产验证见 [官方插件 README](README.md)。生产工作流只上传审核产物；维护者确认后发布包与匹配的签名头。主程序正式发布前必须通过公开下载验签门禁。

```bash
# 使用临时密钥验证 SDK、包签名、native 与核心 DEX 隔离
bash scripts/verify-official-plugin-build.sh
# 使用已经安全配置的生产公钥，验证真正公开下载的包
bash scripts/verify-published-plugins.sh
```

第二条命令默认读取仓库中的 `plugins/official-public-key.txt`，并使用正式模式构建出的 `bridge/build/libs/opaldesk.jar`；可追加 `--helper <APK路径>` 验证 APK 内嵌的引擎与公钥。临时密钥不能用于生产发布。

验收重点：合法签名、错误签名/摘要/ID/API/ABI、降级、重复 ID、非法默认值、越权面板、未安装状态、配置读写与恢复默认、安装中断、更新/卸载和重启保护、无主线投屏性能回退。临时密钥的构建测试不等同于真机动态加载与生产发布验收。
