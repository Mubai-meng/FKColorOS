package com.fr.colorostools.hook.hookers

import android.content.Context
import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.ref.Reflect
import com.fr.colorostools.utils.DexkitUtils
import com.fr.colorostools.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections

/**
 * 功能：**解除小布识屏（`com.coloros.colordirectservice`）的应用与页面限制**。
 *
 * ## 逆向结论（ColorOS 17 / 小布识屏 17.7.14 / API 37）
 *
 * 限制收敛在三个稳定类里：
 *
 * ```
 * ConfigTextASFileReader#isEnableApp(pkg)              应用白名单总闸（默认只有白名单应用可识屏）
 * ConfigTextASFileReader#getBlackAppsList / getBlackActivityList / getBlackWidgetList /
 *   getOcrBlackAppsList / getIgnoreWidgetsList / getNotAllowConfigSceneActivityList
 * ColorTextAccessibilityService#p(pkg)                 自身 / 系统界面拒绝
 * ColorTextAccessibilityService#yn0.invoke()           长按入口，命中名单后 h() 停止服务
 * ```
 *
 * `isEnableApp` 放行后，`yn0` / `C()` 里「应用不支持」的停止会自然放行；
 * 名单 getter 清空后各处 `contains` 不再命中。场景类判定（分屏、输入法区域、
 * 儿童模式等）不在此模块处理，保持原生行为。
 *
 * ## 17.7.16 新增的 BlackCheckHandler 名单层
 *
 * 17.7.16 在 `DirectEntranceHandler.handleIntent` 的入口增加 `checkBlack`：先从
 * `BlackCheckHandler` 取「功能黑名单 / 手势黑名单」，全部应用命中 `needIntercept=true`
 * 时直接弹「该页面暂不支持」并结束。功能黑名单的预制数据来自 APK 内
 * `assets/default_blacklist.json`（`type=1` 即命中），拨号 `com.android.contacts`、
 * 主题商店 `com.heytap.themestore` 等系统应用都在其中——只清 `ConfigTextASFileReader`
 * 的名单无法覆盖这一层，日志表现为 `DirectEntranceHandler: blacklistCheck false`。
 *
 * 这里挂 `BlackCheckHandler.getFunctionBlackList/getGestureBlackList` 两个入口，
 * 命中时返回逐个应用 `needIntercept=false` 的 `BlacklistInfo` 列表：只撤销名单判定，
 * `checkBlack` 里的分享页、分屏/悬浮窗、小游戏、游戏模式等其它判定保持原生。
 *
 * ## 实现原则（性能/功耗）
 *
 * - 全部钩子只做「开关缓存读 + 常量返回」，热路径无反射、无分配、无锁；
 * - 名单 getter 返回 `Collections.emptyList()` 单例，零分配；
 * - 开关每 [SETTING_CHECK_INTERVAL] 次调用采样一次 remote prefs，其余走 volatile 缓存；
 * - 不新增线程、不轮询、不注册广播 / ContentObserver；
 * - 类名 `ConfigTextASFileReader` / `ColorTextAccessibilityService` / `CommonUtils` 均未混淆；
 *   `BlacklistInfo`（混淆名 `t00`）只在装钩子时解析一次，直连类名不中才走 DexKit 兜底。
 *
 * ## 副作用边界
 *
 * - `isEnableApp` 放行后，银行、支付等原本禁止识屏的界面也会被读取（功能语义）；
 * - 系统界面 / 桌面默认仍保留原生拒绝，避免抢占桌面长按菜单。
 */
internal object DirectServiceUnlockHook {

    private const val TAG = "DirectServiceUnlock"

    private const val CLS_CFG = "com.coloros.direct.setting.romupdate.ConfigTextASFileReader"
    private const val CLS_SVC = "com.coloros.colordirectservice.ColorTextAccessibilityService"
    private const val CLS_UTIL = "com.coloros.direct.setting.util.CommonUtils"

    /** BlackCheckHandler 的两个入口（17.7.16 实证：小写单字母类，方法 a=功能名单 / b=手势名单） */
    private const val CLS_BLACK_HELPER = "com.coloros.colordirectservice.identify.a"

    /** BlacklistInfo 混淆名（字段 a=包名 b=needIntercept c=isFeatureBlacklist d=fingerBlackDevice） */
    private const val CLS_BLACKLIST_INFO = "t00"
    private const val BLACKLIST_INFO_TAG = "BlacklistInfo(packageName="
    private const val INNER_BLACK_FUNCTION = "com.coloros.colordirectservice.identify.BlackCheckHandler\$getFunctionBlackList\$2"
    private const val INNER_BLACK_GESTURE = "com.coloros.colordirectservice.identify.BlackCheckHandler\$getGestureBlackList\$2"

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

    private const val SETTING_CHECK_INTERVAL = 64

    private val EMPTY: List<String> = Collections.emptyList()

    @Volatile
    private var cachedConfig = Config()

    /** 非原子计数器：最坏多读几次设置，无副作用 */
    private var tick = 0

    private data class Config(
        val enabled: Boolean = false,
        val unlockApps: Boolean = true,
        val allowSystemUi: Boolean = false,
        val shortPress: Boolean = true,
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

        var count = 0
        count += installCore(cfgCls, svcCls)
        count += installPress(cfgCls)
        count += installShop(utilCls)
        count += installBlackCheck()

        LogUtils.anchor(
            TAG, "install",
            "小布识屏解锁已装 $count 个钩子（进程 ${HookEnv.currentPkg}，总开关 ${if (cachedConfig.enabled) "开" else "关"}）",
        )
    }

    // ------------------------------------------------------------ 核心：应用与页面名单

    private fun installCore(cfgCls: Class<*>, svcCls: Class<*>?): Int {
        var count = 0

        // 应用白名单总闸：直接放行。EXCLUDED 保留原生判定，避免桌面/系统界面误触。
        Reflect.findMethod(cfgCls, "isEnableApp", 1)?.let { method ->
            if (hook(method) { chain ->
                    val c = config()
                    if (!c.enabled || !c.unlockApps) return@hook chain.proceed()
                    val pkg = chain.getArg(0) as? String
                    if (pkg == null) return@hook chain.proceed()
                    if (pkg in EXCLUDED && !c.allowSystemUi) return@hook chain.proceed()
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
                        val pkg = chain.getArg(0) as? String
                        if (pkg == null) return@hook chain.proceed()
                        if (pkg in EXCLUDED && !c.allowSystemUi) return@hook chain.proceed()
                        false
                    }
                ) count++
            }
        }
        return count
    }

    // ------------------------------------------------------------ BlackCheckHandler 名单层

    /**
     * 17.7.16 的 `DirectEntranceHandler.checkBlack` 在应用白名单之前还有一层
     * `BlackCheckHandler` 名单判定；预制黑名单（assets/default_blacklist.json）里的
     * `type=1` 应用会在此被整体拒绝。拦截两个静态入口并直接返回全量 `needIntercept=false`
     * 的结果，保留 `checkBlack` 里分享页/分屏/小游戏/游戏模式等其它判定。
     */
    private fun installBlackCheck(): Int {
        val infoCls = resolveBlacklistInfoClass()
        if (infoCls == null) {
            LogUtils.w(TAG, "installBlackCheck", "BlacklistInfo 类不存在，跳过 BlackCheckHandler 名单直通")
            return 0
        }
        val ctor = Reflect.findConstructorByShape(
            infoCls,
            listOf(String::class.java, Boolean::class.javaPrimitiveType),
        )
        if (ctor == null) {
            LogUtils.w(TAG, "installBlackCheck", "BlacklistInfo(String,boolean) 构造器不存在，跳过")
            return 0
        }

        val methods = resolveBlackCheckMethods()
        if (methods.isEmpty()) {
            LogUtils.w(TAG, "installBlackCheck", "BlackCheckHandler 名单入口不存在，跳过")
            return 0
        }

        var count = 0
        for (method in methods) {
            if (hook(method) { chain ->
                    val c = config()
                    if (!c.enabled || !c.unlockApps) return@hook chain.proceed()
                    val raw = chain.getArg(1) as? List<*> ?: return@hook chain.proceed()
                    val packages = raw.filterIsInstance<String>()
                    if (packages.size != raw.size || packages.isEmpty()) return@hook chain.proceed()
                    if (!c.allowSystemUi && packages.any { it in EXCLUDED }) return@hook chain.proceed()
                    val list = ArrayList<Any?>(packages.size)
                    for (pkg in packages) {
                        val item = runCatching { ctor.newInstance(pkg, false) }.getOrNull()
                            ?: return@hook chain.proceed()
                        list.add(item)
                    }
                    list
                }
            ) count++
        }
        return count
    }

    /**
     * 两个入口：`com.coloros.colordirectservice.identify.a#a(context, pkgList, cont)`
     * 与 `#b(context, pkgList, cont)`。类名或方法名被 R8 换掉时，用「谁构造了
     * BlackCheckHandler$getFunctionBlackList$2 / $getGestureBlackList$2」按 DexKit 反查。
     */
    private fun resolveBlackCheckMethods(): List<Method> {
        val direct = Reflect.classOrNull(HookEnv.classLoader, CLS_BLACK_HELPER)
        val found = mutableListOf<Method>()
        if (direct != null) {
            for (name in arrayOf("a", "b")) {
                direct.declaredMethods.firstOrNull { m ->
                    Modifier.isStatic(m.modifiers) && m.name == name && m.parameterCount == 3 &&
                        m.parameterTypes[0] == Context::class.java &&
                        m.parameterTypes[1] == List::class.java &&
                        m.parameterTypes[2].simpleName == "Continuation" &&
                        m.returnType == Any::class.java
                }?.let { found.add(it) }
            }
        }
        if (found.size == 2) return found

        val apk = HookEnv.hostApkPath() ?: return found
        val hits = mutableListOf<Pair<String, String>>()
        runCatching {
            DexkitUtils.create(apk) { bridge ->
                for (inner in arrayOf(INNER_BLACK_FUNCTION, INNER_BLACK_GESTURE)) {
                    bridge.findMethod {
                        matcher {
                            addInvoke {
                                name("<init>")
                                declaredClass(inner)
                            }
                        }
                    }.firstOrNull()?.let { hits.add(it.className to it.methodName) }
                }
            }
        }.onFailure {
            LogUtils.w(TAG, "installBlackCheck", "DexKit 定位名单入口失败：${it.javaClass.simpleName}: ${it.message}")
        }
        return hits.mapNotNull { (clsName, methodName) ->
            Reflect.classOrNull(HookEnv.classLoader, clsName)
                ?.declaredMethods
                ?.firstOrNull { it.name == methodName && it.parameterCount == 3 }
        }.distinct()
    }

    private fun resolveBlacklistInfoClass(): Class<*>? {
        val direct = Reflect.classOrNull(HookEnv.classLoader, CLS_BLACKLIST_INFO)
        if (direct != null && isBlacklistInfo(direct)) return direct

        val apk = HookEnv.hostApkPath() ?: return null
        var className: String? = null
        runCatching {
            DexkitUtils.create(apk) { bridge ->
                className = bridge.findMethod {
                    matcher {
                        usingStrings(BLACKLIST_INFO_TAG)
                        returnType(String::class.java)
                    }
                }.firstOrNull()?.className
            }
        }.onFailure {
            LogUtils.w(TAG, "installBlackCheck", "DexKit 定位 BlacklistInfo 失败：${it.javaClass.simpleName}: ${it.message}")
        }
        return Reflect.classOrNull(HookEnv.classLoader, className ?: return null)
            ?.takeIf { isBlacklistInfo(it) }
    }

    private fun isBlacklistInfo(cls: Class<*>): Boolean {
        val fields = cls.declaredFields
        return fields.size == 4 &&
            fields.any { it.type == String::class.java } &&
            fields.count { it.type == Boolean::class.javaPrimitiveType } == 2 &&
            fields.any { it.type == Integer.TYPE }
    }

    // ------------------------------------------------------------ 长按触发参数

    private fun installPress(cfgCls: Class<*>): Int {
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
        return count
    }

    // ------------------------------------------------------------ 商品比价白名单

    private fun installShop(utilCls: Class<*>?): Int {
        if (utilCls == null) return 0
        val method = Reflect.findMethod(utilCls, "filterPackageAndActivity", 3) ?: return 0
        return if (hook(method) { chain ->
                val c = config()
                if (c.enabled && c.shopAllApps) true else chain.proceed()
            }
        ) 1 else 0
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
            allowSystemUi = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_ALLOW_SYSTEM_UI, DirectServiceConfig.DEFAULT_ALLOW_SYSTEM_UI,
            ),
            shortPress = HookEnv.settingBoolean(
                DirectServiceConfig.KEY_SHORT_PRESS, DirectServiceConfig.DEFAULT_SHORT_PRESS,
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