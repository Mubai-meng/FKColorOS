# FKColorOS 更新日志

## v1.6.6 · 2026-12-29

版本号 1.6.6（196），纯 64 位（arm64-v8a），签名方案 V2 + V3。**修复小布识屏在拨号、主题商店等系统界面仍被拒绝的问题。**

### 修复

- **小布识屏在部分系统界面不可用**：小布识屏 17.7.16 在应用白名单之前新增 `BlackCheckHandler` 名单层，其功能黑名单直接读 APK 内 `assets/default_blacklist.json`，`type=1` 的应用会被 `DirectEntranceHandler.checkBlack` 整体拒绝。拨号 `com.android.contacts`、主题商店 `com.heytap.themestore` 等系统应用都在预制名单里，原有「清空 `ConfigTextASFileReader` 名单」覆盖不到这一层，日志表现为 `DirectEntranceHandler: blacklistCheck false` 后直接结束。新增两个钩子拦截 `BlackCheckHandler.getFunctionBlackList / getGestureBlackList` 入口，按 `needIntercept=false` 重建每个应用的名单结果；分享页、分屏/悬浮窗、小游戏、游戏模式等其它判定保持原生，系统界面与桌面仍由「允许在系统界面与桌面识屏」开关控制。

## v1.6.5 · 2026-12-29

版本号 1.6.5（195），纯 64 位（arm64-v8a），签名方案 V2 + V3。**适配智慧决策服务 17.33.462 / 文件管理 17.17.0：修复自定义流体云与隐藏安全访问提示；新增分享面板一加互传图标适配。**

### 新增

- **分享面板：一加互传图标跟随系统**：`com.android.intentresolver` 的 `OplusResolverRecyclerAdapter` 会把 `com.coloros.oshare` 条目单独识别为 `TYPE_OSHARE`，并显示固定的 `COUILottieOShareLogo`（`raw/anim_oshare_logo`，白色圆角底 + 蓝色 logo，无 night 变体）；`com.coloros.oshare` 自身的 `ic_launcher` 也只是 `res/S5.png` 固定位图，所以分享面板里的「一加互传」不会跟随系统圆角或深色模式。新增 `SharePanelIconHook` 在该条目绑定完成后隐藏 Lottie、显示普通 `RoundedRectImageView`，优先复用系统 `mBitmapIcon` 的 alpha/圆角/阴影形状，重绘 #2B2B2B/白色底与蓝色 OShare 官方矢量 logo；取不到 base 时按桌面 `smooth_corner / 150` 与 `smooth_weight` 同口径在 Bitmap 层预先裁出圆角（深色底 #2B2B2B 与其他图标一致）；Bitmap 按尺寸、夜间模式与圆角值缓存，不挂绘制钩子、不启动定时任务。还兜住 `OplusResolverRecyclerAdapter$$ExternalSyntheticLambda0#accept` 的异步回调，避免 `getOrLoadItem` 二次 `setImageBitmap` 把图标覆盖回白色原图；夜间判断同时参考应用/系统 Configuration、`Settings.Secure[ui_night_mode]` 与 `UiModeManager`。功能入口在「分享面板」页，宿主作用域 `com.android.intentresolver`。
- **分享面板：蓝牙图标跟随深色模式**：蓝牙分享目标使用固定 `bt_app_ic.png`（蓝色底 + 白色蓝牙）。新增 `OplusLoadIconTask#loadItemForResolveInfo` 后置处理，在夜间模式下把蓝色底重绘为 `#2B2B2B`、保留白色图形与 alpha 圆角/阴影。
- **分享面板：图标形状统一**：同样在 `OplusLoadIconTask#loadItemForResolveInfo` 处理普通应用图标，并在 `OplusResolverRecyclerAdapter` 的「更多」TYPE_MORE 图标上补一次处理，按系统 `smooth_corner` / `smooth_weight` 统一圆角形状。以上两个功能由分享面板页面的两个独立开关控制。

### 修复

- **文件管理「隐藏安全访问提示」17.17.0 失效**：判定/挂载方法从 `w35#n(ViewGroup, FragmentActivity, m33)V` 迁到 `kl1#e(ViewGroup, FragmentActivity, x53)V`，其内部包名解析从 `dw3.e(FragmentActivity)String` 迁到 **`sy3.e(FragmentActivity)String`**（全 APK 仅 `kl1#e` 调 `sy3.e` 两次，已 xref 核实）。主锚点改为候选类列表 `sy3`/`dw3` 中按 `(FragmentActivity)String` 形状命中，返回 null 让宿主走「隐藏容器 + 高度回调 0」分支；`kl1#e` 的布局修正照常执行。旧 helper 类 `sp.d`/`hn.d`/`in.d`/`jn.d` 在 17.17.0 已不存在。
- **自定义流体云（智慧决策服务 17.33.462）失效**：Kotlin 运行时被 R8 重打包进 `com.oplus.sdp.*`，`COROUTINE_SUSPENDED` 所在枚举从 `kotlin.coroutines.intrinsics.CoroutineSingletons` 变为 **`com.oplus.sdp.cm0.a`**，`suspendedSentinel()` 找不到哨兵 ⇒ `tryHijack` 直接放弃劫持。现按候选类名依次解析（标准类 → `com.oplus.sdp.cm0.a`），并加 DexKit 按 `"COROUTINE_SUSPENDED"` 枚举常量名兜底；`Repository#obtainKouLingData` 的续体参数也从 `kotlin.coroutines.Continuation` 变为 **`com.oplus.sdp.bm0.f`**，形状匹配已显式兼容。

### 已核验仍然有效（无需改动）

- 智慧决策服务 17.33.462：`CommandHandler#checkValidity(ServiceKouLingLinkVo, TextContent)Z`、`DeepLinkData#parseIntent(Context)`、`CardManager#send(Context, MetisData)V` 及调用链均未变；`ServiceKouLingLinkVo` 24 参构造、`PlatformBeen(appName/appPackage)`、`RegularInfo.copy(...)`、`PkgInfo(String,boolean)`、`CardIcon(String,String)` 字段/签名一致；`install_card_context` / `install_card_title` / `bt_text_install` / `bt_text_install_retry` 资源键均存在。
- 文件管理 17.17.0：`kl1#e` 的关闭分支仍是 `setVisibility(GONE)` + `heightCallback.invoke(0)`；两个选择页（`PickerRecentFragment#initView`、`ga5#initView`）仍经 `kl1.e` 进入。

## v1.6.4 · 2026-12-10

版本号 1.6.4（194），纯 64 位（arm64-v8a），签名方案 V2 + V3。**ColorOS 17.0.2.301 适配：重定位失效锤点，并修复「隐藏安全访问提示」与「通知图标跟随桌面主题」两个回归。**

### 修复

- **文件管理「隐藏安全访问提示」重新生效且不再破坏布局**。17.14.2 把判定与挂载/布局合并成了 `w35#n(ViewGroup, FragmentActivity, m33)V`：它在 `show == false` 时先 `container.setVisibility(GONE)` 再 `heightCallback.invoke(0)`（高度归 0 ⇒ 列表 top inset 重置），然后才 return。上一版把整个方法体跳掉，inset 重置跟着没跑，导致列表被顶偏、滑不动。现改为掐它的上游纯取值方法 `dw3.e(FragmentActivity)String`（全 APK 仅 `w35#n` 调它两次，无副作用）返回 null，宿主自己走「隐藏 + inset 归零」分支，**布局修正照常执行**。旧形状路径保留作兵底。
- **通知图标形状不跟随桌面设置（部分应用仍为方形）**。根因有两层：
  1. `UxIconPackageManagerExt#loadItemIcon` 内部三条分支，**没装图标包时走 `OplusThemeHelper#getDrawable`**，它按系统「图标形状 / 圆角大小」渲染。早期用 `IOplusThemeManager#supportUxIcon` 预判，而它只回答「**图标包**是否覆盖该应用」，没装图标包时恒为 false ⇒ 整个 `loadItemIcon` 被跳过，拿到的是未应用形状的图（MT 管理器即如此）。现已去掉该预判，直接调 `loadItemIcon`。
  2. 圆角换算量纲错了：桌面 `tqb#e` 调 `v7c.d(150, 150, getMDefaultCorner())`，`smooth_corner`（默认 30）与基准 **150 同量纲**，比例 = 20%。旧实现按 `cornerDp × (iconSizeDp / 60f)` 算，70px 图标只得 10px 圆角（14%），视觉上仍是方形。现改为 `width × (corner / 150)`。
  3. 圆角原先切在整块画布上，而内容只占 `CONTENT_RATIO`（90%），圆角落在透明区、实际可见圆角偏小。现改为**先裁透明边、在内容自身边界上切圆角**，再居中铺回。
- **状态栏图标「瞬间正常、随即变方」**。宿主 `StatusBarIconView#updateDrawable(boolean)` 先调 `StatusBarIconControllerExImpl#updateStatusBarIconDrawable(...)`：`preloadedIcon != null` 时返回 false（交回 `getIcon`，我们的图生效）；否则 `launch { SharedIconManager.getSharedStatusBarIcon(...) → iconView.updateDrawable(原图) }` 并返回 true，**完全绕过 `getIcon`**。时序即「首帧圆角图 → 宿主异步盖回原图」。新增通道 hook 该方法，命中时自己装圆角图并返回 true，短路宿主的异步覆盖。
- **分组折叠态图标变方**。`onContentUpdated` / `resolveHeaderViews` / `updateIconColor` 只在特定时机回调，折叠那一次重设不一定经过它们。新增底层通道 hook `com.android.internal.widget.CachingIconView#setImageDrawable`——所有通知行（折叠子行 / 展开 / 悬浮 / 锁屏）的最终设图出口，沿视图树反查包名，`ThreadLocal` 防重入。
- **通知图标：`image_icon_tag` 未同步**。宿主 `ImageTransformState#initFrom` 把 `mIcon` 读成 `iconView.getTag(image_icon_tag)`，`sameAs()` 再用 `Icon.sameAs` 判等决定折叠动画能否复用 View。tag 为空或不一致 ⇒ 恒 false ⇒ 强制 crossfade 重建。三处换图点（通知行 / 锁屏行 / 胶囊）已统一封装 `applyThemeIcon()` 同步 tag。
- **「重新优化 Dex」必然全部失败**。`optimizeApps(null, ...)` 传的 controller 为 null，`controller?.performDexOptMode(pack) == true` 恒 false；且 `IPackageServiceController` 等 7 个 AIDL **全仓库只有调用方、没有宿主侧实现**。改为走 root shell `cmd package compile -m speed -f <pkg>`，用退出码判成败。
- **截屏：App 侧 hook 是「假成功」**。旧实现挂 `OplusScreenCapture$ScreenshotHardwareBuffer#containsSecureLayers()`，17.11.8 已删除该方法，但同名类在 **oplus-framework.jar** 里，于是 `Class.forName` 仍成功、钩子照装、日志打「已挂」而 App 不调用。改为拦 `org.json.JSONObject#getBoolean(String)`，仅当 key 为 `window_secure` 时返回 false。
- **USB 调试磁贴的兜底锤点是死代码**：`UsbDebugHook` 把兜底写成 `com.android.server.wm.PhoneWindowManager`（该 FQN 任何版本都不存在，AOSP 在 `server.policy`）。已改正。
- **主题商店 17.20.9 两处失效**：自有开屏判定 `ad.self.f#M` 迁到 `ad.self.d#f(Context,SplashDto)Z`；试用还原执行体从混淆名 `nd.s` 整类迁到未混淆的 `com.nearme.themespace.resourcemanager.apply.atom.manager.v`，且 `e0()` 变成 4 参。
- **桌面 17.6.3 多任务隐藏小窗失效**：过滤类混淆名 `jn7` → `lo7`（`b(II,GroupedTaskInfo,ArrayList)Z` 签名未变）。

### 已核验仍然有效（无需改动）

- system_server：WMS `getDisableSecureWindows`/`mDisableSecureWindows`/`refreshSecureSurfaceState`（真机 `dumpsys window` 实测为 `true`）、`policy.PhoneWindowManager#powerPress`、`PowerManagerService#getScreenOffTimeoutLocked`、`AutomaticBrightnessController#calculateAmbientLux`、`FlexibleWindowManagerService`/`FloatHandle*`（均在 **oplus-services.jar**）、`OplusDefaultAppPolicyManager`。
- 应用侧：metis 全部 `textintent.*`（`checkValidity`/`parseIntent` 未变）、小布输入法 `base.util.f#b/c` + `base.data.o`（形状校验命中）、小布识屏三个类与方法、桌面 `ShortcutDataBuilder`/`COUIPopupListWindowContainer`/`OplusAppFilter`、SystemUI 锁屏两条 padding 与通知图标 8 条通道的方法名、天气三个类与方法、主题商店 `VipUserDto` getter 与 `ThemeTrialExpireReceiver`、软件商店未混淆的 `com.nearme.thor.*`（DexKit 形状已自动定位到 `a.a.a.dz4`/`a.a.a.v05`）。
- framework：`UxIconPackageManagerExt` 在 **oplus-framework.jar**（不在 framework.jar），构造器 `(PackageManager, Context)` 与 `loadItemIcon(PackageItemInfo, ApplicationInfo, Z)` 签名未变；`loadItemIconWithoutEdit` 是 4 参，代码按 3 参找会落空（仅影响兜底，主路径可用）。

### 排查手法（归档）

- 模块日志只走 LSPosed 框架日志，**不在 logcat** ⇒ LogFox 抓不到，直接读 `/data/adb/lspd/log/modules_*.log`。
- 「日志显示已挂」不等于生效：必须确认该类在**宿主 APK** 里存在，而不是只被 framework 的同名类满足。
- `services.jar` / `oplus-services.jar` / `oplus-framework.jar` / `framework.jar` 会被判 `NOT_APK`：复制到可写目录后注入一份最小 APK 的二进制 `AndroidManifest.xml` 即可正常检索。

## v1.6.2 · 2026-11-29

版本号 1.6.2（192），纯 64 位（arm64-v8a），签名方案 V2 + V3。**修复文件管理「隐藏安全访问提示」在新版宿主上失效，并把定位改成版本通用。**

### 修复

- **文件管理 17.12.4 上「隐藏安全访问提示」失效**：宿主把安全访问提示卡片的 helper 类从 `hn.d` 换成了 `sp.d`，候选表里没有它 ⇒ 形状校验一个都不命中 ⇒ `install()` 只留一条 WARN 就返回。判定方法本身**没变**：仍是 `sp.d#l(FragmentActivity, boolean) -> boolean`，方法体仍打 `shouldShowCard=` 日志（tag `PickerSecureAccessHelper`），全 APK（5 dex / 39,150 类）里该形状仍唯一，卡片工厂 `c(ViewGroup, FragmentActivity, boolean, o10.l)` 仍与它同类、返回 `tp.d extends FrameLayout`，两个 Picker 页（分类 / 最近）也仍只经由 `c()` 调 `l()`。

### 改动

- 定位从「候选类名 + 形状校验」两层改为**三级**：① 已知版本类名候选（`sp.d` 新版在前）→ ② DexKit 按方法体内 `shouldShowCard=` 指纹串 + 返回 boolean 定位 → ③ DexKit 按全 APK 唯一的 `(FragmentActivity, boolean)Z` 形状定位（多义时用「同类带卡片工厂」唯一化，仍不唯一则放弃，宁可不装也不乱挂）。
- ②③ 只在 ① 全不中时触发，且跑在独立后台线程（`fkcoloros-fm-locate`）：已知版本零额外开销，未知版本也不会拖慢文件管理器冷启动（同步跑 DexKit 要为 36 MB dex 建索引，几百毫秒）。
- 钩子装不上由 WARN 改回 ERROR（真故障），安装日志带上「定位来源」，排查时一眼能看出走的是类名还是 DexKit。
- 方案与实证记录：`docs/文件管理-隐藏安全访问提示-适配与版本通用性.md`。

## v1.6.1 · 2026-11-28

版本号 1.6.1（191），纯 64 位（arm64-v8a），签名方案 V2 + V3。**仅日志语义与诊断额度修正，无功能行为变化。**

### 修复

- **日志级别语义被滥用**：`diag()` / `note()` / `diagnose()` / `install()` 全部走 `ERROR`，本意是「关掉详细日志也能看见」，代价是正常命中信息把 LSPosed 日志页刷成一片红，真故障被淹没。实测一份日志 52 条 `E` 里**没有一条是错误**（9 条 install + 2 条 selfcheck + 6 条 diagnose + 33 条命中诊断 + 2 条锚点）。
- **诊断额度保护实际失效**：`DIAG_TOTAL_LIMIT = 30` 是**全局**计数，一条常驻通知（`com.fr.husi`）在 4 秒内刷了 25 次命中就把额度吃光，之后真出问题一条诊断都没有；且 `note()` 不计入该计数，日志里会出现 `[30]` 后紧跟无编号行，看起来像错乱。

### 改动

- 新增 `LogUtils.anchor(tag, method, msg)`：**WARN 级 + 强制输出**（详细日志关着也一定可见）。注入锚点（十宿主的「宿主命中」、`install` 汇总、首个命中、自检开始）统一走它，不再占用 ERROR。
- **ERROR 只留给真故障**：钩子装不上、反射失败、宿主类不存在、异常兜底。
- `diag()` / `diagnose()` 五段 / selfcheck 两条 / 新增 `installNote()` → 全部降到 **INFO**。
- `diag()` 加 `diagSeen` 去重（key = `通道|包名`），去重放在额度自增**之前**，重复命中不再消耗额度。
- 8 个 `hookXxx()` 改为返回通道名，`install()` 汇总成**一条**锚点：`安装完成（开关=true）：通道 源头+状态栏+通知行+重解析+着色还原+锁屏+胶囊+着色修正` —— 装没装上一条就够，不用 8 条。
- 额度未用尽时 `diag()` 仍是 `inline` + lambda 参数，消息字符串只在真要输出时才构造。

### 已知

- `apksigner verify` 默认按 minSdk=30 只验 V3，会显示 `v2=false`；加 `--min-sdk-version 24 --max-sdk-version 29` 可见 `v2=true` 且 `v3=true`。双方案真实写入，非签名缺失。

## v1.6.0 · 2026-11-25

自 v1.5.6 起的累积更新（中间 1.5.7～1.5.18 为开发版本）。版本号 1.6.0（190），纯 64 位（arm64-v8a），签名方案 V2 + V3。

### 新增功能

#### 通知图标跟随桌面主题（`com.android.systemui`）

- 状态栏、通知面板行、锁屏卡片、锁屏胶囊、AOD 五处通知图标改用桌面主题图标，与「锁屏通知下移」同页；该页随之由「锁屏」更名为「系统界面」
- 取图唯一入口 `UxIconPackageManagerExt#loadItemIcon(PackageItemInfo, ApplicationInfo, boolean)`，首参 `ActivityInfo.icon` 为 0 时补 `appInfo.icon`，否则 `loadUxIcon` 遇 `resId==0` 直接返回 null（这是早期只命中 systemui 的根因）
- 四条独立取图路径分别挂：`StatusBarIconView#getIcon`（命中即短路，不调 `chain.proceed`，省掉宿主每帧解码与缩放）、`NotificationHeaderViewWrapper#onContentUpdated`（proceed 后改 `mIcon`，图由 RemoteViews 渲染，改 `smallIcon` 无效）、锁屏胶囊 `CapsuleNotificationDataController` 与 AOD `NotificationLayout`（钩 `NotificationListener#onNotificationPosted` 改源 `mSmallIcon`）
- 面板行每个 View 独立 `ThemeIconDrawable`（位图共享），避免颜色滤镜互相污染；着色另挂 `updateStatusBarIconGrayScale` → `setIsIconColorable(false)`
- 三层缓存：配置快照 300ms → 位图 LRU 4MiB → 失败 LRU 8s TTL；`itemInfoCache`（LRU128 / 60s）避免换主题时产生每包两次跨进程 binder 的续航尖峰
- 不写 extras `oplus_smallicon_use_app_icon`：该键会被 `OplusNotificationEntryExImpl#useAppIconForSmallIcon()` 缓存并让面板走 APK 原始图标覆盖

#### 拦截安装提示流体云（`com.oplus.metis`）

- 新增 `FluidCloudInstallCardHook`，挂 `CardManager#send(Context, MetisData)V`（全项目唯一出口），只掐安装提示卡，不影响其他流体云
- 三条判据 **OR**：卡片副标题 / 标题模板 / 按钮文案 `install`、`install_retry`；顺序按代价排列（副标题 → 标题 → 按钮），命中即返回。曾验证写成 AND 会全部漏判
- 开关内联在「智慧决策服务」主页，不设二级页

#### 解锁 App 亮度限制（`system`）

- 解除视频 / 短视频类 App 的单独降亮度、支付 / 出行类窗口亮度上限（~600nit）与白名单外全局亮度上限（~1200nit）
- 改配置对象的开关位与动态 nit 快照，而不是 hook 每个消费算法：等价于把 XML 里的 `<switch>` 写成 0，是系统自己认的关断语义
- 按子对象身份记原值快照（`IdentityHashMap`），关掉开关立即写回；RUS 云端重载后会自愈重放，面板峰值拿不到时跳过全部 nit 改动
- 自动亮度参数（阈值 / 增益等）改为热更新，无需重启 system_server

#### 小布输入法 v2.0.0（`com.oplus.keyboard`）

- 滑动快捷键从下滑扩为四方向（下滑 / 上滑 / 左滑 / 右滑），下滑键名不带后缀以兼容 v1.x 旧配置
- 新增 13 项特殊键、大小写切换动作、按方向独立触发距离（48→200），适配 1.9.18 / 1.8.35 双面板 Variant
- 设置页逐项对齐上游，子页由 4 个收敛为 2 个（「其它按键」并入 26 键 / 九宫格页）

### 改进与修复

- **亮度限制并发竞态**：9 张 `IdentityHashMap` 快照表被 hook 回调线程与 watcher 线程同时读写，可能抛 `ConcurrentModificationException` 或写坏桶链，表现为「关掉开关后配置还原不回去」。加 `snapLock` 覆盖写入与遍历；不换 `ConcurrentHashMap`（按 equals 归并会把 A 对象的原值写到 B 上）
- **小布标签布局错位**：26 键与九宫格常复用同一视图且宽高相同，缓存原先只比宽高，导致九宫格用 26 键坐标画标签；`labelT9` 参与缓存有效性判定并在切布局 / reset 时复位
- **滑动配置热路径**：`SwipeConfig.load()` 加 1s TTL + 显式失效（原为每帧全量 prefs 读，约 3.6 万次/秒）；标签文本预计算（原为每帧 1560～2040 个临时字符串）；预览气泡按「键 + 方向」去重，取消回调使用正确的 handler
- **续航相关**：亮度限制 watcher 关空闲后转 30s 长睡、自愈周期 30 → 300 轮；自动亮度 `boost()` 改参数快照，热路径只读一个引用；模糊半径改 1s TTL 缓存（原为只在 install 读一次，改滑条需重启键盘）
- **hook 查找缓存**：键盘方法形状查找命中时同步清理负缓存（同名不同源的类曾误伤），`reset()` 补齐 `methodShapeCache.clear()`

### 体积与构建

- 移除 `material-icons-extended`（dex 内实测约 19.1 MB），改为 `material-icons-core` + `ui/icons/` 下 43 个手写 ImageVector；新增 `tools/icon-extract/` 从 extended AAR 字节码机械还原路径，不手抄 SVG
- 移除源码零引用的 `coil-compose` / `coil-network-okhttp` / `markwon-html` / `markwon-image` / `kotlinx-protobuf` / `spiderman`，删除 4 个废弃 Lottie 资源
- dex 改走 DEFLATE 压缩；debug 包 68.33 MB → 17.37 MB（−74.6%），release 包同享压缩。完整 A/B 数据与 dexsql 统计口径更正见 `docs/构建体积分析与优化.md`
- 版本号改回只读 `app/version.properties`，构建期不再自增；签名由 V2-only 改为 V2 + V3（variant API）
- 新增 `tools/clean_lsposed_db.py`：清理旧包名 `com.FuckColorOS` 遗留的 LSPosed 库脏条目，默认只体检，`--apply` 才删，删前设备内备份

### 文档

- 新增 `docs/项目实证总览-归档.md`、`docs/桌面主题图标-移植方案与实证.md`、`docs/构建体积分析与优化.md`；`docs/流体云移植-方案评估.md` 补齐安装提示卡实证

### 升级说明

- 与 v1.5.6 同一签名密钥，可直接覆盖安装（签名方案由 V2-only 变为 V2 + V3）；从 debug 版换 release 版仍需先卸载
- 安装包名称：`FKColorOS_v1.6.0_release.apk`
- 新增 `system` / `com.android.systemui` 挂点，安装后建议**完整重启一次手机**，让 system_server 与系统界面重新装载
- 验证状态：通知图标五通道在 1.5.17 开发版已真机逐项确认命中且日志无异常；1.6.0 汇总版本待真机复验（重点：状态栏图标尺寸、换主题后刷新、日志 30 条上限）。换主题后已存在的通知不会自动刷新图标
- 新增功能均为独立开关，关闭即完全不动宿主行为

---

## v1.5.6 · 2026-11-21

自 v1.5.5 起的累积更新。版本号 1.5.6（177），64 位（arm64-v8a），仅 V2 签名。

### 新增功能

#### USB 调试磁贴（`system`）

- 「其他 → 模块内置磁贴列表」新增「USB 调试」，下拉控制中心一键开关；状态直接读系统状态位，与开发者选项里的开关始终一致
- 实证 ColorOS 17 只有 `Settings.Global["adb_enabled"]` 一个写入点：设置页 `OplusAdbPreferenceController#writeAdbSetting` 整个方法体只有一句 putInt；系统侧 `AdbService$AdbSettingsObserver#onChange` → `setAdbEnabled(Z,B)` → `startAdbd()` / `stopAdbd()` 自动完成启停与持久化。不 hook `UsbDeviceManager`、不调 `IAdbManager`
- 写需要 `WRITE_SECURE_SETTINGS`，模块 App 拿不到 ⇒ 磁贴发定向广播（`setPackage("android")`），`AdbService#<init>` 的 after 钩子取系统 Context 代写
- 读不需要桥接：`ADB_ENABLED` 带 `@Settings$Readable`、进 `NameValueCache.mReadableFields` 白名单，普通 App 直接 `Settings.Global.getInt` 即可，无镜像 key、无 ContentObserver
- 广播加签名级权限 `com.fr.colorostools.permission.TILE_CONTROL`：否则任意应用都能发一条打开 USB 调试，配已授权的 adb key 即是提权通道
- 点击后 600ms 回读自校验，未生效则 Toast 提示需重启（钩子在 system_server，装机后不重启不生效）；接收器注册失败隔 3 秒重试、最多 5 次，`AdbService` 缺失时退回 `PhoneWindowManager#init` 取 Context

### 改进与修复

#### 弹层被键盘压扁（miuix 线）

- 新增 `MiuixDialogScrollBody`：正文可滚动、底部操作行固定。根因是 miuix `DialogContentLayout` 底对齐且正文不滚动，键盘弹出后可用高度只剩「屏幕 − 键盘」，固定高度子项被逐项压成 0 高度，靠后的输入框与按钮读不到也点不到
- 取色对话框 SV 面板从 360:288 宽高比改为固定 216dp 高，弹层不再被顶出屏幕顶部，渐变条与十六进制输入框可同屏

#### 应用选择对话框

- 排序与筛选收进可折叠面板，列表不再被一排常驻 chip 挤压
- 新增全选 / 取消全选、应用总数与已选数量提示；搜索无结果有独立空状态与「清除搜索」
- 行内图标按两条外观线分别取 44dp / 34dp，列表高度上限 420dp

#### 其他

- 新增通用单选 / 多选弹层 `ChoiceDialog`（本版暂无页面接入，供后续复用）

### 升级说明

- 与 v1.5.5 同签名，可直接覆盖安装；从 debug 版换 release 版需先卸载
- 安装包名称：`FKColorOS_v1.5.6_release.apk`
- 新增 system_server 挂点，安装后必须**完整重启一次手机**，磁贴才写得到 `adb_enabled`
- MDM / 企业定制（`OplusCustomizeRestrictionManagerService#setUsbDebugSwitchDisabled`）会把开关弹回去，本方案不绕过设备管理策略

---

## v1.5.5 · 2026-11-19

自 v1.5.1 起的累积更新。版本号 1.5.5（172），64 位（arm64-v8a），仅 V2 签名。

### 新增功能

#### 主题商店 · 解锁会员（`com.heytap.themestore`）

- 会员状态、会员资源与会员价格按已开通处理（需已登录账号）
- 会员状态汇聚点 `UserInfoManager#P()`：让 `VipUserDto#getVipStatus()` 恒 1、`getEndTime()` 恒远期；未登录时仍走宿主原生 INVALID，不伪造登录态
- 其余 getter 只影响资源卡片与详情页的会员标记与「会员可下载」判定，不触碰订单与支付

#### 主题商店 · 去广告（`com.heytap.themestore`）

- 屏蔽启动开屏广告、首页横幅与信息流广告卡片
- 开屏走宿主原生「无广告」分支（`ad.l#y(SplashDto)Z → false`，不改实参），清计时器与回调正常收尾，不会卡在开屏
- 广告卡在数据边界过滤，只去掉 `AdCardDto` / `GoodsAdCardDto`，不碰正常内容与运营位

#### 主题商店 · 试用资源不过期（两个宿主）

- 商店侧跳过 `ThemeTrialExpireReceiver` 的 6 类到期广播（主题 / 字体 / 动态壁纸 / 状态栏与锁屏 SKU / 资源）
- 基础服务侧拦 `nd.s#e0()V`（`AtomTrialRecoverApplyManager`）——这才是真正的还原执行体，只拦广播挡不住到期还原
- `com.oplus.themestore` 必须同时在作用域内；仅勾商店侧会失效
- 作用域由十个宿主增至十二个

### 改进与修复

#### 自动亮度暗环境提升：挂到 ColorOS 真实链路

- 旧实现挂 AOSP `AutomaticBrightnessController#calculateAmbientLux(JJ)F`，在本机属于「装成功但空转」：install 日志齐全，运行时一次都不进
- 实证：`DisplayPowerController.mAutomaticBrightnessController` 的字段类型是 `IOplusAutomaticBrightnessController`；`OplusAutomaticBrightnessController` 直接 `extends Object`，既不继承 AOSP ABC，也没有 `calculateAmbientLux`
- 主挂点改为 `OplusLuxResult#getFinalLux()F` post-hook，放大系统相信的环境光，下游映射与迟滞整链自洽
- 新增 `OplusFeatureDarkEnvReduceBrightness#shouldSkipProcessing(Builder)Z → true`，跳过 ColorOS 自带的「暗环境降亮度」，否则放大的亮度会被再压回去
- AOSP 方法保留兜底；Oplus 私有类缺失时回退并打 WARN，不再静默

#### 消除上限处亮度骤降

- 旧算式 `min(lux×因子+补偿, 上限×增益)` 与「≥ 上限原样直通」不连续：上限 30 时，29.9 lux 输出 50.8、30.1 lux 输出 30.1，环境光缓慢升过上限屏幕就会突然变暗一档
- 增益与补偿按 `lux / 生效上限` 线性淡出，越接近上限提升越小，到上限时倍数归零、输出等于直通值，全程单调连续
- 四个参数的中英文说明同步更新

#### 可观测性

- `boost()` 加采样节流日志：打开「启用详细日志」后每 5 次采样输出一条 `lux X → Y（生效上限 Z）`，可直接分辨「钩子装上了但从未被调用」

### 实证与安全性

- 反编译确认不会累乘放大：`OplusLuxResult.<init>` 只把值写入 `mLastFinalLux`（不动 `mFinalLux`）；`notifyDragInfo` 的 `setFinalLux` 实参取自 `getAutomaticLux()`
- `shouldSkipProcessing` 是 `OplusFeatureDarkEnvReduceBrightness` 自声明的 private 方法，不是基类方法，不影响同基类其它后处理特性
- 基础服务的 `e0()` 只在 trial-recover 专用 manager 上，父类 `resourcemanager.apply.b` 无此方法，普通主题应用不会误伤；混淆名用构造签名 `(Context, ApplyParams, apply/d)` 做锚点，不符则只 WARN 跳过
- 真机日志（10:50）：两个自动亮度钩子均挂载成功，system_server 内无 E 级日志、无 ANR、无 watchdog bite

### 升级说明

- 与 v1.5.4 同签名，可直接覆盖安装；从 debug 版换 release 版需先卸载
- 安装包名称：`FKColorOS_v1.5.5_release.apk`
- 作用域新增 `com.heytap.themestore` 与 `com.oplus.themestore` 两个宿主；「试用不过期」需要两者都勾选
- 自动亮度钩子逻辑已变，安装后必须**完整重启一次手机**，让 system_server 重新装载
- 验证建议：提升强度先设 180–200、生效上限 60，在环境光 < 10 lux 下观察；打开详细日志后可用 `hit` 采样行确认钩子命中

---

## v1.5.0 · 2026-11-16

自 v1.4.0 起的累积更新。版本号 1.5.0（167），64 位（arm64-v8a），仅 V2 签名。

### 新增功能

#### 系统框架 · 自动亮度暗环境提升

- 暗光环境下自动亮度偏暗时，适度提高屏幕亮度
- 四个参数可调：**提升强度**（110–220%，默认 160%）、**低亮度补偿**（0–10 lux，默认 3）、**生效上限**（5–80 lux，默认 30）、**结果上限**（120–260%，默认 180%）
- 只在环境光低于生效上限时介入，正常室内与户外完全走原生行为，功耗增量可忽略
- 改写的是系统对环境光的估计值，下游映射、迟滞防抖、变暗回退整链自洽，不影响手动调节的学习模型
- 开关与参数改动即时生效，无需重启

### 改进与修复

针对桌面 17.5.4 / 新版 services.jar / 快应用服务框架 11.2.2 的混淆漂移，全部经反汇编实证后修复：

- **修复多任务里已隐藏应用不显示**：隐私判定类 `qp.c` 已改名，改为候选类名 + 按方法形状唯一匹配，抗后续重排；手势保护路径签名不同，不会误放开
- **修复多任务隐藏小窗失效**：过滤类 `ko.a` 改名为 `jn7`、成对卡片 getter 由 `e/f` 变 `c/d`，已适配并加形状兜底
- **修复文件选择器路由失效**：`ActivityStarter#execute` 返回类型从 void 变 int，匹配方式已放宽
- **修复长按菜单按项隐藏全部失效**：新版 R8 剥掉嵌套类元数据，`getSimpleName()` 对嵌套类返回 `外层$内层` 形式，类名匹配全部落空；已改为归一化取尾段，两版固件通用
- **修复快捷方式折叠行不出现**：行模型构造器从无参变 3 参、深链条目构造器从 4 参变 3 参，均已兼容；所有「找不到构造器」分支补上日志，不再静默退出
- **消除快应用日志噪音**：新版微信 SDK 的 `WXApiImplV10` 只剩空壳子类，改为基类命中即停，功能不受影响

### 性能优化

- 多任务渲染热路径的调用栈检查加 300ms 结果缓存，消除滑动时的栈回溯与分配开销
- 小窗判定缓存 OEM 单例与方法引用，多任务过滤每张卡只剩一次反射调用
- 多任务隐藏名单为空时直接返回，省掉常态下每次多任务查询的集合构建

### 升级说明

- 与 v1.4.x 同签名，可直接覆盖安装；从 debug 版换 release 版需先卸载
- 安装包名称：`FKColorOS_v1.5.0_release.apk`
- 作用域不变（十个宿主），无需重新勾选；新功能挂在「功能 → 系统框架」节点下
- 桌面 17.3.12 与 17.5.4 两个版本均已真机验证

---

## v1.4.0 · 2026-11-07

自 v1.3.0 起的累积更新。版本号 1.4.0（155），64 位（arm64-v8a），仅 V2 签名。

### 新增功能

无新增功能，本版为稳定性与可观测性更新。

### 改进与修复

- **修复小布输入法升级到 1.9.18.17 后「强制启用模糊」全面失效**：新版把类名整批重排，负责判定是否启用的那个类换了位置，而旧类名依然存在、只是变成了另一个用途的类，于是钩子一个都没装上，且全程无报错。现已改为「先按候选类名试，再用结构特征校验」的双重判断，新旧版本都能命中；升级后若宿主再次重排，最坏是明确记一条日志后跳过，不会像过去那样静默失效
- **修复部分场景下模块完全拿不到宿主安装包路径**：此前的兜底取值在宿主进程刚创建、Application 尚未建立时会退回系统上下文，拿到的是一个与本模块无关的路径，导致按包内容搜索类的结果恒为空且不报错。现已由框架加载回调直接传入真实路径，并加了缓存与三级兜底
- **日志改为只投递到 LSPosed 日志页**：模块内不再落盘、不再写 MediaStore、不再保留历史文件，App 的日志页改为占位。开关改名为「启用详细日志」——关闭时只放行 ERROR 且不进入字符串拼接，热路径零开销；开启时输出全部级别。设置项的内部键名未变，老用户的开关状态不会丢失
- 日志标题此前显示 `ColorOSTools`，已改为应用名（与 v1.3.6 的改动一致，本版包含）
- 顺带清掉了日志页 229 行读取/筛选/分享代码与 15 条专用文案

### 升级说明

- 与 v1.3.x 使用同一签名，可直接覆盖安装；从 debug 版换成 release 版需先卸载
- 安装包名称：`FKColorOS_v1.4.0_release.apk`
- 作用域与 v1.3.6 相同（十个宿主），无需重新勾选
- 排查问题时请先在「设置 → 启用详细日志」打开开关，然后到 LSPosed 日志页按 `FKColorOS` 筛选

### 已知限制

- 日志页当前仅为占位，模块内不再提供日志查看功能
- 小布输入法的新版适配基于 1.9.18.17 实测，更早的 1.8.35.17 走兼容分支；两者之间的其他版本未逐一验证
- 其余已知限制同 v1.3.6

---

## v1.3.6 · 2026-11-07

自 v1.2.0 起的累积更新。版本号 1.3.6（149），64 位（arm64-v8a），仅 V2 签名。

### 新增功能

#### 一、锁屏 · 通知区域下移

- 锁屏通知整体下移，偏移量 0–40dp 可调（默认 20dp）
- 静止、下拉拖拽、通知中心展开、收起动画四条状态都覆盖，不会在某个状态下露回原位
- 只在锁屏生效，下拉通知栏等非锁屏场景不受影响

#### 二、系统桌面 · 隐藏应用四件套

- 桌面双指张开打开隐藏应用入口
- 多任务里显示或隐藏已隐藏应用
- 彻底隐藏所选应用图标（不在桌面与应用列表里出现）
- 彻底隐藏应用列表（模块内的隐藏名单管理页）

#### 三、浮窗 · 小窗八项增强

- 修改小窗数量上限（同时调整任务数上限，避免出现第 4 窗后小窗背后黑屏）
- 多任务隐藏小窗应用（需同时勾选系统桌面）
- 关闭小窗时从多任务隐藏
- 悬浮小窗贴边挂机、贴边挂机静音
- 小窗贴边显示为白色竖条
- 横屏应用小窗保持比例
- 优化小窗贴边位置及最大尺寸

#### 四、天气 · 隐藏广告与运营卡片

- 隐藏广告：运营卡片中的推广位 + 冷启动开屏广告
- 隐藏全部运营卡片：首页运营卡片区整块不显示（含实时提醒卡片）
- 天气页合并为一页三开关，原有「详情页应用内打开」保持不变
- 只拦广告位的渲染判定，不过滤数据列表，**天气预警标签不会跟着消失**

#### 五、文件管理 · 选择器与安全访问提示

新增「文件管理」功能页，三个开关，分别作用于文件管理器本身与系统级的「选文件」流程。

- **隐藏安全访问提示**：在文件选择页顶部，原本常驻一张「安全访问文件管理」的提示卡片，现在不再出现，文件列表直接铺满整个页面
- **使用 MT 管理器为选择器**：系统收到「选择文件」请求时，改由 MT 管理器打开，不再使用系统自带的文件选择界面
- **使用原生文件选择器**：撤销 ColorOS 把「选文件」默认改到自家文件管理器的行为，回到 Android 原生的文件选择界面
- 两个选择器开关按需开启其中一个即可；改动从**下一次**选文件请求开始生效，不需要重启应用
- 关闭任一开关，立即回到系统原本的行为

#### 六、快应用服务 · 快递不跳小程序

新增「快应用服务」功能页。负一屏、桌面快递卡片与快应用服务里的快递信息，原本点「查看物流」会被送去一个小程序，现在直接在快应用内完成查询。

- 快递单号自动填入并触发查询，不用再手动粘贴
- 抑制跳转瞬间自动弹出的输入法，避免键盘闪一下又收起
- 屏蔽小程序的包探测与微信卡片请求，把跳小程序这条路整个断掉
- 需要同时勾选快应用服务、系统桌面、智慧建议（负一屏）三个作用域，覆盖到全部三个入口
- 此开关在**启动时**判断：切换后必须重启对应应用（快应用服务 / 桌面 / 负一屏）才会生效，功能页右上角的「重启作用域应用」可以一次搞定

### 改进与修复

- **修复「隐藏安全访问提示」在文件管理器 17.10.0 上完全不生效**：这是两个缺陷叠加——该版本把负责判定的类换了名，且模块自带的 `androidx.fragment` 与宿主里的同名类不是同一个 Class，导致反射比对恒不相等。现已改为按类名逐个试形状、按类型名字符串比对，并在安装时留下可判读的日志
- **日志标题改为应用名**：LSPosed 日志页此前显示 `ColorOSTools`，现在与应用名称一致。日志文件所在目录未变，历史日志仍可检索
- 快递功能的开关改为「关闭时不安装任何钩子」：关掉后宿主进程里一条钩子都不存在，与原生完全一致（代价是切换后需重启宿主）
- 新增作用域 **系统界面（com.android.systemui）**、**文件管理（com.coloros.filemanager）**、**快应用服务（com.nearme.instant.platform）**、**智慧建议（com.coloros.assistantscreen）**；`system` 仍对应「系统框架」，不要勾成 `android`
- 用完整 `services.jar` 与 `oplus-services.jar` 复核 AOSP 侧全部钩子，修掉三个真问题：贴边挂机释放路径使用了本机不存在的字段、隐藏名单未按原始任务列表交叉校验、任务扩展接口方法未沿父类查找（另修正了「选文件」改写所在的实际 jar，此前在错误的位置查找会误判为功能不存在）
- 作用域门禁、日志三通道与页面注册同步扩充；功能树新增「锁屏」「浮窗」「快应用服务」三个顶层节点，「文件管理」并入原有节点

### 升级说明

- 新增四个作用域：**系统界面**、**文件管理**、**快应用服务**、**智慧建议**，需要在 LSPosed 中逐个勾选；勾选后重启对应应用
- 与 v1.2.x 使用同一签名，可直接覆盖安装；从 debug 版换成 release 版需先卸载
- 安装包名称：`FKColorOS_v1.3.6_release.apk`

### 已知限制

- 「隐藏安全访问提示」只针对文件选择页的那张卡片，不影响文件管理器自身的其他提示与广告位
- 两个文件选择器开关作用在系统级的「选文件」流程上，个别应用自带的选择界面不受影响
- 快应用快递功能依赖宿主版本，非 ColorOS 17 分支可能改了包名或卡片实现，届时开关会静默不生效而非报错
- 锁屏三通道、双指张开、多任务显示隐藏应用、贴边挂机与「关闭小窗后隐藏」等仍待更多真机场景验证
- 天气净化不覆盖信息流 / 横幅广告与滚动条公告广告（与公告数据共用卡片，强行置空有崩溃风险）

---

## v1.2.0 · 2026-10-28

自 v1.1.0 起的累积更新。版本号 1.2.0（128），64 位（arm64-v8a），仅 V2 签名。

### 新增功能

#### 一、熄屏挂机

让游戏、挂机类应用以为屏幕已经熄灭而继续运行，实际上随时可以亮屏回来。

- 从控制中心添加「熄屏挂机」磁贴。**打开磁贴时屏幕不会有任何变化**，它只表示「下次按电源键时，改成假熄屏」
- 待命状态下按电源键，屏幕立即关闭，应用继续跑
- 关闭磁贴，电源键立刻恢复系统原生行为；如果此时正处于假熄屏，会先自动亮屏，不会卡在黑屏里
- 假熄屏期间屏幕不会因超时自动熄灭（内部按 12 小时处理，退出后立即恢复原来的超时设置）
- 状态可跨重启保持，重启后磁贴不会莫名其妙变回关闭

#### 二、小布输入法 · 液态玻璃模糊

- 强制启用键盘的液态玻璃模糊，不受系统主题、日夜模式、省电模式影响
- 模糊强度可调，范围 50 到 500，默认 150

#### 三、小布输入法 · 按键下滑快捷键

在小布输入法里，从任意按键上向下滑动，即可执行一个编辑动作。

- **26 键**与**九宫格**两套映射独立配置，互不影响
- 25 种动作可选：
  - 剪贴板类：全选、剪切、复制、粘贴、复制全部、剪切全部、打开剪贴板、打开快捷短语
  - 编辑类：撤销、重做、输入指定内容
  - 光标类：段首、段尾、文首、文尾
  - 选区类：选至段首、选至段尾、选至文首、选至文尾
  - 输入法类：下一个输入法、上一个输入法、选择输入法
  - 发送类：粘贴并发送、发送已有内容
  - 此外可设为「禁用下滑」，或清空为「未绑定」
- 点击键格设置动作；选择「输入指定内容」后会紧接着弹出输入框，支持多行
- 长按键格设置**键面标签**，三种状态：
  - 自动：显示当前动作名（默认）
  - 自定义文字：最多 4 个字，可缩写显示
  - 隐藏：该键不显示任何标签，但下滑功能照常有效
- 26 键页提供「恢复默认」（Z 全选 / X 剪切 / C 复制 / V 粘贴）与「清空 26 键」；九宫格页提供「清空九宫格映射」，清空前均有二次确认
- 修改先进入草稿，点底部「保存并应用配置」才真正生效，避免误触不可撤销
- 可调项：两个触发距离（26 键 6–40dp，默认 12dp；九宫格 10–48dp，默认 20dp）、是否显示按键底部功能文字、是否显示下滑触发提示、触发时是否震动
- 触发时会补发一次取消事件，保证按下的那个字母或数字不会被输入到输入框里

### 改进

- **界面细节跟随上游对齐**：图标统一为圆角风格、快捷入口补上跳转箭头、设置项分组更清晰、输入框支持多行显示、滑块与开关在外部改动时的回显更准确、部分控件的无障碍描述补全
- **主页精简**：移除「支持开发」入口，以及「闪存」「PAS」两行设备信息
- **设备信息的「版本」行显示真实系统版本号**（此前该行可能空白）
- **系统优化提示框新增第三个选项「忽略本次系统更新」**：选它之后不再提示该版本。「忽略」只关闭本次弹窗，下次进入仍会提示；两者语义不同，请按需选择

### 修复

- **「忽略本次系统更新」点了没用，下次打开仍然弹窗**
  原因是配置在模块服务就绪前后被写进了两套不同的存储，出现「看起来保存成功、实际读不到」的情况。现已改为同时写两处、读取时两处都查。同时，取不到系统版本号时不再弹窗，避免让用户去「忽略」一个空值。

- **按键下滑快捷键在真机上完全不触发**
  界面显示已绑定，但实际下滑没有任何反应。原因是设置页里的默认绑定只是展示值，从未真正写入配置，导致模块认为一个键都没绑。现已改为在读取配置时回落默认值，并区分「从未设置」与「用户主动清空」两种情况——你手动清空的键不会被默认值顶回来。

- **下滑「打开剪贴板」却弹出一屏工具箱图标**
  系统里有多个不同类型的面板，此前请求了错误的一种，且失败后错误的面板仍留在屏幕上。现已明确请求剪贴板面板，并在打开后校验类型，不符则自动收起，不会再出现错位的浮层压在键盘上。

- **九宫格键面缺少字母行、长按没有标签选项**
  已补齐。九宫格键面现为「数字 / 字母 / 动作」三行，`1` 键标注为「普通键」且不可绑定。

### 升级说明

- 新增作用域**小布输入法（com.oplus.keyboard）**，需要在 LSPosed 中手动勾选；勾选后请切换一次输入法，让输入法进程重启后生效
- 与 v1.1.x 使用同一签名，可直接覆盖安装，无需卸载
- 安装包名称改为 `FKColorOS_v1.2.0_release.apk`，去掉了版本号后面的括号

### 已知限制

- 熄屏挂机期间，来电与闹钟**不会自动点亮屏幕**（有意设计，避免挂机被打断）。按一下电源键即可看到来电界面
- 熄屏挂机只接管电源键，不改变系统自身的睡眠与唤醒策略
- 小布输入法相关功能依赖输入法版本，输入法大版本升级后可能失效，需要等待模块跟进

---

## 版本时间线

| 版本 | 主要变化 |
|---|---|
| v1.1.0 | 应用更名为 FKColorOS，首个 64 位正式版 |
| v1.1.9 | 新增熄屏挂机 |
| v1.1.14 | 熄屏挂机重构：不再改写系统设置，改为纯内存接管 |
| v1.1.15 | 磁贴改为「待命」语义（开磁贴不再立即熄屏） |
| v1.1.26 | 界面细节跟随上游对齐 |
| v1.1.32 | 主页精简，新增「忽略本次系统更新」 |
| v1.1.36 | 修复「忽略本次系统更新」后仍弹窗 |
| v1.1.42 | 新增小布输入法模糊增强与按键下滑快捷键 |
| v1.1.50 | 修复下滑快捷键不触发；绑定页改为键面网格 + 底部保存 |
| v1.1.53 | 补长按标签三态与九宫格字母行 |
| v1.1.56 | 修复下滑打开剪贴板弹出工具箱 |
| v1.2.0 | 正式版：包含以上全部内容，版本号跨入 1.2.0 |
| v1.2.8 | 锁屏通知下移 + 桌面隐藏应用四件套 |
| v1.2.11 | 浮窗（小窗）八功能 |
| v1.2.13 | 用完整 services.jar 复核，修 3 个真 Bug |
| v1.2.14 | 天气隐藏广告 + 隐藏全部运营卡片 |
| v1.3.0 | 正式版：包含以上全部内容，版本号跨入 1.3.0 |
| v1.3.3 | 新增文件管理（三项）与快应用服务（快递不跳小程序） |
| v1.3.4 | 快递开关改为「关闭时不安装钩子」，与上游一致 |
| v1.3.5 | 上述内容的正式版构建 |
| v1.3.6 | 修复隐藏安全访问提示失效；日志标题改为应用名 |
| v1.3.8 | 日志改为只投递 LSPosed，删除日志页读写实现 |
| v1.3.11 | 修复小布输入法 1.9.18.17 模糊失效（含宿主路径兜底缺陷） |
| **v1.4.0** | **正式版：包含以上全部内容，版本号跨入 1.4.0** |
| v1.5.6 | 系统框架（App 亮度限制、自动亮度暗环境提升、USB 调试磁贴）+ 主题商店 + 流体云拦截安装提示 |
| **v1.6.0** | **正式版：通知图标跟随桌面主题（五通道）、小布四方向、性能/续航专项，首个纯 64 位** |
| v1.6.1 | 日志级别语义分层：ERROR 只留真故障，注入锚点改 WARN 强制输出，诊断额度加去重 |
