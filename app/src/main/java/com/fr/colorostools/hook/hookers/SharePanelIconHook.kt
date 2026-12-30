package com.fr.colorostools.hook.hookers

import android.app.UiModeManager
import android.content.Context
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import androidx.core.graphics.PathParser
import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.ref.Reflect
import com.fr.colorostools.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 功能：**分享面板中的「一加互传」图标跟随系统图标形状与深色模式**
 * （宿主 `com.android.intentresolver`）。
 *
 * ## 为什么挂 `OplusResolverRecyclerAdapter#onBindViewHolder`
 *
 * 文件管理器 / 第三方 App 调用 `Intent.createChooser` 时，系统分享面板由
 * `com.android.intentresolver.ChooserActivity` 承载，应用网格由 ColorOS 定制的
 * `OplusResolverRecyclerAdapter` 绑定：
 *
 * - `getItemViewType()` 用 `OplusOShareUtil.isOsharePackage()` 把 `com.coloros.oshare`
 *   归为 `TYPE_OSHARE`（1）；
 * - `onBindViewHolder()` 对 OShare 条目把普通图标 `RoundedRectImageView`（`mIcon`）隐藏，
 *   改为显示 `COUILottieOShareLogo`（`mIconOShare`）并播放 `raw/anim_oshare_logo`。
 *
 * 这个 Lottie 是固定品牌素材（150×150 内嵌 PNG，白色圆角底 + 蓝色 logo），
 * 没有 `-night` 资源变体，也不读取桌面图标形状配置，所以既不会跟随系统圆角，
 * 也不会跟随深色模式。`com.coloros.oshare` 自己的 `ic_launcher` 同样只是
 * `res/S5.png` 固定位图，且分享面板根本不走它。
 *
 * ## 做法
 *
 * 在 `onBindViewHolder` 返回后，如果 `mIconOShare` 可见（即原生判定为 OShare 条目），
 * 把 Lottie 隐藏、把 `mIcon` 显示出来，并铺一张模块生成的方形图标：
 *
 * - 图标内容：OShare 官方矢量 logo（取自 `PuiThemeOShareIcon` 的 `oplus_o_share_on`）；
 * - 背景：浅色模式白色、深色模式深灰；
 * - 圆角：在 Bitmap 层按 `smooth_corner / 150` 与 `smooth_weight` 同源公式
 *   预先裁切（`OplusPath` / `OplusPathAdapter`，失败退回普通圆角），与桌面图标口径一致。
 *
 * ## 性能
 *
 * 只在 OShare 条目绑定（单个 ViewHolder）时执行；`SharePanelIconProvider` 按
 * `(sizePx, uiMode, cornerPermille)` 缓存 Bitmap，圆角配置 2s TTL，其余时间只有一次
 * 字段读取和一次 `visibility` 判断。不启动定时任务、不挂绘制钩子、不改变其他条目。
 */
internal object SharePanelIconHook {

    private const val TAG = "SharePanelIcon"

    /** ColorOS 分享面板应用网格适配器 */
    private const val CLS_ADAPTER = "com.android.intentresolver.widget.OplusResolverRecyclerAdapter"

    /** `getOrLoadItem` 的异步回调（会二次设置 mIcon 的 bitmap） */
    private const val CLS_ITEM_CALLBACK =
        "com.android.intentresolver.widget.OplusResolverRecyclerAdapter\$\$ExternalSyntheticLambda0"

    /** 普通分享目标的图标加载任务（蓝牙深色化 / 全量形状统一的入口） */
    private const val CLS_LOAD_ICON_TASK = "com.android.intentresolver.icons.OplusLoadIconTask"

    /** 分享面板图标尺寸资源（54dp），取不到时按 54dp 兜底 */
    private const val RES_ICON_WIDTH = "resolve_dialog_icon_width"

    private const val HOST_PKG = "com.android.intentresolver"

    private const val FALLBACK_ICON_DP = 54f

    private const val ENABLED_TTL_MS = 300L

    @Volatile
    private var enabledCache = false

    @Volatile
    private var enabledAt = -1L

    @Volatile
    private var bluetoothEnabledCache = false

    @Volatile
    private var bluetoothEnabledAt = -1L

    @Volatile
    private var shapeEnabledCache = false

    @Volatile
    private var shapeEnabledAt = -1L

    @Volatile
    private var iconSizeCache = 0

    private val firstHitLogged = AtomicBoolean(false)

    /** 已由本 Hook 接管的 ViewHolder（OShare 条目替换后 `mIconOShare` 会被置为 GONE，靠它识别后续异步回调） */
    private val markedHolders = java.util.WeakHashMap<Any, Boolean>()

    /** 已识别为蓝牙条目的 ViewHolder（异步回调后再次重绘蓝牙） */
    private val bluetoothHolders = java.util.WeakHashMap<Any, Boolean>()

    fun install() {
        val adapter = Reflect.classOrNull(HookEnv.classLoader, CLS_ADAPTER)
        if (adapter == null) {
            LogUtils.w(TAG, "install", "$CLS_ADAPTER 不存在，跳过分享面板图标 Hooker")
            return
        }
        val method = Reflect.findMethodByShape(
            cls = adapter,
            name = "onBindViewHolder",
            expect = listOf<Class<*>?>(null, null),
            returnType = java.lang.Void.TYPE,
        )
        if (method == null) {
            LogUtils.w(TAG, "install", "$CLS_ADAPTER#onBindViewHolder 未命中，跳过")
            return
        }
        runCatching {
            HookEnv.module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val holder = chain.getArg(0)
                    val adapter = chain.thisObject
                    val position = chain.getArg(1) as? Int ?: -1
                    if (enabled()) {
                        runCatching {
                            replaceIfOshare(
                                holder = holder,
                                fromCallback = false,
                                adapter = adapter,
                                position = position,
                            )
                        }
                    } else {
                        markHolder(holder, false)
                    }
                    if (bluetoothEnabled()) {
                        if (isPackageItem(adapter, position, "com.android.bluetooth")) {
                            markBluetoothHolder(holder, true)
                            runCatching { applyBluetoothToHolder(holder) }
                        } else {
                            markBluetoothHolder(holder, false)
                        }
                    } else {
                        markBluetoothHolder(holder, false)
                    }
                    if (shapeEnabled() && !isOshareItem(adapter, position)) {
                        runCatching { applyShapeToHolder(holder) }
                    }
                    return result
                }
            })
            LogUtils.anchor(TAG, "install", "已挂 $CLS_ADAPTER#onBindViewHolder")
        }.onFailure {
            LogUtils.w(TAG, "install", "挂载失败：${it.javaClass.simpleName}: ${it.message}")
        }
        hookItemCallback()
        hookLoadIconTask()
    }

    /**
     * 普通应用图标的统一加载点。`OplusLoadIconTask.loadItemForResolveInfo()` 在后台线程执行，
     * 结果 `OplusItem.mBitmapIcon` 同时供首帧和异步回调使用；在这里先完成：
     * - 蓝牙 `bt_app_ic.png` 的深色重绘；
     * - 所有分享目标图标的系统圆角形状统一。
     */
    private fun hookLoadIconTask() {
        val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_LOAD_ICON_TASK)
        if (cls == null) {
            LogUtils.w(TAG, "install", "$CLS_LOAD_ICON_TASK 不存在，跳过图标加载 Hook")
            return
        }
        val method = Reflect.findMethod(cls, "loadItemForResolveInfo")
        if (method == null) {
            LogUtils.w(TAG, "install", "$CLS_LOAD_ICON_TASK#loadItemForResolveInfo 未命中，跳过")
            return
        }
        runCatching {
            HookEnv.module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (!bluetoothEnabled() && !shapeEnabled()) return chain.proceed()
                    val result = chain.proceed()
                    runCatching { transformOplusItem(chain.thisObject, result) }
                    return result
                }
            })
            LogUtils.anchor(TAG, "install", "已挂 $CLS_LOAD_ICON_TASK#loadItemForResolveInfo")
        }.onFailure {
            LogUtils.w(TAG, "install", "图标加载 Hook 挂载失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun transformOplusItem(task: Any?, item: Any?) {
        if (item == null) return
        val context = Reflect.getField(task, "mContext") as? Context ?: return
        val pkg = (Reflect.getField(task, "mResolveInfo") as? ResolveInfo)
            ?.activityInfo?.packageName
        var bitmap = Reflect.getField(item, "mBitmapIcon") as? Bitmap ?: return
        if (bluetoothEnabled() && pkg == "com.android.bluetooth" &&
            SharePanelIconProvider.isNightMode(context)
        ) {
            bitmap = SharePanelIconProvider.renderBluetoothDark(bitmap)
        }
        Reflect.setField(item, "mBitmapIcon", bitmap)
    }

    /**
     * 兜住 `getOrLoadItem` 的异步回调：`OplusResolverRecyclerAdapter$$ExternalSyntheticLambda0#accept`
     * 在图标加载完成后会再次 `mIcon.setImageBitmap(item.mBitmapIcon)`，不补这一层的话，
     * 深色图标会在回调到达后被白色原图覆盖。回调对象字段 `f$1` 是 RecyclerView.ViewHolder。
     */
    private fun hookItemCallback() {
        val cls = Reflect.classOrNull(HookEnv.classLoader, CLS_ITEM_CALLBACK)
        if (cls == null) {
            LogUtils.w(TAG, "install", "$CLS_ITEM_CALLBACK 不存在，异步回调通道跳过")
            return
        }
        val method = Reflect.findMethodByShape(
            cls = cls,
            name = "accept",
            expect = listOf<Class<*>?>(null),
            returnType = java.lang.Void.TYPE,
        )
        if (method == null) {
            LogUtils.w(TAG, "install", "$CLS_ITEM_CALLBACK#accept 未命中，异步回调通道跳过")
            return
        }
        runCatching {
            HookEnv.module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val holder = Reflect.getField(chain.thisObject, "f\$1")
                    if (enabled()) {
                        runCatching { replaceIfOshare(holder, fromCallback = true) }
                    }
                    if (bluetoothEnabled() && isBluetoothMarked(holder)) {
                        runCatching { applyBluetoothToHolder(holder) }
                    }
                    if (shapeEnabled() && !isMarked(holder)) {
                        runCatching { applyShapeToHolder(holder) }
                    }
                    return result
                }
            })
            LogUtils.anchor(TAG, "install", "已挂 $CLS_ITEM_CALLBACK#accept")
        }.onFailure {
            LogUtils.w(TAG, "install", "异步回调通道挂载失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun enabled(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (enabledAt >= 0 && now - enabledAt < ENABLED_TTL_MS) return enabledCache
        val value = HookEnv.settingBoolean(SharePanelIconConfig.KEY_ENABLED, false)
        enabledCache = value
        enabledAt = now
        return value
    }

    private fun bluetoothEnabled(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (bluetoothEnabledAt >= 0 && now - bluetoothEnabledAt < ENABLED_TTL_MS) {
            return bluetoothEnabledCache
        }
        val value = HookEnv.settingBoolean(SharePanelBluetoothIconConfig.KEY_ENABLED, false)
        bluetoothEnabledCache = value
        bluetoothEnabledAt = now
        return value
    }

    private fun shapeEnabled(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (shapeEnabledAt >= 0 && now - shapeEnabledAt < ENABLED_TTL_MS) return shapeEnabledCache
        val value = HookEnv.settingBoolean(SharePanelShapeConfig.KEY_ENABLED, false)
        shapeEnabledCache = value
        shapeEnabledAt = now
        return value
    }

    /** 对当前 ViewHolder 的普通图标统一套用系统圆角形状。 */
    private fun applyShapeToHolder(holder: Any?) {
        if (holder == null) return
        val icon = Reflect.getField(holder, "mIcon") as? ImageView ?: return
        val base = (icon.drawable as? BitmapDrawable)?.bitmap ?: return
        val context = icon.context ?: return
        val masked = SharePanelIconProvider.mask(context, base)
        icon.setImageBitmap(masked)
        // 部分 ColorOS 版本的 RoundedRectImageView 会在 draw 阶段再按 mRadius 裁一次，
        // 同步设置可避免 mRadius=0 时把预裁结果覆盖成方角。
        runCatching {
            Reflect.setField(icon, "mRadius", SharePanelIconProvider.maskRadiusPx(context, base.width))
            icon.post {
                runCatching { Reflect.callByName(icon, "updatePath", icon.width, icon.height) }
            }
        }
    }

    /** 蓝牙条目：取出当前 mIcon 的 BitmapDrawable，按夜间模式重绘。 */
    private fun applyBluetoothToHolder(holder: Any?) {
        if (holder == null) return
        val icon = Reflect.getField(holder, "mIcon") as? ImageView ?: return
        val base = (icon.drawable as? BitmapDrawable)?.bitmap ?: return
        val context = icon.context ?: return
        if (!SharePanelIconProvider.isNightMode(context)) return
        icon.setImageBitmap(SharePanelIconProvider.renderBluetoothDark(base))
    }

    private fun isPackageItem(adapter: Any?, position: Int, pkg: String): Boolean {
        if (adapter == null || position < 0) return false
        val list = Reflect.getField(adapter, "mRiList") as? List<*> ?: return false
        val item = list.getOrNull(position) ?: return false
        val component = Reflect.callByName(item, "getResolvedComponentName") as? android.content.ComponentName
        return component?.packageName == pkg
    }

    private fun isBluetoothMarked(holder: Any?): Boolean =
        holder != null && synchronized(bluetoothHolders) { bluetoothHolders[holder] == true }

    private fun markBluetoothHolder(holder: Any?, marked: Boolean) {
        if (holder == null) return
        synchronized(bluetoothHolders) {
            if (marked) bluetoothHolders[holder] = true else bluetoothHolders.remove(holder)
        }
    }

    private fun replaceIfOshare(
        holder: Any?,
        fromCallback: Boolean,
        adapter: Any? = null,
        position: Int = -1,
    ) {
        if (holder == null) return
        val lottie = Reflect.getField(holder, "mIconOShare") as? View ?: return
        if (!fromCallback) {
            val nativeOshare = lottie.visibility == View.VISIBLE
            if (!nativeOshare && !isOshareItem(adapter, position)) {
                markHolder(holder, false)
                return
            }
        } else if (!isMarked(holder)) {
            return
        }
        val icon = Reflect.getField(holder, "mIcon") as? ImageView ?: return
        val context = icon.context ?: return
        val sizePx = iconSizePx(context)
        val base = runCatching { (icon.drawable as? BitmapDrawable)?.bitmap }.getOrNull()
        icon.setImageBitmap(SharePanelIconProvider.get(context, sizePx, base))
        icon.visibility = View.VISIBLE
        lottie.visibility = View.GONE
        markHolder(holder, true)
        if (firstHitLogged.compareAndSet(false, true)) {
            val uiMode = context.resources.configuration.uiMode
            val systemUiMode = android.content.res.Resources.getSystem().configuration.uiMode
            val uiNight = runCatching {
                Settings.Secure.getInt(context.contentResolver, "ui_night_mode", -1)
            }.getOrDefault(-1)
            LogUtils.anchor(
                TAG, "hit",
                "一加互传图标已替换（size=${sizePx}px, night=${isNight(context)}, " +
                    "ui=0x${uiMode.toString(16)}, sys=0x${systemUiMode.toString(16)}, uiNight=$uiNight）",
            )
        }
    }

    /**
     * 兜底判定：某些版本/状态下原生 `getItemViewType` 可能没有把 OShare 归为 TYPE_OSHARE，
     * 此时 `mIconOShare` 不可见但仍是 OShare 目标；这里按适配器当前位置的包名再确认一次。
     */
    private fun isOshareItem(adapter: Any?, position: Int): Boolean {
        if (adapter == null || position < 0) return false
        val list = Reflect.getField(adapter, "mRiList") as? List<*> ?: return false
        val item = list.getOrNull(position) ?: return false
        val component = Reflect.callByName(item, "getResolvedComponentName") as? android.content.ComponentName
        val pkg = component?.packageName ?: return false
        return pkg == "com.coloros.oshare" ||
            pkg == "com.oneplus.oshare" ||
            pkg == "com.oplus.oshare"
    }

    private fun iconSizePx(context: Context): Int {
        iconSizeCache.takeIf { it > 0 }?.let { return it }
        val res = context.resources
        val id = res.getIdentifier(RES_ICON_WIDTH, "dimen", HOST_PKG)
        val size = if (id != 0) {
            res.getDimensionPixelSize(id)
        } else {
            (FALLBACK_ICON_DP * res.displayMetrics.density).roundToInt()
        }.coerceIn(1, 512)
        iconSizeCache = size
        return size
    }

    private fun isNight(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isMarked(holder: Any?): Boolean =
        holder != null && synchronized(markedHolders) { markedHolders[holder] == true }

    private fun markHolder(holder: Any?, marked: Boolean) {
        if (holder == null) return
        synchronized(markedHolders) {
            if (marked) markedHolders[holder] = true else markedHolders.remove(holder)
        }
    }
}

/** 分享面板「一加互传图标跟随系统」开关（App 设置页写入、hook 侧读取，同一份 remote prefs）。 */
internal object SharePanelIconConfig {
    const val KEY_ENABLED = "share_panel_icon_enabled"
}

/** 分享面板蓝牙图标深色模式开关。 */
internal object SharePanelBluetoothIconConfig {
    const val KEY_ENABLED = "share_panel_bluetooth_dark_enabled"
}

/** 分享面板图标形状统一开关（普通图标 + 「更多」图标）。 */
internal object SharePanelShapeConfig {
    const val KEY_ENABLED = "share_panel_shape_enabled"
}

/**
 * 分享面板 OShare 图标生成器。
 *
 * 这里刻意不复用 `DesktopThemeIconProvider`：分享面板的 OShare 条目是品牌 Lottie，
 * 不是普通应用图标；`UxIconPackageManagerExt#loadItemIcon` 在该条目上可能返回
 * `PuiThemeOShareIcon` 的 24dp 单色矢量，直接铺开反而会丢失品牌蓝色。因此使用
 * OShare 官方矢量 logo（与 `oplus_o_share_on.xml` 同源）在模块内合成，并按桌面
 * `smooth_corner / smooth_weight` 同源公式预先裁出圆角，性能和视觉都更可控。
 */
internal object SharePanelIconProvider {

    /** 桌面图标形状配置（与桌面 `UXIconConfigUtils#initParams` 同源） */
    private const val KEY_ICON_CONFIG = "com.oplus.icons.icon_config"
    private const val JSON_SMOOTH_CORNER = "smooth_corner"
    private const val JSON_SMOOTH_WEIGHT = "smooth_weight"
    private const val JSON_SMOOTH_CORNER_G2 = "smooth_corner_g2"
    private const val JSON_SMOOTH_WEIGHT_G2 = "smooth_weight_g2"
    private const val DEFAULT_CORNER_DP = 30f
    private const val DEFAULT_SMOOTH_WEIGHT = 0.99f
    private const val DEFAULT_CORNER_G2 = 53.57143f
    private const val DEFAULT_WEIGHT_G2 = 3.0f

    /** 与 `DesktopThemeIconProvider` 相同的桌面基准尺寸：`smooth_corner` 与 150 同量纲 */
    private const val ICON_BASE_SIZE = 150f

    private const val CORNER_TTL_MS = 2_000L
    private const val LOGO_RATIO = 0.60f

    private const val CLS_OPLUS_PATH = "com.oplus.graphics.OplusPath"
    private const val CLS_OPLUS_PATH_ADAPTER = "com.oplus.graphics.OplusPathAdapter"

    private const val LIGHT_BG = 0xFFFFFFFF.toInt()
    private const val DARK_BG = 0xFF2B2B2B.toInt()
    private const val LOGO_COLOR = 0xFF2A6BFF.toInt()

    /** OShare 官方 logo（与 `PuiThemeOShareIcon/oplus_o_share_on.xml` 同一组 path，24×24 viewport） */
    private val LOGO_PATHS = arrayOf(
        "M9,6C9,7.657 10.343,9 12,9C13.657,9 15,7.657 15,6C15,4.343 13.657,3 12,3C10.343,3 9,4.343 9,6Z",
        "M2.5,18C2.5,19.657 3.843,21 5.5,21C7.157,21 8.5,19.657 8.5,18C8.5,16.343 7.157,15 5.5,15C3.843,15 2.5,16.343 2.5,18Z",
        "M18.5,21C16.843,21 15.5,19.657 15.5,18C15.5,16.343 16.843,15 18.5,15C20.157,15 21.5,16.343 21.5,18C21.5,19.657 20.157,21 18.5,21Z",
        "M7.205,7.562C7.515,7.288 7.545,6.814 7.271,6.504C6.997,6.193 6.523,6.164 6.212,6.438C4.397,8.04 3.25,10.387 3.25,13C3.25,13.414 3.586,13.75 4,13.75C4.414,13.75 4.75,13.414 4.75,13C4.75,10.835 5.698,8.892 7.205,7.562Z",
        "M17.788,6.438C17.477,6.164 17.003,6.193 16.729,6.504C16.455,6.814 16.485,7.288 16.795,7.562C18.302,8.892 19.25,10.835 19.25,13C19.25,13.414 19.586,13.75 20,13.75C20.414,13.75 20.75,13.414 20.75,13C20.75,10.387 19.603,8.04 17.788,6.438Z",
        "M10.187,20.022C9.786,19.918 9.377,20.16 9.274,20.561C9.17,20.962 9.412,21.371 9.813,21.474C10.513,21.654 11.246,21.75 12,21.75C12.754,21.75 13.487,21.654 14.187,21.474C14.588,21.371 14.83,20.962 14.726,20.561C14.623,20.16 14.214,19.918 13.813,20.022C13.234,20.171 12.627,20.25 12,20.25C11.373,20.25 10.766,20.171 10.187,20.022Z",
    )

    private val logoPath: Path by lazy {
        Path().apply { LOGO_PATHS.forEach { addPath(PathParser.createPathFromPathData(it)) } }
    }

    private val logoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = LOGO_COLOR
    }

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private data class Cached(
        val sizePx: Int,
        val uiMode: Int,
        val cornerPermille: Int,
        val weightPermille: Int,
        val bitmap: Bitmap,
    )

    private class ShapeConfig(
        val corner: Float,
        val weight: Float,
        val cornerG2: Float,
        val weightG2: Float,
    )

    @Volatile
    private var cached: Cached? = null

    @Volatile
    private var shapeConfigCache: ShapeConfig? = null

    @Volatile
    private var shapeConfigAt = 0L

    @Volatile
    private var nightCache = false

    @Volatile
    private var nightAt = -1L

    /** 给任意分享面板图标套用与系统 G2 一致的圆角形状（不回收源 Bitmap）。 */
    fun mask(context: Context, source: Bitmap): Bitmap {
        if (source.isRecycled) return source
        val shape = shapeConfig(context)
        return roundBitmap(
            source,
            ShapeConfig(shape.cornerG2, shape.weight, shape.cornerG2, shape.weightG2),
            recycleSource = false,
        )
    }

    /** 与 [mask] 同口径的像素圆角，用于同时设置 RoundedRectImageView.mRadius。 */
    fun maskRadiusPx(context: Context, sizePx: Int): Int {
        val ratio = (shapeConfig(context).cornerG2 / ICON_BASE_SIZE).coerceIn(0f, 0.5f)
        return (sizePx * ratio).roundToInt()
    }

    /** 供蓝牙开关判断当前是否夜间模式。 */
    fun isNightMode(context: Context): Boolean = isNight(context)

    /** 完整蓝牙矢量（与 `com.android.bluetooth` 的 `ic_bluetooth_share_icon` 同源），避免按像素反色把符号切碎。 */
    private const val BLUETOOTH_PATH_DATA =
        "M17.71,7.71L12,2h-1v7.59L6.41,5L5,6.41L10.59,12L5,17.59L6.41,19L11,14.41V22h1l5.71-5.71L13.41,12L17.71,7.71z M13,5.83 l1.88,1.88L13,9.59V5.83z M14.88,16.29L13,18.17v-3.76L14.88,16.29z"

    private val bluetoothPath: Path by lazy {
        PathParser.createPathFromPathData(BLUETOOTH_PATH_DATA)
    }

    private val bluetoothPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }

    /**
     * 蓝牙 `bt_app_ic.png` 是固定蓝色底 + 白色蓝牙图形；夜间复用 base 的 alpha/圆角/阴影，
     * 填 `#2B2B2B` 后重新绘制**完整**的白色蓝牙矢量，避免按像素反色造成符号缺口。
     */
    fun renderBluetoothDark(source: Bitmap): Bitmap {
        if (source.isRecycled) return source
        val w = source.width
        val h = source.height
        val src = IntArray(w * h)
        source.getPixels(src, 0, w, 0, 0, w, h)
        val dst = IntArray(w * h)
        for (i in src.indices) {
            val alpha = src[i] ushr 24
            dst[i] = if (alpha == 0) 0 else (alpha shl 24) or (DARK_BG and 0x00FFFFFF)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(dst, 0, w, 0, 0, w, h)
        val canvas = Canvas(out)
        val glyphSize = (w * 0.55f).roundToInt().coerceAtLeast(1)
        val left = (w - glyphSize) / 2f
        val top = (h - glyphSize) / 2f
        val scale = glyphSize / 24f
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.drawPath(bluetoothPath, bluetoothPaint)
        canvas.restore()
        return out
    }

    fun get(context: Context, sizePx: Int, base: Bitmap? = null): Bitmap {
        val night = isNight(context)
        baseCache?.let {
            if (base != null && it.base === base && it.night == night) return it.bitmap
            if (base != null && it.bitmap === base) return base
        }
        if (base != null && !base.isRecycled) {
            val bitmap = renderBase(base, night)
            baseCache = BaseCache(base, night, bitmap)
            return bitmap
        }
        val uiMode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val shape = shapeConfig(context)
        val cornerPermille = (shape.corner * 10).roundToInt()
        val weightPermille = (shape.weight * 1000).roundToInt()
        cached?.let {
            if (it.sizePx == sizePx && it.uiMode == uiMode &&
                it.cornerPermille == cornerPermille && it.weightPermille == weightPermille
            ) {
                return it.bitmap
            }
        }
        val bitmap = render(sizePx, night, shape)
        cached = Cached(sizePx, uiMode, cornerPermille, weightPermille, bitmap)
        return bitmap
    }

    private data class BaseCache(val base: Bitmap, val night: Boolean, val bitmap: Bitmap)

    @Volatile
    private var baseCache: BaseCache? = null

    /**
     * 复用系统 `mBitmapIcon` 的 alpha/圆角/阴影形状，只重绘内部颜色：
     * - 以 base 的 alpha 作为形状遮罩（与其他图标同源的圆角与柔和边缘）；
     * - 实心区域填 `#2B2B2B`（与旁边图标一致）或浅色白底；
     * - 最后叠加蓝色 OShare 官方矢量 logo。
     */
    private fun renderBase(base: Bitmap, night: Boolean): Bitmap {
        val w = base.width
        val h = base.height
        val src = IntArray(w * h)
        base.getPixels(src, 0, w, 0, 0, w, h)
        val bg = if (night) DARK_BG else LIGHT_BG
        val dst = IntArray(w * h)
        for (i in src.indices) {
            val alpha = src[i] ushr 24
            dst[i] = if (alpha == 0) 0 else (alpha shl 24) or (bg and 0x00FFFFFF)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(dst, 0, w, 0, 0, w, h)
        val canvas = Canvas(out)
        drawLogo(canvas, w)
        return out
    }

    private fun drawLogo(canvas: Canvas, size: Int) {
        val logoSize = (size * LOGO_RATIO).roundToInt().coerceAtLeast(1)
        val left = (size - logoSize) / 2f
        val scale = logoSize / 24f
        canvas.save()
        canvas.translate(left, left)
        canvas.scale(scale, scale)
        canvas.drawPath(logoPath, logoPaint)
        canvas.restore()
    }

    /**
     * 分享面板的 Context 可能被 ColorOS 包了一层固定浅色主题，单看
     * `context.resources.configuration.uiMode` 会误判；这里同时参考应用 Context、
     * 系统 Resources 与 `Settings.Secure["ui_night_mode"]`，保证系统深色模式下一定走深色底。
     */
    private fun isNight(context: Context): Boolean {
        val now = SystemClock.uptimeMillis()
        if (nightAt >= 0 && now - nightAt < CORNER_TTL_MS) return nightCache
        val direct = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val app = context.applicationContext?.resources?.configuration?.uiMode
            ?: Configuration.UI_MODE_NIGHT_UNDEFINED
        val system = android.content.res.Resources.getSystem().configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK
        val setting = runCatching {
            Settings.Secure.getInt(context.contentResolver, "ui_night_mode", -1)
        }.getOrDefault(-1)
        val managerNight = runCatching {
            (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.nightMode
        }.getOrNull()
        val night = direct == Configuration.UI_MODE_NIGHT_YES ||
            (app and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES ||
            system == Configuration.UI_MODE_NIGHT_YES ||
            setting == 2 ||
            managerNight == UiModeManager.MODE_NIGHT_YES
        nightCache = night
        nightAt = now
        return night
    }

    private fun shapeConfig(context: Context): ShapeConfig {
        val now = SystemClock.uptimeMillis()
        shapeConfigCache?.let { if (now - shapeConfigAt < CORNER_TTL_MS) return it }
        val parsed = runCatching {
            val raw = Settings.Secure.getString(context.contentResolver, KEY_ICON_CONFIG)
            if (raw.isNullOrEmpty()) {
                ShapeConfig(DEFAULT_CORNER_DP, DEFAULT_SMOOTH_WEIGHT, DEFAULT_CORNER_G2, DEFAULT_WEIGHT_G2)
            } else {
                val json = JSONObject(raw)
                ShapeConfig(
                    corner = json.optDouble(JSON_SMOOTH_CORNER, DEFAULT_CORNER_DP.toDouble()).toFloat(),
                    weight = json.optDouble(JSON_SMOOTH_WEIGHT, DEFAULT_SMOOTH_WEIGHT.toDouble()).toFloat(),
                    cornerG2 = json.optDouble(JSON_SMOOTH_CORNER_G2, DEFAULT_CORNER_G2.toDouble()).toFloat(),
                    weightG2 = json.optDouble(JSON_SMOOTH_WEIGHT_G2, DEFAULT_WEIGHT_G2.toDouble()).toFloat(),
                )
            }
        }.getOrDefault(ShapeConfig(DEFAULT_CORNER_DP, DEFAULT_SMOOTH_WEIGHT, DEFAULT_CORNER_G2, DEFAULT_WEIGHT_G2))
        val value = ShapeConfig(
            corner = parsed.corner.coerceIn(0f, ICON_BASE_SIZE / 2f),
            weight = parsed.weight,
            cornerG2 = parsed.cornerG2.coerceIn(0f, ICON_BASE_SIZE / 2f),
            weightG2 = parsed.weightG2,
        )
        shapeConfigCache = value
        shapeConfigAt = now
        return value
    }

    private fun render(sizePx: Int, night: Boolean, shape: ShapeConfig): Bitmap {
        val size = sizePx.coerceIn(1, 512)
        val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(square)
        canvas.drawColor(if (night) DARK_BG else LIGHT_BG)
        drawLogo(canvas, size)
        return roundBitmap(square, shape)
    }

    /** 在 Bitmap 层按桌面同一套平滑圆角公式裁切，避免依赖宿主 View 的 mRadius 状态。 */
    private fun roundBitmap(
        src: Bitmap,
        shape: ShapeConfig,
        recycleSource: Boolean = true,
    ): Bitmap {
        val ratio = (shape.corner / ICON_BASE_SIZE).coerceIn(0f, 0.5f)
        val corner = src.width * ratio
        if (corner <= 0f) return src
        val path = smoothRoundRectPath(src.width.toFloat(), src.height.toFloat(), corner, shape.weight)
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.clipPath(path)
        canvas.drawBitmap(src, 0f, 0f, bitmapPaint)
        if (recycleSource) src.recycle()
        return out
    }

    private fun smoothRoundRectPath(w: Float, h: Float, corner: Float, weight: Float): Path {
        oplusPath(w, h, corner, weight)?.let { return it }
        oplusPathAdapter(w, h, corner, weight)?.let { return it }
        return Path().apply { addRoundRect(RectF(0f, 0f, w, h), corner, corner, Path.Direction.CW) }
    }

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
}
