# FKColorOS

面向 ColorOS 17 的 LSPosed 模块，把系统里那些「本该可配却不能配」的行为改成可配。

基于 **libxposed API 102**（现代模块，非 XposedBridge 兼容模式），Kotlin + Jetpack Compose 编写。

> 当前版本 **1.6.2（192）** · 仅适配 arm64-v8a（纯 64 位，V2+V3 签名）· 需要 Android 11+（minSdk 30）· 只在 ColorOS 17 / OnePlus 15 上做过真机验证

---

## 适配环境

| 项 | 值 |
|---|---|
| 系统 | ColorOS 17 |
| 设备 | OnePlus 15（真机验证机） |
| Android | API 37（compileSdk / targetSdk 37） |
| 框架 | LSPosed（libxposed API 102） |
| ABI | arm64-v8a（纯 64 位） |
| 签名 | V2 + V3（V1 / V4 关闭） |
| 构建 | AGP 9.4.1 · Kotlin 2.4.21 · JDK 21 · Compose BOM 2026.09.00 |

模块作用域为十二个宿主，安装后 LSPosed 里会自动预勾选：

```
system                         系统框架（system_server）
com.oplus.metis                流体云
com.android.settings           设置
com.android.launcher           系统桌面
com.coloros.weather2           天气
com.oplus.keyboard             小布输入法
com.android.systemui           系统界面
com.coloros.filemanager        文件管理
com.nearme.instant.platform    快应用服务
com.coloros.assistantscreen    智慧建议（负一屏）
com.heytap.themestore          主题商店
com.oplus.themestore           主题基础服务
```

> `system` 是 libxposed 里 system_server 的作用域名，LSPosed 界面显示为「系统框架」。
> 别和 `android` 搞混——后者是 ChooserActivity 这类系统弹窗进程，勾了不会触发 system_server 侧逻辑。
>
> 两个主题包同源于 themespace 代码但分工不同：`com.heytap.themestore` 是商店本体（会员状态、广告、到期广播），`com.oplus.themestore` 是主题基础服务（资源应用与试用还原的执行端）。会员与去广告只需前者；「试用不过期」要真正挡住到期还原，两者都要在作用域内。

---

## 功能

| 功能 | 作用 | 宿主 |
|---|---|---|
| 流体云替换 / 自定义 | 改写流体云对文本 Intent 的识别结果，替换成自定义目标或自定义内容 | `com.oplus.metis` |
| 拦截安装提示流体云 | 不弹「应用未安装」提示卡；开关内联在「智慧决策服务」主页，不设二级页 | `com.oplus.metis` |
| 无障碍增强 | 绕过设置里对无障碍服务开关的限制，直接写 Secure 表放开指定服务 | `com.android.settings` |
| 桌面长按菜单 | 定制 App 图标长按弹出的菜单项：增删条目、改写深链段与更多菜单 | `com.android.launcher` |
| 隐藏应用四件套 | 双指张开打开隐藏应用 / 多任务显示已隐藏应用 / 彻底隐藏所选应用图标 / 应用列表 | `com.android.launcher` |
| 多任务隐藏小窗应用 | 浮窗任务不出现在最近任务里（需同时勾选系统桌面） | `com.android.launcher` + `system` |
| 天气不外跳浏览器 | 天气 App 里的二级页改为应用内 WebView 打开，不再跳到浏览器 | `com.coloros.weather2` |
| 天气隐藏广告 | 隐藏运营卡片推广位与冷启动开屏广告，保留天气预警标签 | `com.coloros.weather2` |
| 天气隐藏全部运营卡片 | 首页运营卡片区整块不显示 | `com.coloros.weather2` |
| 熄屏挂机 | 电源键触发假熄屏，应用继续运行，再按一次即可回来；不写系统设置、不留后台服务 | `system` |
| 自动亮度暗环境提升 | 环境光低于上限时适度提高屏幕亮度，四个参数可调（提升强度 / 低亮度补偿 / 生效上限 / 结果上限），改动即时生效；接近上限平滑收敛、达到上限完全原生行为；同时跳过 ColorOS 自带的暗环境降亮度 | `system` |
| 解锁 App 亮度限制 | 解除视频 / 短视频类 App 的单独降亮度、支付 / 出行类窗口亮度上限与全局亮度上限；改配置开关位而非算法，关掉即按原值快照还原 | `system` |
| 浮窗（小窗）增强 | 数量上限 / 关闭后隐藏 / 贴边挂机 / 贴边静音 / 白色竖条 / 横屏比例 / 贴边位置与最大尺寸 | `system` |
| 小布输入法 · 模糊与四方向滑动 | 强制液态玻璃模糊；按键上 / 下 / 左 / 右滑动触发 25 种编辑动作，26 键与九宫格独立配置触发距离 | `com.oplus.keyboard` |
| 锁屏通知下移 | 锁屏通知整体下移 0–40dp，覆盖静止 / 拖拽 / 展开 / 收起四种状态 | `com.android.systemui` |
| 通知图标跟随桌面主题 | 状态栏、通知面板行、锁屏卡片与胶囊、AOD 的通知图标改用桌面主题图标，支持换主题刷新与灰度着色修正 | `com.android.systemui` |
| 文件管理 | 隐藏文件选择页的安全访问提示；选文件改走 MT 管理器或原生选择器 | `com.coloros.filemanager` + `system` |
| 主题商店 · 会员 | 会员状态、会员资源与会员价格按已开通处理（需已登录账号），不涉及订单与支付 | `com.heytap.themestore` |
| 主题商店 · 去广告 | 屏蔽启动开屏广告、首页横幅与信息流广告卡片 | `com.heytap.themestore` |
| 主题商店 · 试用不过期 | 试用主题、字体到期后不自动还原（客户端侧拦截到期还原） | `com.heytap.themestore` + `com.oplus.themestore` |
| 快应用服务 | 快递查询不跳小程序，在快应用内直接完成 | `com.nearme.instant.platform` + `com.android.launcher` + `com.coloros.assistantscreen` |

每个开关独立，关闭即完全不动宿主行为。宿主侧只做「类存在才安装 hook」的自适应判断，所以系统小版本更新导致某个类消失时，对应 hook 会自己跳过，不会连累其他功能。

功能树里「系统框架」「系统界面」「浮窗」「快应用服务」「主题商店」是独立顶层节点；「系统界面」页同时放锁屏通知下移与通知图标主题化（旧名「锁屏」已随功能范围扩大而改名），天气页把净化与不外跳合并为一页三开关，小布输入法页把模糊与四方向滑动快捷键合并为一页。

### 实现取向

所有 hook 都在目标应用的进程内完成，不常驻后台、不起服务、不联网。反射调用统一走 `Reflect`，遇到方法声明在父类的情况用 `findMethodDeep` / `callDeep`——这一点上踩过静默失效的坑，相关约定写在代码注释里。

各功能的 hook 点、签名与方法体反汇编实证见 `docs/` 下对应文档。

---

## 安装

1. 设备已 root 并装好 LSPosed
2. 安装 `FKColorOS_v1.6.1_release.apk`（debug 版为 `FKColorOS_v{versionName}_debug.apk`）
3. LSPosed 里启用模块，确认作用域已勾选上表十二个宿主
4. 重启作用域内应用（改设置类功能建议直接重启设备）

> debug 与 release 签名不同，互相覆盖安装会失败，需先卸载。

装好后打开 App，底部五个页签（其他 / 功能 / 主页 / 日志 / 设置）。功能树里每个节点对应上面一个宿主应用，点进去是各自开关。（日志页当前为占位，日志统一投递到 LSPosed 日志页，见下节。）

---

## 构建

```bash
git clone https://github.com/Mubai-meng/FKColorOS.git
cd FKColorOS
./gradlew :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/FKColorOS_v{versionName}_debug.apk`；正式版走 `:app:assembleRelease`，输出为 `app/build/outputs/apk/release/FKColorOS_v{versionName}_release.apk`。

构建前需要自备两样东西（都不在仓库里）：

- **`local.properties`** — 指向本机 SDK：`sdk.dir=/path/to/android-sdk`
- **`keystore/keystore.properties`** — 签名信息，四个键：`storeFile` / `storePassword` / `keyAlias` / `keyPassword`；对应的 `.jks` 放同目录（本机把这套放好即可，CI 走 Secrets 还原，见下节）

版本号只从 `app/version.properties` 读取（`versionCode` / `versionName`），构建脚本不再自增；发版时手工改这两项即可。这样产物名与版本稳定，UP-TO-DATE 判定才有效。

签名方案为 **V2 + V3 双方案**（V1 / V4 关闭）。AGP 9 下签名开关必须走 variant API——DSL `signingConfigs { }` 里的 `enableV2Signing` / `enableV3Signing` 不再作用于实际签名（实测只出了 V3）；V1 依赖 SHA-1，本机 JDK 安全策略已禁。minSdk 30 已覆盖全部目标设备。

正式版启用 R8 + 字符串混淆 + 资源压缩，产物为单个 `classes.dex`；必须保留 `MainHook` 类名，因为 libxposed 按 `java_init.list` 里的硬编码名称反射加载入口。debug 包的 dex 走 DEFLATE 压缩（68.33 MB → 17.37 MB，详见 `docs/构建体积分析与优化.md`）。

---

## 持续集成（手动工作流）

`.github/workflows/` 下有三个**只支持手动触发**的工作流，入口都是「Actions → 左侧选工作流 → Run workflow」：

| 工作流 | 用途 | 构建链路 | 产物 |
|---|---|---|---|
| `debug` | 调试：验证代码能编译、能在真机跑起来 | `assembleDebug`（不混淆、不缩资源） | Actions 产物 `FKColorOS-debug-<ver>` |
| `beta` | 测试版：给测试者真机验证 | `assembleRelease`（与正式版同链路），版本名强制加 `-beta<n>` | Actions 产物，可选 GitHub Pre-release |
| `release` | 正式发布 | `assembleRelease` | Actions 产物，可选 GitHub 正式 Release（默认存 draft） |

三个工作流都只做 CI 构建，**不自动提交、不改仓库里的版本号**：beta 的 `-beta<n>` 后缀只改 runner 上的工作副本；正式版发布前仍需手工改 `app/version.properties` 的 `versionCode` / `versionName`（`release` 会拒绝带 `-beta` 的版本名）。

### 签名密钥配置

仓库里**没有**签名密钥（`keystore/` 整个目录被 `.gitignore` 忽略，`.jks` 与 `keystore.properties` 都不入库）。CI 用的密钥放在仓库 Secrets，共四项：

| Secret | 内容 |
|---|---|
| `SIGNING_KEYSTORE_BASE64` | `base64 -w0 guanhaoyun.jks` 的单行结果 |
| `SIGNING_STORE_PASSWORD` | keystore 口令 |
| `SIGNING_KEY_ALIAS` | key 别名 |
| `SIGNING_KEY_PASSWORD` | key 口令 |

工作流在构建前才把这四项还原成 `keystore/guanhaoyun.jks` + `keystore/keystore.properties`（`umask 077`，只存在于 runner 工作区），构建结束后随 runner 销毁；凭证不会出现在日志里。任一 Secret 缺失则第一步直接失败并给出缺项名称，不会拿假签名硬编。

签名与本地完全一致（V2 + V3，同一密钥），CI 产物可直接覆盖安装本地构建的正式版。

---

## 日志

日志只有一个去处：**LSPosed 框架日志**（日志页里筛 `FKColorOS` 标签）。模块内不再落盘、不再写 MediaStore，也就没有需要自己清理的历史文件。

级别由「设置 → 启用详细日志」控制：关闭时只放行 `ERROR` 且不进入字符串拼接（热路径零开销），开启时输出全部级别。排查问题先打开它，复现后到 LSPosed 日志页取。

注意：App 自身的进程里没有框架日志通道，那里的日志退回 `logcat`。若 LSPosed 日志页里一条模块日志都没有，通常是模块安装记录里的 APK 路径失效导致代码压根没加载——关闭再打开模块开关、必要时重装并重启即可。

---

## 项目结构

```
app/src/main/java/com/fr/colorostools/
├── hook/
│   ├── MainHook.kt          分发入口（onSystemServerStarting / onPackageLoaded）
│   ├── HookEnv.kt           进程环境、context 绑定、设置读取
│   ├── hookers/             各功能 Hooker，一个 object 一个功能
│   └── scopes/              按宿主分包的功能模块（如 opluskeyboard）
├── ref/Reflect.kt           反射工具
├── utils/LogUtils.kt        日志（唯一通道 = LSPosed 框架日志）
└── ui/compose/              Compose UI，页签 + 功能树 + 作用域门禁
  ├── icons/                 43 个手写 ImageVector（替代 material-icons-extended）
  └── scopes/apps/           每个宿主一个功能页
hidden-api-stub/             隐藏 API 编译桩
docs/                        各功能的逆向分析与方案评估
tools/icon-extract/          从 extended AAR 字节码机械还原图标路径
tools/clean_lsposed_db.py    LSPosed 库脏条目清理（默认只体检）
```

新增功能的标准落位：`hookers/HookXxx.kt` 写 hook → `MainHook` 加分发 → App 设置项写 remote prefs → `scopes/apps/HookXxxPage.kt` 做页面 → `ScopePageRegistry` 注册 → `scope.list` 补宿主。细节见 `docs/` 下的方案文档。

---

## 说明

- 本模块修改的是系统与系统应用行为，**刷机 / 系统升级后可能失效**，不保证跨版本可用
- 不同机型、不同 ROM 分支上的类名与方法签名可能不同，只保证上表环境
- 仅供个人设备定制使用。因使用本模块造成的设备异常、数据丢失，自行承担
- 仓库不含签名密钥，`keystore/`、`local.properties`、构建产物均已忽略

## License

未附带开源许可证。源码公开供参考，保留所有权利。
