package com.fr.colorostools.hook

import android.annotation.SuppressLint
import android.util.Log
import com.fr.colorostools.hook.hookers.AccessibilityEnhanceHook
import com.fr.colorostools.hook.hookers.AppBrightnessLimitHook
import com.fr.colorostools.hook.hookers.AutoBrightnessHook
import com.fr.colorostools.hook.hookers.DesktopThemeIconHook
import com.fr.colorostools.hook.hookers.DirectServiceUnlockHook
import com.fr.colorostools.hook.hookers.ExpressCardHook
import com.fr.colorostools.hook.hookers.FakeScreenHook
import com.fr.colorostools.hook.hookers.FileManagerHook
import com.fr.colorostools.hook.hookers.FilePickerHook
import com.fr.colorostools.hook.hookers.FluidCloudInstallCardHook
import com.fr.colorostools.hook.hookers.FluidCloudReplaceHook
import com.fr.colorostools.hook.hookers.FluidCloudSeedlingHook
import com.fr.colorostools.hook.hookers.FloatWindowCountHook
import com.fr.colorostools.hook.hookers.FloatWindowEdgeHangHook
import com.fr.colorostools.hook.hookers.FloatWindowRecentsHook
import com.fr.colorostools.hook.hookers.FloatWindowSizeHook
import com.fr.colorostools.hook.hookers.KeyguardNotificationOffsetHook
import com.fr.colorostools.hook.hookers.LauncherHiddenAppsHook
import com.fr.colorostools.hook.hookers.LauncherMenuHook
import com.fr.colorostools.hook.hookers.MarketDownloadDecoupleHook
import com.fr.colorostools.hook.hookers.OplusKeyboardHook
import com.fr.colorostools.hook.hookers.ScreenshotSecureHook
import com.fr.colorostools.hook.hookers.SharePanelIconHook
import com.fr.colorostools.hook.hookers.ThemeStoreHook
import com.fr.colorostools.hook.hookers.UsbDebugHook
import com.fr.colorostools.hook.hookers.WeatherNoBrowserHook
import com.fr.colorostools.hook.hookers.WeatherPurifyHook
import com.fr.colorostools.ref.Reflect
import com.fr.colorostools.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import org.lsposed.lsparanoid.Obfuscate
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模块入口（libxposed API 102 原生实现）。
 *
 * 结构对齐上游 LuckyTool 的 `MainHook`：`onModuleLoaded` 只做日志标识配置、
 * `onSystemServerStarting` / `onPackageLoaded` 里按作用域分发各 hooker。
 * libxposed 的原生模型没有 `onInit/onHook` 这对回调，对应物是
 * [onModuleLoaded]（等价 onInit，进程内只触发一次）与
 * [onSystemServerStarting] / [onPackageLoaded]（等价 onHook 的分发点）。
 *
 * ⚠️ 分发点选 [onPackageLoaded] 而非 `onPackageReady`（2026-10-15 真机实测）：
 * 宿主应用进程里 **`onPackageReady` 不一定触发** —— metis 三个进程的 `onModuleLoaded`
 * 全部正常触发、`onPackageReady` 零触发，钩子静默未装、无任何日志（极难排查）。
 * 参考实现 fkfluidcloud 的 `HookEntry` 同样只用 `onPackageLoaded`。
 * 这里以 `onPackageLoaded` 为主分发点，`onPackageReady` 仅作兜底（[installed] 防重复）。
 *
 * 入口注册与模块元数据由 APK 内资源声明（对齐 libxposed 规范）：
 *  - `META-INF/xposed/java_init.list` —— 本类全限定名
 *  - `META-INF/xposed/module.prop`    —— minApiVersion / targetApiVersion / autoHotReload
 *  - `META-INF/xposed/scope.list`     —— 作用域包名清单（新增功能时同步补充）
 */
@Obfuscate
class MainHook : XposedModule() {

    /** 进程内防重复安装：同一进程 [onPackageLoaded] 与 [onPackageReady] 可能都触发，只装一次 */
    private val installed = AtomicBoolean(false)

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        // 日志接线：**唯一通道**是 LSPosed 框架日志（LSPosed → 日志 页面）。
        // 必须在最早时机接上，否则本方法下面那条 self-intro 也会掉到 logcat 分支。
        LogUtils.frameworkSink = { priority, tag, message -> log(priority, tag, message) }
        // 读「启用详细日志」开关（remote prefs）：关闭时只放行 ERROR，其余级别全部丢弃
        LogUtils.enable = runCatching {
            getRemotePreferences(HookEnv.PREFS_SETTINGS)?.getBoolean(HookEnv.KEY_ENABLE_LOG, false)
        }.getOrNull() ?: false
        LogUtils.i(
            TAG, "onModuleLoaded",
            "module loaded: process=${param.processName}, systemServer=${param.isSystemServer}",
        )
    }

    /** 系统框架（system_server）分发点 —— 作用域 `system` 命中时触发 */
    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        HookEnv.attach(this, param.classLoader, HookEnv.PKG_SYSTEM_SERVER)
        LogUtils.i(TAG, "onSystemServerStarting", "已注入 system_server（作用域 system）")
        if (!isMasterEnabled()) {
            LogUtils.i(TAG, "onSystemServerStarting", "主开关已停用（/sdcard/disable_colorostools），跳过钩子安装")
            return
        }
        // 熄屏挂机（假熄屏）：挂 PWM#powerPress 汇聚点，见 FakeScreenHook 类文档
        FakeScreenHook.install()
        // USB 调试磁贴：App 无 WRITE_SECURE_SETTINGS，由这里代写 Settings.Global[adb_enabled]，
        // 系统侧 AdbService$AdbSettingsObserver 自己启停 adbd，见 UsbDebugHook 类文档
        UsbDebugHook.install()
        // 浮窗（小窗）六功能：数量上限 / 横屏比例 / 贴边尺寸 / 贴边挂机 / 静音 / 白色竖条
        // + 关闭小窗后从多任务隐藏（记录关闭态在 WM 侧），见各 Hooker 类文档
        FloatWindowCountHook.install()
        FloatWindowSizeHook.install()
        FloatWindowEdgeHangHook.install()
        FloatWindowRecentsHook.installInSystemServer()
        // 文件选择器路由（文件管理页的「使用 MT 管理器为选择器」/「使用原生文件选择器」）：
        // 裁决点在 ActivityStarter 与 OplusDefaultAppPolicyManager，只能在 system_server 改
        FilePickerHook.install()
        // 自动亮度低照度提升（系统框架页）：挂 ABC#calculateAmbientLux post-hook，
        // 低照度下放大环境光估计，映射/迟滞整链自洽，见 AutoBrightnessHook 类文档
        AutoBrightnessHook.install()
        // 解锁 App 亮度限制（系统框架页）：改 display_brightness_app_list 派生的配置开关位
        // （App 降亮度 / FOSS / 窗口上限 / 全局上限），见 AppBrightnessLimitHook 类文档
        AppBrightnessLimitHook.install()
        // 解除截屏的安全窗口限制（系统框架页）：写 WMS#mDisableSecureWindows 内存字段，
        // 让 WindowState#isSecureLocked / SurfaceControl 的 secure 标记整体失效，
        // App 侧只做 containsSecureLayers 兜底，见 ScreenshotSecureHook 类文档
        ScreenshotSecureHook.installInSystemServer()
    }

    /**
     * 普通应用进程分发点（**主路径**）。
     *
     * 此时宿主的类加载器已就绪、Application 尚未创建 —— 正好在
     * `AppComponentFactory` 实例化之前，是所有 hook 安装时机中最早的一档。
     * 类不存在/方法找不到由各 Hooker 内部按日志跳过，不会影响其它宿主。
     */
    override fun onPackageLoaded(param: PackageLoadedParam) {
        // applicationInfo 此刻已可用（正是分发时机早于 Application 创建），
        // 顺手把宿主 APK 真实路径注入 HookEnv —— DexKit 兜底定位必须用它，
        // 不能用 context().applicationInfo（那是 systemContext ⇒ framework，搜错文件且不报错）
        installForPackage(
            param.packageName, param.defaultClassLoader, "onPackageLoaded",
            param.applicationInfo?.sourceDir,
        )
    }

    /** 兜底分发点：若某版本只触发 `onPackageReady` 也能装上（[installed] 保证不重复） */
    override fun onPackageReady(param: PackageReadyParam) {
        installForPackage(
            param.packageName, param.classLoader, "onPackageReady",
            param.applicationInfo?.sourceDir,
        )
    }

    /** 统一的按包名分发（onPackageLoaded / onPackageReady 两条路径共用） */
    private fun installForPackage(pkg: String, loader: ClassLoader, via: String, apkPath: String? = null) {
        if (!isMasterEnabled()) return
        if (!installed.compareAndSet(false, true)) {
            LogUtils.i(TAG, via, "已安装过，跳过（pkg=$pkg）")
            return
        }
        HookEnv.attach(this, loader, pkg, apkPath)
        LogUtils.i(TAG, via, "已注入 $pkg")
        // 流体云两功能（替换流体云目标 / 自定义流体云）：
        // 本机实测单宿主 metis 全覆盖（scope.list 已收敛）；另两个宿主仅兜底 ——
        // 用户手动把 sceneservice / colordirectservice 加回作用域时也能命中，
        // Hooker 内部按「类是否存在」自适应（哪套引擎在跑就挂哪套，不存在只记一行日志）。
        if (pkg == HookEnv.PKG_METIS || pkg == HookEnv.PKG_SCENE_SERVICE || pkg == HookEnv.PKG_COLORDIRECT) {
            LogUtils.anchor(TAG, via, "流体云宿主命中（$pkg），安装两个 Hooker")
            FluidCloudReplaceHook.install()
            FluidCloudSeedlingHook.install()
        }
        // 拦截「未安装应用的安装提示流体云」：CardManager#send 单点否决，
        // 只掐安装卡、不影响其它流体云，见 FluidCloudInstallCardHook 类文档
        if (pkg == HookEnv.PKG_METIS) {
            FluidCloudInstallCardHook.install()
        }
        // 无障碍增强（设置 App）：写 Secure settings 需要 WRITE_SECURE_SETTINGS，只有设置进程持有
        if (pkg == HookEnv.PKG_SETTINGS) {
            LogUtils.anchor(TAG, via, "设置宿主命中（$pkg），安装无障碍增强 Hooker")
            AccessibilityEnhanceHook.install()
        }
        // 桌面长按菜单定制（系统桌面）：3 钩子方案，见 docs/桌面长按菜单移植-方案评估.md
        if (pkg == HookEnv.PKG_LAUNCHER) {
            LogUtils.anchor(TAG, via, "桌面宿主命中（$pkg），安装长按菜单 Hooker")
            LauncherMenuHook.install()
            // 隐藏应用四件套（双指张开 / 多任务显示已隐藏 / 彻底隐藏图标）：同一宿主，独立 Hooker
            LauncherHiddenAppsHook.install()
            // 浮窗：多任务隐藏小窗应用（多任务卡片过滤在桌面侧，见 FloatWindowRecentsHook）
            FloatWindowRecentsHook.installInLauncher()
        }
        // 系统界面（com.android.systemui）宿主：
        //  - 锁屏通知区域下移：三条 padding 通道，见 KeyguardNotificationOffsetHook 类文档
        //  - 通知图标改为桌面当前主题图标：StatusBarIconView#getIcon 单点替换 +
        //    灰度判定修正，见 DesktopThemeIconHook 类文档
        if (pkg == HookEnv.PKG_SYSTEMUI) {
            // 锚点级别（INFO + force）：详细日志关着也一定输出，且不占用 ERROR / WARN 的告警位。
            // 这是判断「模块到底有没有被注入 SystemUI 进程」最直接的依据。
            LogUtils.anchor(TAG, via, "系统界面宿主命中（$pkg），安装锁屏通知偏移 + 桌面主题图标 Hooker")
            KeyguardNotificationOffsetHook.install()
            DesktopThemeIconHook.install()
        }
        // 系统分享面板（IntentResolver）：一加互传图标跟随系统形状与深色模式
        if (pkg == HookEnv.PKG_INTENT_RESOLVER) {
            LogUtils.anchor(TAG, via, "分享面板宿主命中（$pkg），安装一加互传图标 Hooker")
            SharePanelIconHook.install()
        }
        // 天气 App（系统天气）：不外跳浏览器（startActivity 级拦截）+ 净化（隐藏广告/运营卡片）
        if (pkg == HookEnv.PKG_WEATHER) {
            LogUtils.anchor(TAG, via, "天气宿主命中（$pkg），安装不外跳浏览器 + 净化 Hooker")
            WeatherNoBrowserHook.install()
            WeatherPurifyHook.install()
        }
        // 小布输入法（模糊增强 + 按键下滑快捷键）：两个功能独立开关，见 OplusKeyboardHook 类文档
        if (pkg == HookEnv.PKG_OPLUS_KEYBOARD) {
            LogUtils.anchor(TAG, via, "小布输入法宿主命中（$pkg），安装键盘 Hooker")
            OplusKeyboardHook.install()
        }
        // 文件管理器 App：隐藏安全访问提示（只改选择页那张卡片，不动任何权限判定）
        if (pkg == HookEnv.PKG_FILE_MANAGER) {
            LogUtils.anchor(TAG, via, "文件管理宿主命中（$pkg），安装隐藏安全访问提示 Hooker")
            FileManagerHook.install()
        }
        // 截屏 App：system 侧已让 secure layer 失效，这里只兜底「含安全层就丢弃」的判定。
        // 开关不打开时钩子原样放行，不影响任何截屏行为。
        if (pkg == HookEnv.PKG_SCREENSHOT) {
            LogUtils.anchor(TAG, via, "截屏宿主命中（$pkg），安装安全窗口兜底 Hooker")
            ScreenshotSecureHook.installInScreenshotApp()
        }
        // 小布识屏（com.coloros.colordirectservice）：识屏限制解除。
        // 宿主清单 isCombineDirectUI=true，识屏 UI 已并入本包；钩子只改判定返回值，见 DirectServiceUnlockHook 类文档。
        if (pkg == HookEnv.PKG_COLORDIRECT) {
            LogUtils.anchor(TAG, via, "小布识屏宿主命中（$pkg），安装识屏解锁 Hooker")
            DirectServiceUnlockHook.install()
        }
        // 主题商店 + 主题基础服务：解锁会员 / 去广告 / 试用资源不过期
        // （两个包同源代码，能挂什么由 ThemeStoreHook 按包名与类存在性分流，见其类文档）
        if (pkg == HookEnv.PKG_THEME_STORE || pkg == HookEnv.PKG_THEME_BASE) {
            LogUtils.anchor(TAG, via, "主题宿主命中（$pkg），安装主题商店 Hooker")
            ThemeStoreHook.install(pkg)
        }
        // 软件商店（com.heytap.market）：下载并发解耦（解除「安装中任务占满下载并发槽」）
        // + 并行安装。无总开关，钩子装上就跟踪安装阶段计数；是否改并发数由功能页开关在拦截体内即时决定
        if (pkg == HookEnv.PKG_MARKET) {
            LogUtils.anchor(TAG, via, "软件商店宿主命中（$pkg），安装下载解耦 Hooker")
            MarketDownloadDecoupleHook.install()
        }
        // 快递不跳小程序：三个入口宿主各管一段（平台进程是主战场，桌面与小布只改写目的地）
        if (pkg in ExpressCardHook.packages) {
            LogUtils.anchor(TAG, via, "快递卡片宿主命中（$pkg），安装 Express Hooker")
            ExpressCardHook.install(pkg)
        }
        bindAppContextLater(loader)
    }

    /**
     * [onPackageLoaded] 时 Application 尚未创建，[HookEnv.context] 只能退回 systemContext。
     * hook `Instrumentation#callApplicationOnCreate`，Application 一创建就重绑真实 context
     * （`getLaunchIntentForPackage` / `resolveActivity` 用真实 context 更稳；
     *  参考实现 fkfluidcloud 同样依赖这一步）。
     */
    private fun bindAppContextLater(loader: ClassLoader) {
        runCatching {
            val ins = Reflect.classOrNull(loader, "android.app.Instrumentation") ?: return
            val app = Reflect.classOrNull(loader, "android.app.Application") ?: return
            val m = ins.getDeclaredMethod("callApplicationOnCreate", app)
            hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val r = chain.proceed()
                    runCatching {
                        val application = chain.getArg(0) as? android.app.Application
                        application?.let { HookEnv.bindAppContext(it.applicationContext) }
                    }
                    return r
                }
            })
            LogUtils.i(TAG, "bindAppContextLater", "已挂 Instrumentation#callApplicationOnCreate（延迟重绑 context）")
        }.onFailure {
            LogUtils.w(TAG, "bindAppContextLater", "挂载失败（不影响功能）→ ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    companion object {
        /**
         * 日志子标签（出现在每条日志正文前，如 `FKColorOS: onModuleLoaded -> ...`）。
         *
         * 与 [LogUtils.globalTag] 保持一致，都取 App 名，避免 LSPosed 日志页里
         * 「标题是 FKColorOS、正文却写 ColorOSTools」的错位。
         */
        const val TAG = "FKColorOS"

        /**
         * 主开关：存在 /sdcard/disable_colorostools 时整体停用（便于排障时一键关闭）。
         *
         * ⚠️ 语义 = 「未放置禁用文件才启用」—— 早期版本漏了取反，导致常态下
         * isMasterEnabled()==false、所有分发点静默 return，钩子一个都没装
         * （2026-10-15 真机日志：onModuleLoaded 有输出、分发点零输出）。
         */
        @SuppressLint("SdCardPath")
        fun isMasterEnabled(): Boolean {
            return try {
                !File("/sdcard/disable_colorostools").exists()
            } catch (_: Throwable) {
                true
            }
        }
    }
}
