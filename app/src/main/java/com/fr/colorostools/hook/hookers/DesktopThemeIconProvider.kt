package com.fr.colorostools.hook.hookers

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageItemInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.LruCache
import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.ref.Reflect
import com.fr.colorostools.utils.LogUtils
import org.json.JSONObject
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 「桌面当前主题图标」解析器（宿主 `com.android.systemui`）。
 *
 * ## 拿到的到底是什么
 *
 * ColorOS 桌面上的图标并不是 APK 里的 `ic_launcher`，而是**主题包**渲染出来的：
 * 内核入口是 framework 里的隐藏类 `android.app.UxIconPackageManagerExt`，它的
 * `loadItemIcon(PackageItemInfo, ApplicationInfo, boolean): Drawable` 会依次尝试
 *
 * 1. 花式图标（`FancyIconLoaderHelper`）；
 * 2. 用户自定义图标（`/data/oplus/uxicons/choose/<pkg>.png`，联系人特判 `dialer_<pkg>.png`）；
 * 3. 主题图标包 / 当前主题样式（`OplusUXIconLoadHelper` → `OplusUXIconLoaderImpl#loadUxIcon`）；
 * 4. 全都不命中才回退 APK 原始 `ic_launcher`。
 *
 * 也就是说**调一次 `loadItemIcon` 就同时覆盖了「主题图标」「自定义图标」两种情况**，
 * 这正是「图标来源跟随桌面当前主题图标」要的语义，无需自己再判断主题模式
 * （矩形 / 圆形 / 暗色补偿都由 ColorOS 内部处理）。
 *
 * ## 为什么必须传 `ActivityInfo` 而不是 `ApplicationInfo`
 *
 * 桌面是按 **activity 维度**套主题图标的（同一个包的不同入口可以有不同图标）。
 * `loadItemIcon` 第一个参数是 `PackageItemInfo`，传 `ApplicationInfo` 只会拿到
 * 应用级默认图标 ⇒ 与桌面显示不一致。所以优先用 `LauncherApps#getActivityList`
 * 拿到真实的启动 `ActivityInfo`，取不到才回退 `ApplicationInfo`。
 *
 * ## 缓存
 *
 * 状态栏图标刷新是高频路径（每条通知每次更新都会问），而 `loadItemIcon` 是
 * 「反射 + 主题包查表 + 位图化」的重活。这里用两层：
 *
 * - **配置快照**（[ThemeSnapshot]）300ms 内复用 —— 换主题 / 切深浅色后最多 300ms 生效；
 * - **位图 LRU**（4MiB）键 = 包名 + 用户 + 目标尺寸 + 配置快照 —— 配置一变键就变，
 *   天然失效，**不需要 TTL 也不会拿到旧主题的图**。
 */
internal object DesktopThemeIconProvider {

    private const val TAG = "DesktopThemeIcon"

    /** framework 里的隐藏入口类（ColorOS 专属） */
    private const val CLS_UX_ICON_PM_EXT = "android.app.UxIconPackageManagerExt"

    /** 透明判定阈值：alpha 不超过它算「空白」，用于裁掉图标四周的自适应边距 */
    private const val ALPHA_THRESHOLD = 8

    /**
     * 位图缓存上限（KiB）。
     *
     * 8 MiB 的依据：最常用的两种尺寸是 70px（状态栏）与 168px（通知行），
     * ARGB_8888 分别约 19 KiB / 110 KiB；按「30 个常用包 × 2 尺寸」估算约 4 MiB，
     * 留一倍余量。缓存值偏小会让 miss 变频繁，而每次 miss 要跑一遍
     * `loadItemIcon` + 裁透明边 + 平滑圆角裁切（多次位图分配），比多存几 MB 贵得多。
     */
    private const val CACHE_KIB = 8 * 1024

    /** 配置快照复用窗口（ms） */
    private const val SNAPSHOT_TTL_MS = 300L

    /**
     * 「解析失败」缓存的存活时间（ms）。
     *
     * 不能永久缓存：宿主刚起动那几秒 `LauncherApps` / `PackageManager` 可能还没就绪，
     * 那时的失败是**暂时的**。永久记住会让整个运行期都不再重试（v1.5.14 实测踩中）。
     */
    private const val MISS_TTL_MS = 8_000L

    /** 渲染尺寸夹取范围（过小看不清、过大白占内存） */
    private const val SIZE_MIN = 48
    private const val SIZE_MAX = 192

    /**
     * `(PackageItemInfo, ApplicationInfo)` 缓存的存活时间（ms）。
     *
     * 这两者与「主题」无关（只跟包本身有关），但 [resolve] 的位图缓存键含主题印章 ⇒
     * 一换主题/图标包/深浅色，**所有包**的位图键全变、全部 miss。若不单独缓存这一层，
     * 换一次主题就是「每个通知包各两次跨进程 binder」（`getApplicationInfo` +
     * `LauncherApps#getActivityList`）的续航尖峰。带 TTL 是为了让包升级/卸载后能自愈。
     */
    private const val ITEM_INFO_TTL_MS = 60_000L

    /**
     * 裁掉空白后内容占画布的比例。
     *
     * 取 0.9 而不是 1.0：状态栏图标旁边还有信号/WiFi 等系统图标，桌面图标若顶满
     * view 边缘会显得「更大一号」。留 5% 单边边距视觉上刚好齐平。
     */
    private const val CONTENT_RATIO = 0.9f

    /**
     * 桌面图标形状配置（`Settings.Secure["com.oplus.icons.icon_config"]`）。
     *
     * 形如 `{"smooth_corner": 30, "smooth_corner_g2": 53.57143, "min_corner": 30, ...}`，
     * 由「设置 → 壁纸与个性化 → 图标 → 圆角大小」写入。
     * `smooth_corner` 是**圆角占图标边长的百分比**（30 ⇒ 30%），因此可以跨尺寸缩放：
     * 通知图标只要按同一比例切圆角，形状就与桌面一致。
     */
    private const val KEY_ICON_CONFIG = "com.oplus.icons.icon_config"

    private const val JSON_SMOOTH_CORNER = "smooth_corner"

    private const val JSON_SMOOTH_WEIGHT = "smooth_weight"

    /**
     * 桌面画图标路径的基准尺寸。
     *
     * `tqb#e` 里固定传 `150f` 给 `v7c#d/f`，而 `smooth_corner` 与该值**同量纲**：
     * 默认 30 / 150 = 20% 的圆角占比。
     *
     * ⚠️ 不能把它当 dp 再除图标 dp 尺寸（2026-12-10 踩坑）：
     * 之前用 `cornerDp * (iconSizeDp / 60f)` 得 10，当拼像素传给
     * `addSmoothRoundRect`，70px 图标的圆角只有 10px（十四%），视觉上就是方形。
     */
    private const val ICON_BASE_SIZE = 150f

    /** 读不到配置时的兜底圆角（dp，与 ColorOS 默认主题接近） */
    private const val DEFAULT_CORNER_DP = 30f

    /** 圆角配置缓存存活时间（ms）：用户拖动滑块后要能及时跟上 */
    /** 形状配置缓存存活时间（ms）：拖滑块后最迟 2s 生效，稳态下降低跨进程读取频率 */
    private const val CORNER_TTL_MS = 2_000L

    /** 圆角诊断日志上限：只用来确认首次适配是否生效，不需要长期输出 */
    private const val ROUNDED_DIAG_LIMIT = 8

    /** `com.oplus.graphics.OplusPath`（framework 层平滑圆角路径生成器） */
    private const val CLS_OPLUS_PATH = "com.oplus.graphics.OplusPath"

    /** framework 层新版平滑圆角适配器 */
    private const val CLS_OPLUS_PATH_ADAPTER = "com.oplus.graphics.OplusPathAdapter"

    /** 读不到配置时的兜底超椭圆曲率（与 ColorOS 默认值一致） */
    private const val DEFAULT_SMOOTH_WEIGHT = 0.99f

    private val PAINT = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // ------------------------------------------------------------------ 缓存

    private data class CacheKey(
        val pkg: String,
        val userId: Int,
        val sizePx: Int,
        val uiMode: Int,
        val themeChanged: Long,
        val themeChangedFlags: Long,
        val uxIconConfig: Long,
        /** 圆角值（dp）的千分位：拖「圆角大小」滑块后必须让旧位图失效，否则形状不跟手 */
        val cornerPermille: Int,
    )

    private val bitmapCache = object : LruCache<CacheKey, Bitmap>(CACHE_KIB) {
        override fun sizeOf(key: CacheKey, value: Bitmap): Int =
            ((value.allocationByteCount + 1023) / 1024).coerceAtLeast(1)
    }

    /** 已成功解析出主题图标的 `pkg|userId`，供着色修正快速判定（不做反射） */
    private val resolvedKeys = object : LruCache<String, Boolean>(512) {}

    /**
     * 「解析失败」缓存：值 = 失败时刻（`uptimeMillis`），超过 [MISS_TTL_MS] 自动重试。
     *
     * 缓存是必要的 —— `getIcon` 是每条通知每次刷新都会走的热路径，若不缓存 miss，
     * 任何一个拿不到主题图标的包都会每次重跑「反射 + 主题包查表 + 位图化」一整套。
     * 但**必须带 TTL**：宿主冷启动头几秒服务没就绪时的失败是暂时的，
     * 永久缓存会让功能整个运行期都不生效。
     */
    private val missCache = object : LruCache<CacheKey, Long>(256) {}

    /** `pkg|userId` → `(PackageItemInfo, ApplicationInfo)`，见 [ITEM_INFO_TTL_MS] */
    private val itemInfoCache = object : LruCache<String, ItemInfoEntry>(128) {}

    private class ItemInfoEntry(
        val at: Long,
        val pair: Pair<PackageItemInfo, ApplicationInfo>,
    )

    /**
     * `LauncherApps` 服务句柄。
     *
     * `Context#getSystemService` 每次都要过 `SystemServiceRegistry` 的 map（还要做类型
     * 转换与缓存查表）；取图是热路径，句柄缓存住即可。**失败时不缓存** —— 宿主刚起动时
     * 服务可能还没注册，缓存 null 会让整个运行期都取不到（[missCache] 的 8s 重试也就白做了）。
     */
    @Volatile
    private var launcherAppsCache: LauncherApps? = null

    // ------------------------------------------------------------------ 对外

    /**
     * 解析 [pkg] 的桌面主题图标位图。
     *
     * 返回 null 表示「拿不到主题图标」——调用方应保留宿主原始图标，**不要**用别的图顶替。
     */
    fun resolve(context: Context, pkg: String, userId: Int, sizePx: Int): Bitmap? {
        if (pkg.isEmpty()) return null
        val size = sizePx.coerceIn(SIZE_MIN, SIZE_MAX)
        val snapshot = snapshot(context)
        val key = CacheKey(
            pkg = pkg,
            userId = userId,
            sizePx = size,
            uiMode = snapshot.uiMode,
            themeChanged = snapshot.themeChanged,
            themeChangedFlags = snapshot.themeChangedFlags,
            uxIconConfig = snapshot.uxIconConfig,
            cornerPermille = (cornerDp(context) * 10).toInt(),
        )
        bitmapCache.get(key)?.let { return it }
        val missAt = missCache.get(key)
        if (missAt != null && SystemClock.uptimeMillis() - missAt < MISS_TTL_MS) return null
        val bitmap = loadBitmap(context, pkg, userId, size) ?: run {
            missCache.put(key, SystemClock.uptimeMillis())
            return null
        }
        bitmapCache.put(key, bitmap)
        resolvedKeys.put(resolvedKey(pkg, userId), true)
        return bitmap
    }

    /** 该包在该用户下是否有可用的主题图标（只看解析记录，零反射，热路径友好） */
    fun isResolved(pkg: String, userId: Int): Boolean =
        resolvedKeys.get(resolvedKey(pkg, userId)) == true

    /**
     * 当前主题 / 图标包 / 深浅色配置的印章。
     *
     * [DesktopThemeIconHook] 铺图时把它写进自己的 Drawable，之后判断「View 上这张图
     * 是否还是当前主题的图」就靠比对印章：只有「确实是本模块铺的」**且**「印章未变」
     * 才能跳过重新解析。少了印章这一半，换主题后已存在的通知会因为「图是我们铺的」
     * 而被短路挡掉，一直停在旧主题的图标上。
     *
     * 取值复用 [snapshot]（300ms 内读缓存），所以这个调用在热路径上也很便宜。
     */
    fun stamp(context: Context): Long {
        val s = snapshot(context)
        var h = 1125899906842597L
        h = h * 31 + s.uiMode.toLong()
        h = h * 31 + s.themeChanged
        h = h * 31 + s.themeChangedFlags
        h = h * 31 + s.uxIconConfig
        return h
    }

    fun clearCache() {
        bitmapCache.evictAll()
        missCache.evictAll()
        resolvedKeys.evictAll()
        itemInfoCache.evictAll()
        snapshotCache = null
        snapshotAt = 0L
        shapeConfigCache = null
        shapeConfigAt = 0L
    }

    private fun resolvedKey(pkg: String, userId: Int): String = "$pkg|$userId"

    // ------------------------------------------------------------------ 取图

    /**
     * 主题图标是否支持该应用：`IOplusThemeManager#supportUxIcon(IUxIconPackageManagerExt, ApplicationInfo, String)Z`。
     *
     * 为什么必须先问这一句：`UxIconPackageManagerExt#loadItemIcon` 在主题图标包**不覆盖**该应用时
     * 会静默回退到 `OplusThemeHelper#getDrawable`（原始图标）并**返回非 null**。
     * 不预判就会把「原始图标」当成「主题图标」铺到 View 上：
     *
     * - 主题图标包不支持的应用（如 MT 管理器）看起来「没生效」—— 因为它本来就没变；
     * - 更糟的是原始图标被 `toIconBitmap` 按状态栏尺寸重采样后再铺，与宿主原生渲染的
     *   尺寸/抗锯齿不一致，**分组折叠动画的变换基准就对不上**。
     *
     * 所以支持性为 false 时直接返回 null，让宿主继续用它自己那张原始图。
     */
    private const val CLS_THEME_MANAGER = "android.content.res.IOplusThemeManager"

    private const val M_SUPPORT_UX_ICON = "supportUxIcon"

    /**
     * 取图标位图。
     *
     * **直接调 `UxIconPackageManagerExt#loadItemIcon`**，不做任何「是否支持」预判。
     *
     * 为什么不能拦：`loadItemIcon` 内部是三条分支（反编译实证）：
     * 1. `getDrawableFromUxIcon(...)` —— 有主题图标包且覆盖该应用时；
     * 2. `OplusThemeHelper#getDrawable(...)` —— **没有图标包时走这里**，
     *    它按系统「图标形状 / 圆角大小」配置渲染，正是用户改的那个设置；
     * 3. `getDrawableInternal(...)` —— 其它兵底。
     *
     * 早期版本用 `supportUxIcon` 预判，它只回答「**图标包**是否覆盖该应用」。
     * 用户没装图标包时它恒为 false，于是我们错误地放弃整个 loadItemIcon，
     * 拿到的图既不是主题图标、也没经过系统形状配置 —— 表现就是部分应用仍然是方形。
     *
     * `loadItemIcon` 返回的 drawable **已经带上了当前图标形状**，因此这里不再自己切圆角，
     * 只在它完全拿不到图时才用原始图标兵底。
     */
    private fun loadBitmap(context: Context, pkg: String, userId: Int, sizePx: Int): Bitmap? {
        val resolved = resolveItemInfo(context, pkg, userId) ?: return null
        val drawable = runCatching {
            val api = uxApi() ?: return@runCatching null
            invokeLoad(api, context, resolved.first, resolved.second)
        }.getOrNull() ?: originalIcon(context, pkg, resolved.second) ?: return null
        return runCatching { drawable.toIconBitmap(sizePx, context) }.getOrElse {
            LogUtils.w(TAG, "resolve", "位图化失败（$pkg）：${it.javaClass.simpleName}: ${it.message}")
            null
        }
    }

    /**
     * 应用原始图标（`PackageManager#getDrawableInternal`）。
     *
     * 这是桌面在「没有主题图标包」时用的同一个取图入口，保证我们拿到的是**真实应用图标**
     * 而不是某个退化占位图。反射失败时退回公开的 `getApplicationIcon`。
     */
    private fun originalIcon(context: Context, pkg: String, appInfo: ApplicationInfo): Drawable? {
        val pm = context.packageManager
        val internal = runCatching {
            val m = pm.javaClass.getMethod(
                "getDrawableInternal",
                String::class.java, Integer.TYPE,
                ApplicationInfo::class.java, Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            m.invoke(pm, pkg, appInfo.icon, appInfo, true) as? Drawable
        }.getOrNull()
        return (internal ?: runCatching { pm.getApplicationIcon(appInfo) }.getOrNull())?.mutate()
    }

    /**
     * 问系统「当前主题图标包是否支持这个包」。
     *
     * 第一个参数是 `IUxIconPackageManagerExt`（就是我们的 manager 实例）。
     * 反射失败/方法缺失时**返回 true**（保持原有行为：宁可尝试，不可静默失效），
     * 因为真正的判据在 `loadItemIcon` 内部还会再走一遍。
     */
    private fun themeIconSupported(
        api: UxIconApi,
        context: Context,
        pkg: String,
        appInfo: ApplicationInfo,
    ): Boolean {
        val manager = uxManager(api, context) ?: return true
        val method = themeSupportMethod() ?: return true
        return runCatching {
            method.invoke(null, manager, appInfo, pkg) as? Boolean ?: true
        }.getOrElse {
            LogUtils.w(TAG, "resolve", "supportUxIcon 调用失败（$pkg）：${it.javaClass.simpleName}: ${it.message}")
            true
        }
    }

    @Volatile
    private var supportMethodCache: Method? = null

    @Volatile
    private var supportMethodTried = false

    /** `IOplusThemeManager#supportUxIcon` 静态方法句柄（只解析一次） */
    private fun themeSupportMethod(): Method? {
        if (supportMethodTried) return supportMethodCache
        synchronized(apiLock) {
            if (!supportMethodTried) {
                val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_THEME_MANAGER)
                supportMethodCache = cls?.declaredMethods?.firstOrNull {
                    it.name == M_SUPPORT_UX_ICON &&
                        it.parameterCount == 3 &&
                        it.returnType == Boolean::class.javaPrimitiveType
                }?.apply { runCatching { isAccessible = true } }
                if (supportMethodCache == null) {
                    LogUtils.i(TAG, "install", "$CLS_THEME_MANAGER#$M_SUPPORT_UX_ICON 未命中，跳过主题图标支持性预判")
                }
                supportMethodTried = true
            }
        }
        return supportMethodCache
    }

    /**
     * 取 `(PackageItemInfo, ApplicationInfo)` 二元组。
     *
     * 优先 `LauncherApps#getActivityList` 拿启动 activity（桌面按 activity 套图标），
     * 拿不到再回退 `ApplicationInfo`。`userId` 为 -1（USER_NULL）时按 0 处理。
     *
     * ## ⚠️ 必须补齐 `icon`（v1.5.15 修，这是「功能完全不生效」的根因）
     *
     * `PackageManager#getActivityInfo` 返回的 `ActivityInfo.icon`，对**绝大多数应用是 0** ——
     * 图标写在 `<application android:icon>` 上，activity 自己不声明。而
     * `OplusUXIconLoaderImpl#loadUxIcon` 有这么一句：
     *
     * ```java
     * if (resId == 0 && !isThemeIconPack()) {
     *     IconDebugUtils.getIconEvent().handled("LOAD_UX_ICON_FAILED: resId is 0");
     *     return null;   // ← 直接放弃，连原始图标都不回退
     * }
     * ```
     *
     * 且 `UxIconPackageManagerExt#loadItemIcon` 对 `loadItemIconWithoutEdit` 的返回值
     * **不做 null 兜底**，一路 null 到我们手上 ⇒ 有启动 activity 的应用（微信、QQ 等，
     * 恰好是用户真正会看通知的那些）全部失败，而没有启动 activity 的包（如 SystemUI 自身）
     * 走 `ApplicationInfo` 反而成功 —— 这正是「只有 com.android.systemui 命中」的原因。
     *
     * 所以这里把 `icon` 从 `ApplicationInfo` 补到 `ActivityInfo` 上：
     * `activityName` 保留（桌面按 activity 维度套图），`icon` 不再是 0。
     */
    private fun resolveItemInfo(
        context: Context,
        pkg: String,
        userId: Int,
    ): Pair<PackageItemInfo, ApplicationInfo>? {
        val cacheKey = "$pkg|$userId"
        val now = SystemClock.uptimeMillis()
        itemInfoCache.get(cacheKey)?.let { entry ->
            if (now - entry.at < ITEM_INFO_TTL_MS) return entry.pair
        }
        val pm = context.packageManager
        val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return null
        val launcherActivity = launcherActivityOf(context, pm, pkg, userId)
        val item: PackageItemInfo = launcherActivity ?: appInfo
        // 见上方注释：ActivityInfo 的 icon 默认为 0，不补就整条链路返回 null
        if (item.icon == 0) item.icon = appInfo.icon
        val pair = item to appInfo
        itemInfoCache.put(cacheKey, ItemInfoEntry(now, pair))
        return pair
    }

    /**
     * 取启动 `ActivityInfo`。
     *
     * 优先 `LauncherActivityInfo#getActivityInfo()` —— 它由 `LauncherApps` 生成，
     * `icon` 已被填充为有效值；`pm.getActivityInfo` 是次选（icon 常为 0，靠上层补齐）。
     */
    private fun launcherActivityOf(
        context: Context,
        pm: PackageManager,
        pkg: String,
        userId: Int,
    ): ActivityInfo? = runCatching {
        val launcherApps = launcherAppsOf(context) ?: return@runCatching null
        val activity = launcherApps.getActivityList(pkg, userHandleOf(userId)).firstOrNull()
            ?: return@runCatching null
        runCatching { activity.getActivityInfo() }.getOrNull()
            ?: runCatching { pm.getActivityInfo(activity.componentName, 0) }.getOrNull()
    }.getOrNull()

    private fun launcherAppsOf(context: Context): LauncherApps? {
        launcherAppsCache?.let { return it }
        val value = runCatching { context.getSystemService(LauncherApps::class.java) }.getOrNull()
            ?: return null
        launcherAppsCache = value
        return value
    }

    // ------------------------------------------------------------------ 自检

    /**
     * 启动自检：把一条包名走完整链路，逐步打 INFO 级日志。
     *
     * 只在安装完成后由 [DesktopThemeIconHook] 调一次。**为什么需要它**：钩子装没装上、
     * 开关读没读到，都能从日志看出来；但「取图为什么失败」在运行期无法区分是
     * `getActivityList` 空、`icon == 0`、`loadUxIcon` 返回 null 还是位图化失败。
     * 逐段打点后，一次重启就能定位，不必反复让用户抓日志。
     */
    fun diagnose(context: Context, pkg: String) {
        val api = uxApi()
        LogUtils.i(TAG, "diagnose", "[$pkg] ① 反射句柄 api=${api != null} loadItemIcon=${api?.loadItemIcon != null}")
        if (api == null) return
        val pm = context.packageManager
        val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
        LogUtils.i(TAG, "diagnose", "[$pkg] ② appInfo=${appInfo != null} appIcon=${appInfo?.icon}")
        if (appInfo == null) return
        val launcherCount = runCatching {
            context.getSystemService(LauncherApps::class.java)
                ?.getActivityList(pkg, userHandleOf(0))?.size ?: -1
        }.getOrElse { -it.javaClass.simpleName.hashCode() }
        val pair = resolveItemInfo(context, pkg, 0)
        if (pair == null) {
            LogUtils.i(TAG, "diagnose", "[$pkg] ③ resolveItemInfo=null（包不可见？）")
            return
        }
        val item = pair.first
        LogUtils.i(
            TAG, "diagnose",
            "[$pkg] ③ launcherActivities=$launcherCount item=${item.javaClass.simpleName} " +
                "itemIcon=${item.icon} activityName=${item.name}",
        )
        val drawable = runCatching { invokeLoad(api, context, item, pair.second) }.getOrNull()
        LogUtils.i(
            TAG, "diagnose",
            "[$pkg] ④ loadItemIcon -> ${drawable?.javaClass?.simpleName} " +
                "intrinsic=${drawable?.intrinsicWidth}x${drawable?.intrinsicHeight}",
        )
        val bitmap = resolve(context, pkg, 0, 144)
        LogUtils.i(TAG, "diagnose", "[$pkg] ⑤ resolve -> ${bitmap?.width}x${bitmap?.height}")
    }

    /**
     * `UserHandle#of(int)`：public API，但本项目用的 hidden-api-stub 里没有它，
     * 且它本身在部分 ROM 上也被标记为 hidden ⇒ 反射取，取不到退回当前进程用户。
     */
    private val userHandleOfMethod: Method? by lazy {
        runCatching {
            Reflect.classOrNull(HookEnv.classLoader, "android.os.UserHandle")
                ?.getMethod("of", Int::class.javaPrimitiveType!!)
        }.getOrNull()
    }

    private fun userHandleOf(userId: Int): UserHandle =
        runCatching { (userHandleOfMethod?.invoke(null, userId) as? UserHandle) }.getOrNull()
            ?: android.os.Process.myUserHandle()

    /**
     * `UxIconPackageManagerExt` 实例缓存。
     *
     * 该对象构造体只做两次字段赋值（`mPackageManager` / `mContext`），**没有任何每次调用
     * 的可变状态**，因此可以按 Context 长期复用 —— 省掉每次取图都反射走一遍构造
     * （`Constructor#newInstance` 要过访问检查 + 参数打包，单次 ~10µs 量级，
     * 但通知栏一次刷新可能触发十几个包）。
     *
     * 持有的是 Context 强引用：缓存上限 2 个，且只在 Context 更换时淘汰，
     * 不会因为多 Context 而泄漏。构造失败**不缓存**（`managerTried` 不置位），
     * 避免早于 framework 就绪时把 null 永久固化。
     */
    private val managerLock = Any()

    @Volatile
    private var managerCtx: Context? = null

    @Volatile
    private var managerObj: Any? = null

    private fun uxManager(api: UxIconApi, context: Context): Any? {
        val cached = managerObj
        if (cached != null && managerCtx === context) return cached
        synchronized(managerLock) {
            val again = managerObj
            if (again != null && managerCtx === context) return again
            val created = runCatching { api.constructor.newInstance(context.packageManager, context) }
                .getOrElse {
                    LogUtils.w(
                        TAG, "resolve",
                        "构造 $CLS_UX_ICON_PM_EXT 失败：${it.javaClass.simpleName}: ${it.message}",
                    )
                    return null
                }
            managerCtx = context
            managerObj = created
            return created
        }
    }

    private fun invokeLoad(
        api: UxIconApi,
        context: Context,
        itemInfo: PackageItemInfo,
        appInfo: ApplicationInfo,
    ): Drawable? {
        val manager = uxManager(api, context) ?: return null
        api.loadItemIcon?.let { m -> callDrawable(m, manager, itemInfo, appInfo)?.let { return it } }
        api.loadItemIconWithoutEdit?.let { m -> callDrawable(m, manager, itemInfo, appInfo)?.let { return it } }
        return null
    }

    private fun callDrawable(
        method: Method,
        receiver: Any,
        itemInfo: PackageItemInfo,
        appInfo: ApplicationInfo,
    ): Drawable? = runCatching {
        (method.invoke(receiver, itemInfo, appInfo, true) as? Drawable)?.mutate()
    }.getOrElse {
        LogUtils.w(TAG, "resolve", "调用 ${method.name} 失败：${it.javaClass.simpleName}: ${it.message}")
        null
    }

    // ------------------------------------------------------------------ 反射句柄

    private class UxIconApi(
        val constructor: Constructor<*>,
        val loadItemIcon: Method?,
        val loadItemIconWithoutEdit: Method?,
    )

    private val apiLock = Any()

    @Volatile
    private var apiCache: UxIconApi? = null

    @Volatile
    private var apiTried = false

    private fun uxApi(): UxIconApi? {
        if (apiTried) return apiCache
        synchronized(apiLock) {
            if (!apiTried) {
                apiCache = buildApi()
                apiTried = true
            }
        }
        return apiCache
    }

    private fun buildApi(): UxIconApi? {
        val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_UX_ICON_PM_EXT)
        if (cls == null) {
            LogUtils.w(TAG, "install", "未找到 $CLS_UX_ICON_PM_EXT（非 ColorOS？），主题图标功能不可用")
            return null
        }
        val constructor = cls.declaredConstructors.firstOrNull { c ->
            val types = c.parameterTypes
            types.size == 2 &&
                types[0] == PackageManager::class.java &&
                types[1] == Context::class.java
        }?.apply { isAccessible = true }
        if (constructor == null) {
            LogUtils.w(
                TAG, "install",
                "构造函数签名不匹配（期望 (PackageManager, Context)）；实际 → " +
                    cls.declaredConstructors.joinToString { "(" + it.parameterTypes.joinToString { p -> p.simpleName } + ")" },
            )
            return null
        }
        val loadItemIcon = findLoadMethod(cls, "loadItemIcon")
        val loadItemIconWithoutEdit = findLoadMethod(cls, "loadItemIconWithoutEdit")
        if (loadItemIcon == null && loadItemIconWithoutEdit == null) {
            LogUtils.w(TAG, "install", "loadItemIcon / loadItemIconWithoutEdit 都未命中，主题图标功能不可用")
            return null
        }
        LogUtils.i(
            TAG, "install",
            "主题图标接口就绪：loadItemIcon=${loadItemIcon != null} loadItemIconWithoutEdit=${loadItemIconWithoutEdit != null}",
        )
        return UxIconApi(constructor, loadItemIcon, loadItemIconWithoutEdit)
    }

    private fun findLoadMethod(cls: Class<*>, name: String): Method? = Reflect.findMethodByShape(
        cls = cls,
        name = name,
        expect = listOf(PackageItemInfo::class.java, ApplicationInfo::class.java, java.lang.Boolean.TYPE),
        returnType = Drawable::class.java,
    )

    // ------------------------------------------------------------------ 配置快照

    private data class ThemeSnapshot(
        val uiMode: Int,
        val themeChanged: Long,
        val themeChangedFlags: Long,
        val uxIconConfig: Long,
    )

    @Volatile
    private var snapshotCache: ThemeSnapshot? = null

    @Volatile
    private var snapshotAt = 0L

    // -------- 反射句柄缓存（snapshot 每 300ms 就要跑一次，句柄不能每次重找） --------

    /**
     * 句柄缓存的哨兵。`getMethod` / `getDeclaredField` 在 ART 上每次都是
     * 「native 查找 + 克隆对象」，**未命中还要构造并填栈一个异常**，所以
     * 「找不到」这件事本身也值得缓存。
     */
    private val handleMiss = Any()

    private val handleLock = Any()

    /** `Configuration#getOplusExtraConfiguration()` 的 `Method`（或 [handleMiss]） */
    private var extraAccessorHandle: Any? = null
    private var extraAccessorLoaded = false

    /** `Configuration#mOplusExtraConfiguration` 的 `Field`（或 [handleMiss]） */
    private var extraFieldHandle: Any? = null
    private var extraFieldLoaded = false

    /** extra 对象所属类；换类（OTA）时清空 [extraLongHandles] */
    private var extraLongOwner: Class<*>? = null

    /** `字段名 -> (Field?, Method?)`，extra 类固定，索引一次即可 */
    private val extraLongHandles = HashMap<String, Pair<Field?, Method?>>()

    /**
     * 读 `Configuration#getOplusExtraConfiguration()` 里的主题字段。
     *
     * 这几项一起变化才代表「主题/图标包/深浅色」换了，所以拿它们当缓存键。
     * 全部读不到也不是错误（部分 ROM 会裁字段），只是缓存键退化成常数。
     */
    private fun snapshot(context: Context): ThemeSnapshot {
        val now = SystemClock.uptimeMillis()
        snapshotCache?.let { if (now - snapshotAt < SNAPSHOT_TTL_MS) return it }
        val configuration = runCatching { context.resources.configuration }.getOrNull()
        val extra = configuration?.let { extraConfiguration(it) }
        val value = ThemeSnapshot(
            uiMode = (configuration?.uiMode ?: 0) and Configuration.UI_MODE_NIGHT_MASK,
            themeChanged = extra?.longMember("mThemeChanged", "getThemeChanged") ?: 0L,
            themeChangedFlags = extra?.longMember("mThemeChangedFlags", "getThemeChangedFlags") ?: 0L,
            uxIconConfig = extra?.longMember("mUxIconConfig", "getUxIconConfig") ?: -1L,
        )
        snapshotCache = value
        snapshotAt = now
        return value
    }

    private fun extraConfiguration(configuration: Configuration): Any? {
        accessorOf(configuration)?.let { accessor ->
            runCatching { accessor.invoke(configuration) }.getOrNull()?.let { return it }
        }
        return runCatching {
            fieldOf(configuration)?.get(configuration)
        }.getOrNull()
    }

    /** `getOplusExtraConfiguration()` 句柄（只解析一次） */
    private fun accessorOf(configuration: Configuration): Method? {
        if (extraAccessorLoaded) return extraAccessorHandle as? Method
        synchronized(handleLock) {
            if (!extraAccessorLoaded) {
                val found = runCatching {
                    configuration.javaClass.getMethod("getOplusExtraConfiguration")
                }.getOrNull()?.takeIf {
                    !Modifier.isStatic(it.modifiers) && it.returnType != Void.TYPE
                }?.apply { runCatching { isAccessible = true } }
                extraAccessorHandle = found ?: handleMiss
                extraAccessorLoaded = true
            }
        }
        return extraAccessorHandle as? Method
    }

    /** `mOplusExtraConfiguration` 字段句柄（只解析一次） */
    private fun fieldOf(configuration: Configuration): Field? {
        if (extraFieldLoaded) return extraFieldHandle as? Field
        synchronized(handleLock) {
            if (!extraFieldLoaded) {
                val found = runCatching {
                    configuration.javaClass.getDeclaredField("mOplusExtraConfiguration")
                        .apply { isAccessible = true }
                }.getOrNull()
                extraFieldHandle = found ?: handleMiss
                extraFieldLoaded = true
            }
        }
        return extraFieldHandle as? Field
    }

    private fun Any.longMember(fieldName: String, getterName: String): Long? {
        val (field, getter) = longHandles(javaClass, fieldName, getterName)
        field?.let { f ->
            runCatching { (f.get(this) as? Number)?.toLong() }.getOrNull()?.let { return it }
        }
        getter?.let { g ->
            return runCatching { (g.invoke(this) as? Number)?.toLong() }.getOrNull()
        }
        return null
    }

    private fun longHandles(
        cls: Class<*>,
        fieldName: String,
        getterName: String,
    ): Pair<Field?, Method?> {
        synchronized(handleLock) {
            if (extraLongOwner !== cls) {
                extraLongHandles.clear()
                extraLongOwner = cls
            }
            extraLongHandles[fieldName]?.let { return it }
            val field = runCatching {
                cls.getDeclaredField(fieldName).apply { isAccessible = true }
            }.getOrNull()
            val getter = runCatching { cls.getMethod(getterName) }.getOrNull()?.apply {
                runCatching { isAccessible = true }
            }
            val pair = field to getter
            extraLongHandles[fieldName] = pair
            return pair
        }
    }

    // ------------------------------------------------------------------ 位图化

    /**
     * Drawable → 正方形位图（已按桌面圆角切好）。
     *
     * 三步：
     * 1. 按目标尺寸渲染到整块画布，**裁掉四周全透明区域**（`AdaptiveIconDrawable`
     *    自带约 1/6 自适应边距，不裁会显得比旁边系统图标小一圈）；
     * 2. 把裁出来的内容缩放到 `size * CONTENT_RATIO`，并在**这个内容的边界上**切圆角；
     * 3. 居中铺回目标画布。
     *
     * ⚠️ 圆角必须切在第 2 步的内容上，不能切在整块画布上（2026-12-10 踩坑）：
     * 内容只占 90%，切在 100% 画布上会让圆角落在透明区，
     * 实际可见的圆角比计算值小一圈，看起来仍然偏方。
     */
    private fun Drawable.toIconBitmap(targetPx: Int, context: Context): Bitmap {
        val size = targetPx.coerceIn(SIZE_MIN, SIZE_MAX)
        val full = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val savedBounds = Rect(bounds)
        runCatching {
            setBounds(0, 0, size, size)
            draw(Canvas(full))
        }
        runCatching { bounds = savedBounds }
        val visible = full.visibleBounds() ?: return full

        val content = (size * CONTENT_RATIO).coerceAtLeast(1f).toInt()
        val scale = minOf(
            content / visible.width().toFloat(),
            content / visible.height().toFloat(),
        )
        val drawWidth = (visible.width() * scale).toInt().coerceAtLeast(1)
        val drawHeight = (visible.height() * scale).toInt().coerceAtLeast(1)

        // 先把内容缩到自己的小画布，在它自己的边界上切圆角
        val contentBmp = Bitmap.createBitmap(drawWidth, drawHeight, Bitmap.Config.ARGB_8888)
        Canvas(contentBmp).drawBitmap(
            full, visible,
            RectF(0f, 0f, drawWidth.toFloat(), drawHeight.toFloat()), PAINT,
        )
        runCatching { full.recycle() }
        val shaped = contentBmp.rounded(context)

        // 再居中铺回目标画布（不缩放，保持刚切好的形状）
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val left = (size - drawWidth) / 2f
        val top = (size - drawHeight) / 2f
        Canvas(out).drawBitmap(shaped, left, top, PAINT)
        if (shaped !== contentBmp) runCatching { contentBmp.recycle() }
        return out
    }

    /**
     * 按桌面「圆角大小」把位图切成同形状的圆角。
     *
     * ## 为什么必须在位图层做，而不是交给宿主
     *
     * 宿主的通知图标背景是**固定 8dp 圆角**（`oplus_notification_small_icon_roundbg.xml`，
     * 与桌面设置无关），且 `updateIconRoundness` 只换 background + `setClipToOutline`，
     * 不碰 drawable 本身。我们铺上去的是 BitmapDrawable，`clipToOutline` 又依赖 View 的
     * outline provider，在折叠/展开重排时容易丢失 —— 这正是「展开是椭圆、折叠变方形」的原因。
     * 直接切在像素上，任何状态都不会退化。
     *
     * ## 形状算法直接复用桌面
     *
     * 桌面 `tqb#e` 用 `v7c`（`UxRoundRectUtil`）生成 Path：
     * `d(150, 150, corner)` → `OplusPath#addSmoothRoundRect(..., corner, smoothWeight)`，
     * 失败回退手写贝塞尔。基准尺寸固定 **150f**、corner 是**绝对 dp**。
     * 这里按「通知图标尺寸 / 150」等比缩放 corner，再调同一个工具类，
     * 形状才能与桌面一致（自己用 `addRoundRect` 只是普通圆角，没有超椭圆曲率）。
     */
    private fun Bitmap.rounded(context: Context): Bitmap {
        val cornerRaw = cornerDp(context)
        if (cornerRaw <= 0f) return this
        // 与桌面完全同口径：`smooth_corner` 与基准 150 同量纲，比值就是圆角占边长的比例。
        // 直接乘本张位图的边长得到像素半径，不经过 density 换算。
        val ratio = (cornerRaw / ICON_BASE_SIZE).coerceIn(0f, 0.5f)
        val scaledCorner = width * ratio
        if (scaledCorner <= 0f) return this
        val weight = shapeConfig(context).weight
        val result = runCatching {
            val path = smoothRoundRectPath(width.toFloat(), height.toFloat(), scaledCorner, weight)
                ?: return@runCatching null
            val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.clipPath(path)
            canvas.drawBitmap(this, 0f, 0f, PAINT)
            recycle()
            out
        }.getOrElse {
            LogUtils.w(TAG, "rounded", "圆角裁切失败：${it.javaClass.simpleName}: ${it.message}")
            null
        }
        // 诊断只在额度未用完时构造消息：smoothPathOk() 会真的跑一轮反射，
        // 不能为了拼一句日志而每次裁切都白做（裁切本身已由位图缓存挡住）
        if (roundedDiagCount.get() < ROUNDED_DIAG_LIMIT) {
            diagRounded(
                "${width}px corner=$cornerRaw→${scaledCorner}px(${(ratio * 100).toInt()}%) | " +
                    "smooth=${smoothPathOk()} | " + if (result != null) "裁切成功" else "未裁切",
            )
        }
        return result ?: this
    }

    /** 圆角诊断日志上限：只用来确认首次适配是否生效，不需要长期输出 */
    private val roundedDiagCount = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 圆角适配诊断：确认首次适配生效的采样信息，属正常路径，用 INFO。
     * 不跟随详细日志开关（`force`）—— 额度只有 [ROUNDED_DIAG_LIMIT] 条，
     * 重启一次就能看到本次适配的圆角换算与平滑路径来源。
     */
    private fun diagRounded(msg: String) {
        if (roundedDiagCount.incrementAndGet() <= ROUNDED_DIAG_LIMIT) {
            LogUtils.i(TAG, "rounded", msg, force = true)
        }
    }

    /** 平滑圆角路径是否可用（仅供诊断，不缓存） */
    private fun smoothPathOk(): String = when {
        oplusPath(10f, 10f, 2f, 0.99f) != null -> "OplusPath"
        oplusPathAdapter(10f, 10f, 2f, 0.99f) != null -> "Adapter"
        else -> "fallback"
    }

    /**
     * 用平滑圆角生成 Path。
     *
     * 与桌面完全同源的三层策略：
     * 1. **`com.oplus.graphics.OplusPath#addSmoothRoundRect`** —— framework 类，
     *    SystemUI 进程可直接访问（桌面 `v7c#c` 也是调它）；
     * 2. **`com.oplus.graphics.OplusPathAdapter#addSmoothRoundRect`** —— 新版实现；
     * 3. 普通圆角（`Path#addRoundRect`）—— 两者都不可用时的兜底。
     *
     * 不能直接用桌面的 `v7c`：它在 **launcher APK** 里，SystemUI 的类加载器看不到。
     */
    private fun smoothRoundRectPath(w: Float, h: Float, corner: Float, weight: Float): Path? {
        oplusPath(w, h, corner, weight)?.let { return it }
        oplusPathAdapter(w, h, corner, weight)?.let { return it }
        return fallbackRoundRectPath(w, h, corner)
    }

    /** `OplusPath#addSmoothRoundRect(l,t,r,b,radiusX,radiusY,smoothWeight,Direction)` */
    private fun oplusPath(w: Float, h: Float, corner: Float, weight: Float): Path? = runCatching {
        val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_OPLUS_PATH) ?: return@runCatching null
        val path = Path()
        val wrapper = cls.getDeclaredConstructor(Path::class.java)
            .apply { isAccessible = true }
            .newInstance(path)
        val m = cls.getDeclaredMethod(
            "addSmoothRoundRect",
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Path.Direction::class.java,
        ).apply { isAccessible = true }
        m.invoke(wrapper, 0f, 0f, w, h, corner, corner, weight, Path.Direction.CW)
        path
    }.getOrNull()

    /** `OplusPathAdapter#addSmoothRoundRect(...)`（新实现，构造带 NEW_PATH_SMOOTH 标志） */
    private fun oplusPathAdapter(w: Float, h: Float, corner: Float, weight: Float): Path? = runCatching {
        val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_OPLUS_PATH_ADAPTER) ?: return@runCatching null
        val flag = cls.getField("NEW_PATH_SMOOTH").getInt(null)
        val path = Path()
        val wrapper = cls.getDeclaredConstructor(Path::class.java, Integer.TYPE)
            .apply { isAccessible = true }
            .newInstance(path, flag)
        val m = cls.getDeclaredMethod(
            "addSmoothRoundRect",
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Path.Direction::class.java,
        ).apply { isAccessible = true }
        m.invoke(wrapper, 0f, 0f, w, h, corner, corner, weight, Path.Direction.CW)
        path
    }.getOrNull()

    /** 普通圆角（工具类不可用时的兜底） */
    private fun fallbackRoundRectPath(w: Float, h: Float, corner: Float): Path =
        Path().apply {
            addRoundRect(RectF(0f, 0f, w, h), corner, corner, Path.Direction.CW)
        }

    /**
     * 读桌面图标形状配置（一次跨进程读，同时取出 `smooth_corner` 与 `smooth_weight`）。
     *
     * ## 为什么要合并 + 缓存更久
     *
     * `Settings.Secure.getString` 在 SystemUI 进程里是一次 ContentProvider 查询（binder），
     * 比本地字段读贵得多。原实现两个问题：
     * 1. `cornerDp()` 每秒就要重读一次（TTL 1s）；
     * 2. `smoothWeight()` **完全没有缓存**，每次裁切都读一次。
     *
     * 现在改为一次读取、两份值共用同一缓存，TTL 提到 2s：
     * 拖动滑块后最迟 2s 生效，对「形状预览」这种交互完全够用，
     * 而稳态下跨进程读从「每秒一次 / 每图一次」降到「每 2s 一次」。
     */
    private class ShapeConfig(val corner: Float, val weight: Float)

    @Volatile
    private var shapeConfigCache: ShapeConfig? = null

    @Volatile
    private var shapeConfigAt = 0L

    private fun shapeConfig(context: Context): ShapeConfig {
        val now = SystemClock.uptimeMillis()
        shapeConfigCache?.let { if (now - shapeConfigAt < CORNER_TTL_MS) return it }
        val parsed = runCatching {
            val raw = Settings.Secure.getString(context.contentResolver, KEY_ICON_CONFIG)
            if (raw.isNullOrEmpty()) {
                ShapeConfig(DEFAULT_CORNER_DP, DEFAULT_SMOOTH_WEIGHT)
            } else {
                val json = JSONObject(raw)
                ShapeConfig(
                    corner = json.optDouble(JSON_SMOOTH_CORNER, DEFAULT_CORNER_DP.toDouble()).toFloat(),
                    weight = json.optDouble(JSON_SMOOTH_WEIGHT, DEFAULT_SMOOTH_WEIGHT.toDouble()).toFloat(),
                )
            }
        }.getOrElse {
            LogUtils.w(TAG, "corner", "读桌面圆角配置失败，用默认值：${it.javaClass.simpleName}: ${it.message}")
            ShapeConfig(DEFAULT_CORNER_DP, DEFAULT_SMOOTH_WEIGHT)
        }
        val value = ShapeConfig(
            corner = parsed.corner.coerceIn(0f, ICON_BASE_SIZE / 2f),
            weight = parsed.weight,
        )
        shapeConfigCache = value
        shapeConfigAt = now
        return value
    }

    /**
     * 当前桌面图标的圆角值（**绝对 dp**，以 150f 为基准）。
     *
     * 读 `Settings.Secure[com.oplus.icons.icon_config]` 的 `smooth_corner`，
     * 与桌面 `UXIconConfigUtils#initParams` 完全同源。
     */
    private fun cornerDp(context: Context): Float = shapeConfig(context).corner

    /**
     * `smooth_weight`（超椭圆曲率）。
     *
     * 与 [cornerDp] 共用同一份 [shapeConfig] 缓存，不再单独做跨进程读 ——
     * 原实现每次裁切都要调一次 `Settings.Secure.getString`，是裁切路径上最贵的一步。
     */
    private fun smoothWeight(context: Context): Float = shapeConfig(context).weight

    /**
     * 可见像素包围盒；全透明返回 null。
     *
     * 用 `getPixels` 一次性取整块（别写双重循环 `getPixel` —— 那是 JNI 调用 × 像素数）。
     * 扫描缓冲**跨调用复用**：原来每次 `IntArray(w*h)` = 147 KiB 分配，
     * 现在是零分配（只在上限尺寸变大时重建一次）。
     */
    private val scanLock = Any()

    private var scanBuffer = IntArray(0)

    private fun Bitmap.visibleBounds(): Rect? {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return null
        val pixels = synchronized(scanLock) {
            if (scanBuffer.size < w * h) scanBuffer = IntArray(w * h)
            scanBuffer
        }
        runCatching { getPixels(pixels, 0, w, 0, 0, w, h) }.getOrElse { return null }
        var left = w
        var top = h
        var right = -1
        var bottom = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if ((pixels[row + x] ushr 24) <= ALPHA_THRESHOLD) continue
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
        if (right < left || bottom < top) return null
        return Rect(left, top, right + 1, bottom + 1)
    }
}
