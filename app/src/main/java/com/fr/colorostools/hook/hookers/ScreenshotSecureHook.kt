package com.fr.colorostools.hook.hookers

import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.ref.Reflect
import com.fr.colorostools.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 功能：**解除截屏 App 的安全窗口限制**（宿主 = system_server + com.oplus.screenshot）。
 *
 * 目标现象：在银行 / 支付 / DRM 版权页等界面按截屏，系统提示
 * 「由于该应用限制，涉及隐私/版权的界面不允许截屏」，或保存下来的图是黑块。
 *
 * ## 逆向结论（ColorOS 17 / 截屏 17.9.0 / API 37，全部本机实证）
 *
 * ### 截屏 App 侧链路
 *
 * ```
 * TaskCapture#e(request)                       入口，先判 PowerManager#isScreenOn
 *   └─ TaskCapture#o(request)                  37 上 OPLUS_SCREEN_CAPTURE 可用 ⇒ 不再走 3×3 探测
 *        └─ TaskCapture#p → k6.e#q            整屏 / 窗口两条捕获路径
 *             └─ SurfaceControlCompat#b/c   API 35+ 带 excludeLayers 的 SurfaceControl 通道
 *                  └─ o2.b#a               （com.oplus.compat.api.impl.b.RegistryImpl 注册的 l2.o 实现）
 *                       ├─ OplusScreenCapture.getInstance().captureDisplay(args)
 *                       └─ if (buffer.containsSecureLayers()) buffer = null   ← 限制的直接落点
 * ```
 *
 * `buffer == null` 回到 `TaskCapture#e`，命中 `R.string.reject_on_secure_window_v3`
 * （「由于该应用限制，涉及隐私/版权的界面不允许截屏」），埋点记 `permission_denied`。
 *
 * `TaskCapture#Q`（3×3 探测截图、`null` 即视为 secure）只在
 * `AndroidVersion.isAtMost(33) || !OplusApi.OPLUS_SCREEN_CAPTURE.hasApi()` 时执行；
 * 本机 37 + framework 自带 `com.oplus.screenshot.OplusScreenCapture` ⇒ 该探测不跑，
 * 不需要为它单独挂钩。
 *
 * ### 限制的根在 Surface，不在截屏 App
 *
 * `containsSecureLayers()` 只是转发 `ScreenCaptureInternal.ScreenshotHardwareBuffer`
 * 的字段 —— 它表示 SurfaceFlinger 的截图结果里**确实存在 secure layer**（该区域已被涂黑）。
 * 因此只在 App 侧把该返回值改成 false 只能拿到「不弹提示的黑图」；
 * 要让像素真正可见，必须让 secure layer 从一开始就不是 secure。
 *
 * ### system_server 侧总闸
 *
 * ```
 * WindowState#isSecureLocked()Z
 *   ├─ if (mWmService.getDisableSecureWindows()) return false;          ← 系统自带总闸
 *   ├─ if ((mAttrs.flags & FLAG_SECURE) != 0) return true;
 *   ├─ if (mWmService.mSensitiveContentPackages.shouldBlockScreenCaptureForApp(...)) return true;
 *   └─ return !DevicePolicyCache.getInstance().isScreenCaptureAllowed(mShowUserId);
 * ```
 *
 * `getDisableSecureWindows()` 只返回 `WindowManagerService.mDisableSecureWindows`
 * （本机 `dumpsys window` 实测字段存在，值 false）。置 true 后：
 * - `WindowState#isSecureLocked` 与 `Task#isSecure` 同步变 false；
 * - 新建窗口在 `setInitialSurfaceControlProperties` 里按 false 设置 SurfaceControl；
 * - 已有窗口由 `RootWindowContainer#refreshSecureSurfaceState()` 遍历
 *   `setSecureLocked(false)` → `SurfaceControl.Transaction#setSecure(layer, false)`。
 *
 * 官方的设置入口 `WindowManagerService$SettingsObserver#updateDisableSecureWindows`
 * 第一行就要求 `ro.debuggable=1`，正式机永远不会启用该开关，所以只能由模块写字段。
 *
 * ## 实现（性能优先）
 *
 * 1. **主路径：写内存字段**。在 `WindowManagerService` 构造器 post 里
 *    `mDisableSecureWindows = true`，并调用一次 `refreshSecureSurfaceState()`。
 *    字段写只发生一次，之后所有 `isSecureLocked` 直接走系统自己的
 *    `if (getDisableSecureWindows()) return false` 分支 —— **热路径上没有任何模块回调**。
 * 2. **开关兜底：hook getter**。`getDisableSecureWindows()` 是实例方法，
 *    回调里维护「开关开 ⇒ 字段 true；开关关 ⇒ 字段 false」的状态机。
 *    只在状态切换时写字段并刷一次 Surface，平时只做一次 volatile / AtomicBoolean 读。
 *    开关值每 [SETTING_CHECK_INTERVAL] 次热路径调用才读一次 remote prefs，
 *    避免每帧走 SharedPreferences 的锁。
 * 3. **App 侧兜底：`window_secure` 恒 false**。即使某个窗口因策略未被 system 侧刷新，
 *    截屏 App 也不会再把整张结果丢弃。该钩子只在截屏时调用一次，零常驻开销。
 *
 * ## ⚠️ 17.11.8 升级踩的坑（本文件已修，勿回退）
 *
 * 旧实现挂 `com.oplus.screenshot.OplusScreenCapture$ScreenshotHardwareBuffer#containsSecureLayers()`，
 * 而 17.11.8 起**这个方法已从截屏 App 里删除**。更隐蔽的是：该同全限定名的类存在于
 * **oplus-framework.jar**，于是 `Class.forName` 仍能成功、钩子照常装上并打「已挂」锚点日志，
 * 而截屏 App 自己**根本不调用它** —— 表现为「日志显示安装成功、功能依旧失效」的假成功。
 *
 * 新版判定链路（`com.oplus.screenshot.screenshot.task.b#h`，混淆名）：
 *
 * ```
 * dumpsys window screenshot  →  {"window_secure":..., "secure_name":[...]}
 *   └─ JSONObject#getBoolean("window_secure")
 *        ├─ 为 1 ⇒ 上报 permission_denied + 提示 reject_on_secure_window_v3，返回 null
 *        └─ 否则继续 3×3 像素探测（x12#J → SurfaceControl 小区域截图）
 * ```
 *
 * system 侧总闸生效时 secure layer 已不 secure，像素探测取到的是正常内容，不会误判。
 * 所以 App 侧只需拦 `window_secure` 这一个键。
 *
 * 全程不新增线程、不轮询、不注册广播 / ContentObserver；不做 DexKit 扫描；
 * 字段名 / 方法名 / 类名都是已实证的稳定名，类或方法缺失时只记一条日志并跳过。
 *
 * ## 副作用（与功能语义一致）
 *
 * `getDisableSecureWindows = true` 是「全局禁用 secure 窗口」的系统语义：
 * 最近任务快照、无障碍读屏、其它截屏/录屏通道也会看到原本 secure 的内容。
 * 关掉开关会写回 false 并再刷一次 Surface，恢复原生行为（内存态，重启设备同样恢复）。
 */
internal object ScreenshotSecureHook {

    private const val TAG = "ScreenshotSecure"

    private const val CLS_WMS = "com.android.server.wm.WindowManagerService"

    /**
     * 截屏 App 侧判定入口：`org.json.JSONObject#getBoolean(String)`。
     *
     * 17.11.8 起宿主不再用 `ScreenshotHardwareBuffer#containsSecureLayers()` 判丢弃，
     * 改为先 `dumpsys window screenshot` 拿窗口 JSON、读 `window_secure` 键，为 1 就直接
     * 丢弃并上报 `permission_denied`（见 `screenshot.task.b#h`）。
     * 键名与 `JSONObject` 都是稳定名，比混淆的 `screenshot.task.b` / `ku` 耐升级。
     */
    private const val CLS_JSON_OBJECT = "org.json.JSONObject"

    private const val METHOD_DISABLE_SECURE = "getDisableSecureWindows"
    private const val METHOD_REFRESH_SECURE = "refreshSecureSurfaceState"
    private const val METHOD_GET_BOOLEAN = "getBoolean"

    /** 宿主判「窗口是否 secure」用的 JSON 键 */
    private const val KEY_WINDOW_SECURE = "window_secure"

    private const val FIELD_DISABLE_SECURE = "mDisableSecureWindows"
    private const val FIELD_ROOT = "mRoot"

    /**
     * 开关采样间隔（按 `getDisableSecureWindows` 的调用次数计）。
     *
     * 该 getter 在窗口 relayout / prepareSurfaces 路径上每帧至少一次；64 次约等于
     * 1 秒。也就是说拨动开关后最迟 1 秒内生效，而 SharedPreferences 读取频率从
     * 60 次/秒降到约 1 次/秒。
     */
    private const val SETTING_CHECK_INTERVAL = 64

    /** 当前 WMS 实例（构造器 post 捕获，getter 回调兜底刷新） */
    @Volatile
    private var wms: Any? = null

    /** 字段当前是否已被我们置 true（避免每帧重复反射写） */
    private val applied = AtomicBoolean(false)

    /** 字段写入失败只记一次：失败后退化为 getter 返回值，热路径仍只有一次布尔返回 */
    private val fieldBroken = AtomicBoolean(false)

    /** 开关缓存；安装时初始化，之后低频刷新 */
    @Volatile
    private var enabledCache = false

    // ------------------------------------------------------------ system_server

    fun installInSystemServer() {
        enabledCache = HookEnv.settingBoolean(ScreenshotSecureConfig.KEY_ENABLED, false)
        val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_WMS)
        if (cls == null) {
            LogUtils.w(TAG, "installInSystemServer", "$CLS_WMS 不存在，跳过")
            return
        }

        // 1) WMS 构造器 post：捕获实例 + 写字段 + 刷一次已存在窗口（此时通常还没有窗口）
        var ctorHooked = 0
        for (ctor in cls.declaredConstructors) {
            runCatching {
                ctor.isAccessible = true
                HookEnv.module.hook(ctor).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        val self = chain.thisObject
                        if (self != null) {
                            wms = self
                            // 仅在开关开启时才应用（关着就什么都不做，行为与原生一致）
                            if (enabled()) applyIfEnabled(self)
                        }
                        return result
                    }
                })
                ctorHooked++
            }
        }
        if (ctorHooked == 0) {
            LogUtils.w(TAG, "installInSystemServer", "WMS 构造器未挂上，改由 getter 首次调用时应用")
        }

        // 2) getter：开关状态机 + 字段兜底
        val getter = Reflect.findMethod(cls, METHOD_DISABLE_SECURE, 0)
        if (getter == null) {
            LogUtils.e(
                TAG, "installInSystemServer",
                "WindowManagerService#$METHOD_DISABLE_SECURE() 不存在，截屏限制无法解除",
            )
            return
        }
        val ok = runCatching {
            HookEnv.module.hook(getter).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val self = chain.thisObject
                    if (self != null && wms == null) wms = self
                    // 稳态（已生效）时本分支每帧都被调：只用一次原子读就返回，
                    // 不再付 `enabled()` 的计数器与 volatile 读。
                    if (applied.get()) return true
                    if (enabled()) {
                        if (self != null) applyIfEnabled(self)
                        return true
                    }
                    if (self != null) restoreIfApplied(self)
                    return chain.proceed()
                }
            })
        }.onFailure {
            LogUtils.e(TAG, "installInSystemServer", "挂 getter 失败：${it.javaClass.simpleName}: ${it.message}")
        }.isSuccess
        if (ok) {
            LogUtils.anchor(
                TAG, "installInSystemServer",
                "已挂 WindowManagerService#$METHOD_DISABLE_SECURE（构造器 $ctorHooked 个 + getter）",
            )
        }
    }

    /** 开关开：字段置 true（只做一次）并刷新 Surface 状态 */
    private fun applyIfEnabled(instance: Any) {
        // 开关由调用方判过（或本函数在安装期被调），这里不再读 prefs ——
        // 原先多读一次会让 `enabled()` 的采样计数器被双倍消耗。
        if (applied.get()) return
        if (!fieldBroken.get()) {
            if (Reflect.setField(instance, FIELD_DISABLE_SECURE, true)) {
                refreshSecureSurface(instance)
                LogUtils.i(TAG, "apply", "mDisableSecureWindows=true，已刷新 secure Surface 状态")
            } else if (fieldBroken.compareAndSet(false, true)) {
                // getter 钩子已直接返回 true，功能仍然生效；只是热路径多一次回调
                LogUtils.w(TAG, "apply", "写 $FIELD_DISABLE_SECURE 失败，退化为 getter 返回值")
            }
        }
        applied.set(true)
    }

    /** 开关关：字段写回 false（只做一次）并恢复原生 Surface 状态 */
    private fun restoreIfApplied(instance: Any) {
        if (!applied.get()) return
        if (!fieldBroken.get()) {
            if (!Reflect.setField(instance, FIELD_DISABLE_SECURE, false)) {
                if (fieldBroken.compareAndSet(false, true)) {
                    LogUtils.w(TAG, "restore", "写 $FIELD_DISABLE_SECURE 失败，保留 getter 原值语义")
                }
                return
            }
            refreshSecureSurface(instance)
            LogUtils.i(TAG, "restore", "mDisableSecureWindows=false，已恢复原生 secure 状态")
        }
        applied.set(false)
    }

    /**
     * 遍历所有窗口重算 secure 标记。
     *
     * 与系统自己的 `SettingsObserver#updateDisableSecureWindows` 同一路径：
     * `mRoot.refreshSecureSurfaceState()`。只有「字段从 false 变 true / 反向」的
     * 切换点会执行，平时不跑；单次开销是 O(窗口数)，远小于一帧的合成成本。
     */
    private fun refreshSecureSurface(instance: Any) {
        val root = Reflect.getField(instance, FIELD_ROOT) ?: return
        val method = Reflect.findMethodDeep(root.javaClass, METHOD_REFRESH_SECURE, 0) ?: return
        runCatching {
            method.isAccessible = true
            method.invoke(root)
        }.onFailure {
            LogUtils.w(TAG, "refresh", "refreshSecureSurfaceState 调用失败：${it.message}")
        }
    }

    // ------------------------------------------------------------ 截屏 App

    fun installInScreenshotApp() {
        enabledCache = HookEnv.settingBoolean(ScreenshotSecureConfig.KEY_ENABLED, false)
        val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_JSON_OBJECT)
        if (cls == null) {
            LogUtils.w(TAG, "installInScreenshotApp", "$CLS_JSON_OBJECT 不存在，跳过 App 侧兜底")
            return
        }
        val method = Reflect.findMethod(cls, METHOD_GET_BOOLEAN, 1, mapOf(0 to "String"))
        if (method == null) {
            LogUtils.w(
                TAG, "installInScreenshotApp",
                "$CLS_JSON_OBJECT#$METHOD_GET_BOOLEAN(String) 不存在，跳过 App 侧兜底",
            )
            return
        }
        val ok = runCatching {
            HookEnv.module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    // 只在问 window_secure 时改判，其余键（含宿主自己的其它 JSON 读取）原样放行
                    if (chain.getArg(0) == KEY_WINDOW_SECURE &&
                        HookEnv.settingBoolean(ScreenshotSecureConfig.KEY_ENABLED, false)
                    ) {
                        return false
                    }
                    return chain.proceed()
                }
            })
        }.onFailure {
            LogUtils.w(TAG, "installInScreenshotApp", "挂 $METHOD_GET_BOOLEAN 失败：${it.message}")
        }.isSuccess
        if (ok) {
            LogUtils.anchor(
                TAG, "installInScreenshotApp",
                "已挂 JSONObject#$METHOD_GET_BOOLEAN（$KEY_WINDOW_SECURE 恒 false，不再丢弃含安全层的截图）",
            )
        }
    }

    // ------------------------------------------------------------ 开关缓存

    /** 采样计数器（原子）：本函数在每帧的 getter 上被调用，非原子自增会丢计数、导致采样更频繁 */
    private val tick = java.util.concurrent.atomic.AtomicInteger(0)

    private fun enabled(): Boolean {
        if (tick.incrementAndGet() >= SETTING_CHECK_INTERVAL) {
            tick.set(0)
            enabledCache = HookEnv.settingBoolean(ScreenshotSecureConfig.KEY_ENABLED, false)
        }
        return enabledCache
    }
}