package com.fr.colorostools.hook.hookers

import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.ref.Reflect
import com.fr.colorostools.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.Collections

/**
 * 功能：**解除小布识屏（`com.coloros.colordirectservice`）的识屏限制**。
 *
 * ## 逆向结论（ColorOS 17 / 小布识屏 17.7.14 / API 37）
 *
 * 识屏是无障碍长按采集 + 服务端规则库的组合，限制全部收敛在三个稳定类里：
 *
 * ```
 * ColorTextAccessibilityService#onAccessibilityEvent   长按事件入口
 *   └─ yn0.invoke()                                    触摸/窗口判定
 *        ├─ ConfigTextASFileReader#getBlackActivityList / getBlackWidgetList /
 *        │  getOcrBlackAppsList / getIgnoreWidgetsList / getNotAllowConfigSceneActivityList
 *        ├─ CommonUtils#getCurrentImeTouchRegion / isNavigationVisible / isInMultiWindowMode /
 *        │  isInPocketStudioForUnstandard / checkParallelWindows
 *        ├─ com.coloros.commons.d#j()                 缩放窗口（isTopZoomWindow）
 *        └─ h(reason)                                 任何拒绝的统一收尾：stopSelf + STOP_CLIENT
 * ConfigTextASFileReader#isEnableApp(pkg)              应用白名单总闸（默认只有白名单应用可识屏）
 * DirectServicesManagerClient#a / b71#onActivityEnter  前台切换时按 isEnableApp 启停无障碍
 * ```
 *
 * `h(String)` 里第一行就是 `isEnableApp(topPackage)`，所以把 `isEnableApp` 改成 true
 * 之后所有「应用不支持」的停止都会自然放行；名单 getter 清空后 `yn0` 里各处
 * `contains` 也不会再命中。场景类判定发生在 `h` 之前，必须单独改判。
 *
 * ## 实现原则（性能/功耗）
 *
 * - 全部钩子只做「开关缓存读 + 常量返回」，热路径无反射、无分配、无锁；
 * - 名单 getter 返回 `Collections.emptyList()` 单例，零分配；
 * - 开关每 [SETTING_CHECK_INTERVAL] 次调用采样一次 remote prefs，其余走 volatile 缓存；
 * - `Settings.Global#getInt` 属于系统全局热路径，只在「解除儿童/专注模式」显式打开时才挂；
 * - 不新增线程、不轮询、不注册广播 / ContentObserver；
 * - 类名 `ConfigTextASFileReader` / `ColorTextAccessibilityService` / `CommonUtils` 均未混淆，
 *   不做 DexKit 扫描；`com.coloros.commons.d` 是短类名，找不到只记日志并跳过。
 *
 * ## 副作用边界
 *
 * - `isEnableApp` 放行后，银行、支付等原本禁止识屏的界面也会被读取（功能语义）；
 * - 系统界面 / 桌面默认仍保留原生拒绝，避免抢占桌面长按菜单；
 * - `h` 只拦截「限制类」reason，用户关闭识屏、服务异常等正常停止路径原样放行；
 * - 相机页与悬浮助手窗口（混淆类 `bb4`）不挂钩，保留原生防误触。
 */
internal object DirectServiceUnlockHook {

    private const val TAG = "DirectServiceUnlock"

    private const val CLS_CFG = "com.coloros.direct.setting.romupdate.ConfigTextASFileReader"
    private const val CLS_SVC = "com.coloros.colordirectservice.ColorTextAccessibilityService"
    private const val CLS_UTIL = "com.coloros.direct.setting.util.CommonUtils"
    private const val CLS_SCREEN = "com.coloros.commons.d"
    private const val CLS_GLOBAL = "android.provider.Settings\$Global"

    private const val METHOD_LOCAL_DISABLE = "getLocalDisableAppsList"

    /** 系统界面 / 桌面等宿主：默认仍走原生拒绝，避免误触 */
    private val EXCLUDED = setOf(
        "com.android.systemui",
        "com.coloros.recents",
        "com.coloros.screenshot",
        "com.coloros.directui",
        "com.android.launcher",
        "com.oppo.launcher",
    )

    /** 名单 getter：yn0 / C() 里都是直接 contains，必须逐个清空 */
    private val LIST_GETTERS = arrayOf(
        "getBlackAppsList",
        "getBlackActivityList",
        "getBlackWidgetList",
        "getOcrBlackAppsList",
        "getIgnoreWidgetsList",
        "getNotAllowConfigSceneActivityList",
    )

    /** 场景拒绝 reason（h 的参数）：只有这些才拦停，其它正常停止路径原样放行 */
    private val RESTRICTION_REASONS = arrayOf(
        "is ",
        "isDisableApp",
        "isInMultiWindow",
        "isTopZoomWindow",
        "isInputMethodRegion",
        "refreshData",
        "maybe touched on float window",
        "empty triggerMode",
        "needFinish",
    )

    private const val SETTING_CHECK_INTERVAL = 64

    private val EMPTY: List<String> = Collections.emptyList()

    @Volatile
    private var cachedConfig = Config()

    /** 非原子计数器：最坏多读几次设置，无副作用 */
    private var tick = 0

    private var localDisableMethod: Method? = null

    private data class Config(
        val enabled: Boolean = false,
        val unlockApps: Boolean = true,
        val unlockScene: Boolean = true,
        val blockStop: Boolean = true,
        val respectLocalDisable: Boolean = false,
        val allowSystemUi: Boolean = false,
        val shortPress: Boolean = true,
        val disableDirectSkill: Boolean = true,
        val unlockFocusMode: Boolean = false,
        val bypassSwitch: Boolean = false,
        val bypassPrivacy: Boolean = false,
        val shopAllApps: Boolean = false,
    )

    fun install() {
        val loader = HookEnv.classLoader
        val cfgCls = Reflect.classOrNull(loader, CLS_CFG)
        if (cfgCls == null) {
            LogUtils.w(TAG, "install", "$CLS_CFG 不存在，跳过小布识屏解锁")
            return
        }
        val svcCls = Reflect.classOrNull(loader, CLS_SVC)
        val utilCls = Reflect.classOrNull(loader, CLS_UTIL)
        cachedConfig = readConfig()
        localDisableMethod = Reflect.findMethod(cfgCls, METHOD_LOCAL_DISABLE, 0)

        var count = 0
        count += installCore(cfgCls, svcCls)
        count += installScene(utilCls, Reflect.classOrNull(loader, CLS_SCREEN))
        count += installPerf(cfgCls, svcCls)
        count += installEdge(utilCls)
        count += installFocus(utilCls, Reflect.classOrNull(loader, CLS_GLOBAL))

        LogUtils.anchor(
            TAG, "install",
            "小布识屏解锁已装 $count 个钩子（进程 ${HookEnv.currentPkg}，总开关 ${if (cachedConfig.enabled) "开" else "关"}）",
        )
    }

    // ------------------------------------------------------------ 核心：名单与停止闸

    private fun installCore(cfgCls: Class<*>, svcCls: Class<*>?): Int {
        var count = 0

        // 应用白名单总闸：直接放行。EXCLUDED 保留原生判定，避免桌面/系统界面误触。
        Reflect.findMethod(cfgCls, "isEnableApp", 1)?.let { method ->
            if (hook(method) { chain ->
                    val c = config()
                    if (!c.enabled || !c.unlockApps) return@hook chain.proceed()
                    val pkg = chain.args.getOrNull(0) as? String
                    if (pkg == null) return@hook chain.proceed()
                    if (pkg in EXCLUDED && !c.allowSystemUi) return@hook chain.proceed()
                    if (c.respectLocalDisable && isLocallyDisabled(chain.thisObject, pkg)) {
                        return@hook false
                    }
                    true
                }
            ) count++
        }

        // 名单 getter 全部返回单例空表
        for (name in LIST_GETTERS) {
            Reflect.findMethod(cfgCls, name, 0)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.unlockApps) EMPTY else chain.proceed()
                    }
                ) count++
            }
        }

        if (svcCls != null) {
            // 自身 / 系统界面拒绝：p(pkg) 返回 false
            Reflect.findMethod(svcCls, "p", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (!c.enabled || !c.unlockApps) return@hook chain.proceed()
                        val pkg = chain.args.getOrNull(0) as? String
                        if (pkg == null) return@hook chain.proceed()
                        if (pkg in EXCLUDED && !c.allowSystemUi) return@hook chain.proceed()
                        false
                    }
                ) count++
            }

            // 统一停止闸：只拦限制类 reason
            Reflect.findMethod(svcCls, "h", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (!c.enabled || !c.blockStop) return@hook chain.proceed()
                        if (!c.unlockApps && !c.unlockScene) return@hook chain.proceed()
                        val reason = chain.args.getOrNull(0) as? String ?: ""
                        if (isRestrictionReason(reason)) null else chain.proceed()
                    }
                ) count++
            }
        }
        return count
    }

    private fun isLocallyDisabled(self: Any?, pkg: String): Boolean {
        val method = localDisableMethod ?: return false
        if (self == null) return false
        return runCatching {
            (method.invoke(self) as? List<*>)?.contains(pkg) == true
        }.getOrDefault(false)
    }

    private fun isRestrictionReason(reason: String): Boolean {
        for (prefix in RESTRICTION_REASONS) {
            if (reason.startsWith(prefix)) return true
        }
        return false
    }

    // ------------------------------------------------------------ 场景：触摸与窗口

    private fun installScene(utilCls: Class<*>?, screenCls: Class<*>?): Int {
        var count = 0
        if (utilCls != null) {
            // 分屏 / 口袋工作室 / 平行窗口
            for (name in arrayOf("isInMultiWindowMode", "isInPocketStudioForUnstandard", "checkParallelWindows")) {
                Reflect.findMethod(utilCls, name, 0)?.let { method ->
                    if (hook(method) { chain ->
                            val c = config()
                            if (c.enabled && c.unlockScene) false else chain.proceed()
                        }
                    ) count++
                }
            }
            // 导航栏区域判定
            Reflect.findMethod(utilCls, "isNavigationVisible", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.unlockScene) false else chain.proceed()
                    }
                ) count++
            }
            // 输入法触摸区域：返回 null 直接跳过
            Reflect.findMethod(utilCls, "getCurrentImeTouchRegion", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.unlockScene) null else chain.proceed()
                    }
                ) count++
            }
        }
        // 缩放窗口（小窗）：短类名，找不到只跳过
        if (screenCls != null) {
            Reflect.findMethod(screenCls, "j", 0)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.unlockScene) false else chain.proceed()
                    }
                ) count++
            }
        }
        return count
    }

    // ------------------------------------------------------------ 性能：长按与智能直连

    private fun installPerf(cfgCls: Class<*>, svcCls: Class<*>?): Int {
        var count = 0
        val durations = mapOf(
            "getLongPressTime" to DirectServiceConfig.SHORT_PRESS_MS,
            "getLongPressWaitLoadTime" to DirectServiceConfig.SHORT_PRESS_LOAD_MS,
            "getLargePressWaitLoadTime" to DirectServiceConfig.SHORT_PRESS_LOAD_MS,
            "getLongPressAnimDuration" to DirectServiceConfig.SHORT_PRESS_ANIM_MS,
            "getLargePressAnimDuration" to DirectServiceConfig.SHORT_PRESS_ANIM_MS,
        )
        for ((name, value) in durations) {
            Reflect.findMethod(cfgCls, name, 0)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.shortPress) value else chain.proceed()
                    }
                ) count++
            }
        }

        // 智能直连规则会抢占普通识屏，并在 w() 里做最多 3×200ms 的主线程重试
        if (svcCls != null) {
            Reflect.findMethod(svcCls, "w", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.disableDirectSkill) true else chain.proceed()
                    }
                ) count++
            }
        }
        return count
    }

    // ------------------------------------------------------------ 边界：总开关 / 隐私 / 比价

    private fun installEdge(utilCls: Class<*>?): Int {
        var count = 0
        if (utilCls != null) {
            // 忽略小布识屏总开关
            Reflect.findMethod(utilCls, "getSwitchStatus", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.bypassSwitch) 1 else chain.proceed()
                    }
                ) count++
            }
            Reflect.findMethod(utilCls, "isOpenService", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.bypassSwitch) true else chain.proceed()
                    }
                ) count++
            }
            // 跳过隐私同意与隐私版本更新
            Reflect.findMethod(utilCls, "isNewPrivacyAgree", 0)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.bypassPrivacy) true else chain.proceed()
                    }
                ) count++
            }
            Reflect.findMethod(utilCls, "privacyNeedUpdate", 1)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.bypassPrivacy) false else chain.proceed()
                    }
                ) count++
            }
            // 商品比价应用/页面白名单
            Reflect.findMethod(utilCls, "filterPackageAndActivity", 3)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (c.enabled && c.shopAllApps) true else chain.proceed()
                    }
                ) count++
            }
        }
        return count
    }

    // ------------------------------------------------------------ 模式：儿童 / 专注 / 省电 / 禅定

    private fun installFocus(utilCls: Class<*>?, globalCls: Class<*>?): Int {
        var count = 0
        if (utilCls != null) {
            for (name in arrayOf("isInChildMode", "isInSuperPowerSaveMode", "isInZenMode")) {
                Reflect.findMethod(utilCls, name, 1)?.let { method ->
                    if (hook(method) { chain ->
                            val c = config()
                            if (c.enabled && c.unlockFocusMode) false else chain.proceed()
                        }
                    ) count++
                }
            }
        }
        // onAccessibilityEvent 里 children_mode_on / focusmode_switch 是内联读取，
        // 只能拦全局 getInt。这是系统热路径，默认关闭。
        if (globalCls != null) {
            Reflect.findMethod(globalCls, "getInt", 3)?.let { method ->
                if (hook(method) { chain ->
                        val c = config()
                        if (!c.enabled || !c.unlockFocusMode) return@hook chain.proceed()
                        val key = chain.args.getOrNull(1) as? String
                        if (key == "children_mode_on" || key == "focusmode_switch") 0 else chain.proceed()
                    }
                ) count++
            }
        }
        return count
    }

    // ------------------------------------------------------------ 开关缓存

    private fun config(): Config {
        if (++tick >= SETTING_CHECK_INTERVAL) {
            tick = 0
            cachedConfig = readConfig()
        }
        return cachedConfig
    }

    private fun readConfig(): Config {
        if (!HookEnv.settingBoolean(DirectServiceConfig.KEY_ENABLED, DirectServiceConfig.DEFAULT_ENABLED)) {
            return Config(enabled = false)
        }
        return Config(
            enabled = true,
            unlockApps = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_UNLOCK_APPS, DirectServiceConfig.DEFAULT_UNLOCK_APPS,
            ),
            unlockScene = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_UNLOCK_SCENE, DirectServiceConfig.DEFAULT_UNLOCK_SCENE,
            ),
            blockStop = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_BLOCK_STOP, DirectServiceConfig.DEFAULT_BLOCK_STOP,
            ),
            respectLocalDisable = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_RESPECT_LOCAL_DISABLE, DirectServiceConfig.DEFAULT_RESPECT_LOCAL_DISABLE,
            ),
            allowSystemUi = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_ALLOW_SYSTEM_UI, DirectServiceConfig.DEFAULT_ALLOW_SYSTEM_UI,
            ),
            shortPress = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_SHORT_PRESS, DirectServiceConfig.DEFAULT_SHORT_PRESS,
            ),
            disableDirectSkill = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_DISABLE_DIRECT_SKILL, DirectServiceConfig.DEFAULT_DISABLE_DIRECT_SKILL,
            ),
            unlockFocusMode = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_UNLOCK_FOCUS_MODE, DirectServiceConfig.DEFAULT_UNLOCK_FOCUS_MODE,
            ),
            bypassSwitch = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_BYPASS_SWITCH, DirectServiceConfig.DEFAULT_BYPASS_SWITCH,
            ),
            bypassPrivacy = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_BYPASS_PRIVACY, DirectServiceConfig.DEFAULT_BYPASS_PRIVACY,
            ),
            shopAllApps = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_SHOP_ALL_APPS, DirectServiceConfig.DEFAULT_SHOP_ALL_APPS,
            ),
        )
    }

    private fun hook(method: Method, block: (XposedInterface.Chain) -> Any?): Boolean =
        runCatching {
            HookEnv.module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? = block(chain)
            })
        }.onFailure {
            LogUtils.w(TAG, "hook", "${method.name} 挂载失败：${it.javaClass.simpleName}: ${it.message}")
        }.isSuccess
}