package com.fr.colorostools.hook.hookers

import android.os.Handler
import android.os.Looper
import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.ref.Reflect
import com.fr.colorostools.utils.DexkitUtils
import com.fr.colorostools.utils.LogUtils
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 功能：软件商店（`com.heytap.market`）**下载并发解耦** —— 解除「安装中任务占满下载并发槽」
 * 的限制，使安装期间仍能继续下载。
 *
 * ## 根因（26.8.60_CN 反向实证）
 *
 * Thor 下载框架给每条任务分配一个 worker，该 worker 贯穿
 * 「下载 → 补丁 → 压缩 → 安装」全流程，**安装结束才释放**；云端配置把队列
 * `maxDownloadNumber` 设为 2 ⇒ 2 个任务进入安装阶段即占满全部 worker，队列判满后不再取新任务。
 * 同时安装管理器 `maxInstallCount` 默认 1（空间 < 10 GB 或缺 INSTALL_PACKAGES 权限时强制 1），
 * 安装串行进一步拉长槽位占用。
 *
 * ⇒ 本模块把 worker 上限抬到 `cap`（默认 4），为安装阶段预留额外槽位；并适度放开并行安装
 * 加快安装队列排空。**不改安装逻辑、不改 APK 本体，纯运行时注入。**
 *
 * ## Hook 点（26.8.60_CN / versionCode 260860 实证）
 *
 * | 目标 | 类 | 成员 |
 * |---|---|---|
 * | 下载客户端 | `a.a.a.pt4`（实现 `com.nearme.thor.app.IDownloadClient`） | `setMaxDownloadCount(I)`、合成 `(pt4,I)` |
 * | 下载队列 | 接口 `a.a.a.gv4` / 实现 `a.a.a.i25` | getter `U+058F`、setter `U+0620`、字段 `U+052B` |
 * | 安装数实验 | `a.a.a.az8` | `getConfiguredMaxInstallCount()`、`getMaxInstallCount(J)` |
 * | 安装配置 | `com.nearme.thor.install.InstallConfig`（未混淆） | `getMaxInstallCount()`、`Builder.maxInstallCount(I)` |
 * | 安装记录 | `com.nearme.thor.install.InstallRecord`（未混淆） | `setCurrentInstallingCount(I)`、`setPendingCount(I)` |
 * | 安装管理器 | `com.nearme.thor.install.a`（未混淆） | 派发 `U+078A`、记录 `U+078F`、map 字段 `U+0588`/`U+0560` |
 *
 * 混淆成员一律以 Unicode 码点标注（部分字体缺字，直接写字面值会显示成方框）：
 * `U+0528`=Ԩ、`U+052B`=ԫ、`U+052C`=Ԭ、`U+0588`=ֈ、`U+0560`=ՠ、`U+058F`=֏、`U+0620`=ؠ、`U+078A`=ފ、`U+078F`=ޏ。
 *
 * ## 为什么「改参数 + 直写私有字段」双写
 *
 * 队列内部判定读的是**私有 int 字段 `U+052B`**，而 setter `U+0620(I)` 并不立刻写它 ——
 * 它把写入任务投给线程池（`U+0620` → `c25.run()` → `i25.U+0782` → `U+077B` 才 `iput`）。
 * 只 hook 方法不改字段会出现「表面上限 4、实际仍按 2 排队」的不一致，所以必须在拦截体里
 * 同步 `setField(queue, U+052B, target)`。
 *
 * ## 为什么拦降级合成方法
 *
 * 客户端合成方法 `Ԩ(pt4,I)` 是云端配置下发并发数的落点（内部还会把不可停止任务重新排序）。
 * 它一开始就有一个 `if (n == queue.getter()) return` 的短路，**一旦队列值被我们抬高，
 * 云端再下发 2 会因为「与新值不等」而一路走到 setter 把上限压回去**。因此在入口按
 * `n < effectiveCap()` 直接吞掉本次调用（不 proceed），等价于原模块 `setResult(null)`。
 *
 * ## 版本通用性（三级定位）
 *
 * 1. **L1 硬编码** —— 上一节那张表，26.8.60_CN 直接命中，零额外开销；
 * 2. **L2 关系推导** —— 队列接口/实现不靠类名，改从「客户端类里那个声明了
 *    `setCallbackExecutor(Executor)` 的字段类型」反推（`setMaxDownloadCount` 与
 *    `getConfiguredMaxInstallCount` 这两个**方法名跨版本稳定**，混淆的是类名）；
 * 3. **L3 DexKit** —— L1/L2 都不中时按形状全 APK 搜索：
 *    客户端 = `implements IDownloadClient` ∧ 声明 `setMaxDownloadCount(int)`，
 *    实验类 = 声明 `getConfiguredMaxInstallCount()`。
 *
 * 安装侧的 `com.nearme.thor.install.*` 三个类名**未混淆**，跨版本无需适配。
 *
 * ⚠️ 已知边界：`U+052B` 字段在 26.10.2_CN 上也叫这个名字，但 `U+052B` 在 26.8.60
 * 同时是队列接口的一个无参 int 方法（返回任务数）—— 判定一律以「实现类里的 primitive int 字段」
 * 为准，不要按名字猜。
 */
internal object MarketDownloadDecoupleHook {

    private const val TAG = "MarketDecouple"

    // ------------------------------------------------------------ 26.8.60_CN 实证的类名
    private const val CLS_CLIENT = "a.a.a.pt4"
    private const val CLS_QUEUE_IFACE = "a.a.a.gv4"
    private const val CLS_QUEUE_IMPL = "a.a.a.i25"
    private const val CLS_EXPERIMENT = "a.a.a.az8"

    /** 未混淆的框架接口 / 安装包类名（跨版本稳定） */
    private const val I_DOWNLOAD_CLIENT = "com.nearme.thor.app.IDownloadClient"
    private const val CLS_INSTALL_CONFIG = "com.nearme.thor.install.InstallConfig"
    private const val CLS_INSTALL_BUILDER = "com.nearme.thor.install.InstallConfig\$Builder"
    private const val CLS_INSTALL_RECORD = "com.nearme.thor.install.InstallRecord"
    private const val CLS_INSTALL_MANAGER = "com.nearme.thor.install.a"
    private const val CLS_INSTALL_INFO = "com.nearme.thor.install.model.InstallInfo"

    /** 明文方法名（跨版本稳定，混淆的是类名而非这些语义方法名） */
    private const val M_CLIENT_SET_MAX = "setMaxDownloadCount"
    private const val M_EXP_CONFIGURED = "getConfiguredMaxInstallCount"
    private const val M_EXP_BY_LONG = "getMaxInstallCount"
    private const val M_CFG_GET_MAX_INSTALL = "getMaxInstallCount"
    private const val M_CFG_BUILDER_MAX_INSTALL = "maxInstallCount"
    private const val M_REC_SET_INSTALLING = "setCurrentInstallingCount"
    private const val M_REC_SET_PENDING = "setPendingCount"
    private const val M_FX_SET_CALLBACK_EXECUTOR = "setCallbackExecutor"

    // ------------------------------------------------------------ 混淆成员（Unicode 码点）
    private const val M_CLIENT_LATER = "\u0528"      // 合成方法 (client,int)V，云端下发并发数的落点
    private const val F_CLIENT_QUEUE = "\u052C"      // 客户端持有的队列对象字段
    private const val M_QUEUE_GET_MAX = "\u058F"     // 队列接口 ()I，直接 iget cap 字段
    private const val M_QUEUE_SET_MAX = "\u0620"     // 队列接口 (I)V，异步写 cap
    private const val F_QUEUE_CAP = "\u052B"         // 队列实现的私有 int cap 字段
    private const val M_INSTALL_NEXT = "\u078A"      // 安装管理器派发下一任务 ()V
    private const val M_INSTALL_REC = "\u078F"       // 安装管理器记录 (InstallInfo)V
    private const val F_INSTALLING_MAP = "\u0588"    // 安装中任务 Map
    private const val F_PENDING_MAP = "\u0560"       // 待安装任务 Map

    private const val CAP_MIN = 2
    private const val CAP_MAX = 10
    private const val INSTALL_MIN = 1
    private const val INSTALL_MAX = 8

    // ------------------------------------------------------------ 运行时状态
    @Volatile
    private var baseCap = 0

    @Volatile
    private var installing = 0

    @Volatile
    private var pending = 0

    @Volatile
    private var lastApplied = -1

    @Volatile
    private var clientRef: WeakReference<Any>? = null

    /** 下载侧 / 实验侧是否已装（后台 DexKit 与主路径可能并发，只装一次） */
    private val clientHooked = AtomicBoolean(false)
    private val experimentHooked = AtomicBoolean(false)

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    // ============================================================ 安装入口

    /**
     * 安装全部钩子。**不看任何总开关** —— 装上即有日志、即开始跟踪安装阶段计数；
     * 是否真正改并发数由功能页三个开关在拦截体内**即时**决定（remote prefs 内存镜像，无需重启宿主）。
     *
     * 安装侧（`com.nearme.thor.install.*`）与下载侧解耦：前者类名明文、永远可装，
     * 后者混淆名可能随版本变，失败只影响下载并发，不影响计数。
     */
    fun install() {
        hookInstallSide()

        val quick = resolveLocal()
        if (quick != null) {
            hookDownloadSide(quick)
            hookExperiment(quick)
            // 下载侧命中但实验类名变了（两者混淆独立）：后台只补实验侧，clientHooked 会挡住重复装配
            if (quick.experiment == null) locateAsync()
            return
        }
        LogUtils.i(
            TAG, "install",
            "26.8.60 硬编码未命中（宿主换版本？）→ 后台 DexKit 按形状定位客户端与实验类",
        )
        locateAsync()
    }

    // ============================================================ L1 硬编码定位

    /** 解析 26.8.60_CN 的类与成员；客户端 / 队列接口 / 队列实现任一缺失即整体失败（转 DexKit） */
    private fun resolveLocal(): Resolved? {
        val loader = HookEnv.classLoader
        val client = Reflect.classOrNull(loader, CLS_CLIENT) ?: return null
        val queueIface = Reflect.classOrNull(loader, CLS_QUEUE_IFACE)
        // 实现类必须存在：capField 的硬编码值 U+052B 只在实现类里成立（接口同名成员是「任务数」方法）
        val queueImpl = Reflect.classOrNull(loader, CLS_QUEUE_IMPL) ?: return null
        val experiment = Reflect.classOrNull(loader, CLS_EXPERIMENT)

        val setMax = methodOf(client, M_CLIENT_SET_MAX, listOf(INT)) ?: return null
        val setter = concreteOverride(queueImpl, queueIface, M_QUEUE_SET_MAX, listOf(INT)) ?: return null

        return Resolved(
            client = client,
            clientSetMax = setMax,
            clientLater = methodOf(client, M_CLIENT_LATER, listOf(client, INT)),
            queueIface = queueIface,
            queueImpl = queueImpl,
            queueGetter = concreteOverride(queueImpl, queueIface, M_QUEUE_GET_MAX, emptyList(), required = false),
            queueSetter = setter,
            capField = F_QUEUE_CAP,
            clientQueueField = F_CLIENT_QUEUE,
            experiment = experiment,
            experimentConfigured = experiment?.let { methodOf(it, M_EXP_CONFIGURED, emptyList()) },
            experimentByLong = experiment?.let { methodOf(it, M_EXP_BY_LONG, listOf(LONG)) },
            origin = "26.8.60 硬编码",
        )
    }

    // ============================================================ L3 DexKit 定位

    /**
     * 后台线程跑 DexKit：9 个 dex / 90 MB 建索引要几百毫秒，
     * 分发点在 `onPackageLoaded`（Application 尚未创建），同步跑会拖慢商店冷启动。
     */
    private fun locateAsync() {
        val thread = Thread({
            val start = android.os.SystemClock.elapsedRealtime()
            val hit = runCatching { resolveByDexKit() }.getOrElse {
                LogUtils.w(TAG, "locate", "DexKit 定位异常：${it.javaClass.simpleName}: ${it.message}")
                null
            }
            val cost = android.os.SystemClock.elapsedRealtime() - start
            if (hit == null) {
                LogUtils.w(
                    TAG, "locate",
                    "DexKit 未定位到下载并发点（${cost}ms），该版本需人工适配 " +
                        "（先看 IDownloadClient 是否还声明 setMaxDownloadCount(int)）",
                )
                return@Thread
            }
            LogUtils.i(TAG, "locate", "DexKit 命中 ${hit.origin}（${cost}ms）")
            hookDownloadSide(hit)
            hookExperiment(hit)
        }, "fkcoloros-market-locate")
        thread.isDaemon = true
        thread.start()
    }

    /**
     * 形状定位，两步：
     *
     * 1. **客户端类** = 实现 `IDownloadClient` ∧ 声明 `setMaxDownloadCount(int)` 的唯一类。
     *    接口名与方法名都跨版本稳定，因此完全不依赖混淆类名；
     * 2. **队列** = 客户端类里「类型是接口、且该接口声明了 `setCallbackExecutor(Executor)`」的字段
     *    —— 该字段（26.8.60 为 `U+052C`）指向队列接口，其实现在同一 APK 里。
     *
     * 队列的 cap 字段取「实现类里唯一的 primitive int 字段」：26.8.60 的 `a.a.a.i25` 只有
     * `U+052B` 一个 int 字段，其余是对象引用。
     */
    private fun resolveByDexKit(): Resolved? {
        val apk = HookEnv.hostApkPath()
        if (apk.isNullOrEmpty()) {
            LogUtils.w(TAG, "locate", "拿不到宿主 APK 路径（HookEnv.hostApkPath 为空），跳过")
            return null
        }
        val loader = HookEnv.classLoader

        var clientName: String? = null
        var experimentName: String? = null
        DexkitUtils.create(apk) { bridge ->
            clientName = bridge.findClass {
                matcher {
                    addInterface(I_DOWNLOAD_CLIENT)
                    addMethod {
                        name(M_CLIENT_SET_MAX)
                        paramTypes("int")
                    }
                }
            }.firstOrNull()?.name
            experimentName = bridge.findClass {
                matcher {
                    addMethod { name(M_EXP_CONFIGURED) }
                }
            }.firstOrNull()?.name
        }

        val client = Reflect.classOrNull(loader, clientName ?: return null) ?: return null
        val setMax = methodOf(client, M_CLIENT_SET_MAX, listOf(INT)) ?: return null

        // 队列接口：客户端字段里「类型是接口且声明 setCallbackExecutor」的那个
        val queueField = client.declaredFields.firstOrNull { f ->
            val t = f.type
            t.isInterface && t.declaredMethods.any { it.name == M_FX_SET_CALLBACK_EXECUTOR }
        } ?: run {
            LogUtils.w(TAG, "locate", "客户端 ${client.name} 里找不到队列字段（无声明 setCallbackExecutor 的接口类型字段）")
            return null
        }
        val queueIface = queueField.type
        val ifaceSetter = queueIface.declaredMethods.firstOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == INT && it.returnType == Void.TYPE
        } ?: run {
            LogUtils.w(TAG, "locate", "队列接口 ${queueIface.name} 里找不到 (int)V setter")
            return null
        }

        // 队列实现类 + 唯一 int 字段
        var implName: String? = null
        DexkitUtils.create(apk) { bridge ->
            implName = bridge.findClass {
                matcher { addInterface(queueIface.name) }
            }.map { it.name }.firstOrNull()
        }
        val queueImpl = Reflect.classOrNull(loader, implName ?: return null)
        val capField = queueImpl?.declaredFields?.firstOrNull { it.type == INT }?.name
        if (capField == null) {
            LogUtils.w(TAG, "locate", "队列实现 ${queueImpl?.name} 里找不到唯一 int 字段，字段直写将跳过")
        }
        // 接口方法只是抽象声明，hook 它不会被执行；必须挂实现类里的具体重写
        val setter = concreteOverride(queueImpl, queueIface, ifaceSetter.name, listOf(INT))
            ?: return null

        val experiment = experimentName?.let { Reflect.classOrNull(loader, it) }

        return Resolved(
            client = client,
            clientSetMax = setMax,
            clientLater = client.declaredMethods.firstOrNull {
                it.parameterTypes.size == 2 && it.parameterTypes[0] == client &&
                    it.parameterTypes[1] == INT && it.returnType == Void.TYPE
            }?.apply { isAccessible = true },
            queueIface = queueIface,
            queueImpl = queueImpl,
            // 实现类里 ()I 有两个候选（cap getter 与任务数 getter）：只取「方法体读本类 int 字段」不可靠，
            // 故 DexKit 分支不单独挂 getter —— setter 改参数 + 字段直写已覆盖全部写路径
            queueGetter = null,
            queueSetter = setter,
            capField = capField,
            clientQueueField = queueField.name,
            experiment = experiment,
            experimentConfigured = experiment?.let { methodOf(it, M_EXP_CONFIGURED, emptyList()) },
            experimentByLong = experiment?.let { methodOf(it, M_EXP_BY_LONG, listOf(LONG)) },
            origin = "DexKit 形状（client=${client.name}, queue=${queueIface.name}）",
        )
    }

    // ============================================================ 下载侧钩子

    private fun hookDownloadSide(r: Resolved) {
        if (!clientHooked.compareAndSet(false, true)) return
        var ok = 0

        // ① 客户端 setMaxDownloadCount(int)：记录原始基准 + 抬高实参 + 直写队列私有字段
        runCatching {
            HookEnv.module.hook(r.clientSetMax).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? = onClientSetMax(chain, r)
            })
            ok++
        }.onFailure { LogUtils.w(TAG, "install", "挂 ${r.client.name}#${r.clientSetMax.name} 失败：${it.message}") }

        // ② 客户端合成方法 (client,int)：云端下发的落点，降级直接吞掉
        r.clientLater?.let { m ->
            runCatching {
                HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? = onClientLater(chain)
                })
                ok++
            }.onFailure { LogUtils.w(TAG, "install", "挂 ${r.client.name}#${m.name} 失败：${it.message}") }
        }

        // ③ 队列 setter：抬实参 + 无条件回归字段
        if (r.queueImpl != null) {
            runCatching {
                HookEnv.module.hook(r.queueSetter).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? = onQueueSetMax(chain, r)
                })
                ok++
            }.onFailure {
                LogUtils.e(
                    TAG, "install",
                    "挂队列 setter ${r.queueImpl.name}#${r.queueSetter.name} 失败：${it.javaClass.simpleName}: ${it.message}",
                )
            }
        }

        // ④ 队列 getter：兜一条「有人不信字段、直接返回常数」的路径（DexKit 分支可能没有）
        r.queueGetter?.let { m ->
            runCatching {
                HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? = onQueueGetMax(chain)
                })
                ok++
            }.onFailure { LogUtils.w(TAG, "install", "挂队列 getter 失败：${it.message}") }
        }

        LogUtils.anchor(
            TAG, "install",
            "下载并发解耦已装（${r.origin}）：$ok 个钩子，cap=${cap()} dynamic=${dynamic()} base=$baseCap",
        )
    }

    /** 客户端 `setMaxDownloadCount(int)`：基准从**原始值**取最小，再换成动态/静态目标值 */
    private fun onClientSetMax(chain: XposedInterface.Chain, r: Resolved): Any? {
        val orig = runCatching { (chain.getArg(0) as Number).toInt() }.getOrNull()
            ?: return chain.proceed()
        // 基准与客户端引用无论如何都记（无副作用，关着开关也为后续打开做好准备）
        observeBase(orig)
        clientRef = chain.thisObject?.let { WeakReference(it) }

        if (!unlink()) return chain.proceed()

        val target = effectiveCap()
        lastApplied = target
        forceQueueCap(chain.thisObject, target, r)

        val args = chain.args.toTypedArray()
        args[0] = target
        LogUtils.d(
            TAG, "client.setMax",
            "并发上限 $orig -> $target（安装阶段 ${installing}+${pending}）",
        )
        return chain.proceed(args)
    }

    /**
     * 客户端合成方法 `(client,int)`：云端配置下发并发数的入口。
     *
     * 入口语义：`n < 1` 直接 return，随后 `iput n -> client.字段`、比较队列当前值、
     * 降级时重排不可停止任务，最后调队列 setter。**一旦队列值被抬高，云端下发 2 会被它压回去**，
     * 所以在 `n < effectiveCap` 时整段跳过（不 proceed）。
     */
    private fun onClientLater(chain: XposedInterface.Chain): Any? {
        if (!unlink()) return chain.proceed()
        val want = runCatching { (chain.getArg(1) as Number).toInt() }.getOrNull()
            ?: return chain.proceed()
        val target = effectiveCap()
        if (want < target) {
            LogUtils.d(TAG, "client.later", "拦下降级调用 $want < $target")
            return null
        }
        return chain.proceed()
    }

    /** 队列 `setter(int)`：抬实参，并**无条件**把真实私有字段写成目标值 */
    private fun onQueueSetMax(chain: XposedInterface.Chain, r: Resolved): Any? {
        if (!unlink()) return chain.proceed()
        val target = effectiveCap()
        val orig = runCatching { (chain.getArg(0) as Number).toInt() }.getOrNull()
        val args = chain.args.toTypedArray()
        if (orig != null && orig < target) args[0] = target
        runCatching {
            val f = r.capField ?: return@runCatching
            Reflect.setField(chain.thisObject, f, target)
        }
        lastApplied = target
        LogUtils.d(TAG, "queue.setMax", "${orig ?: "?"} -> $target（字段直写）")
        return chain.proceed(args)
    }

    /** 队列 `getter()`：结果低于目标值时抬到目标值 */
    private fun onQueueGetMax(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        if (!unlink()) return result
        val current = (result as? Number)?.toInt() ?: 0
        val target = effectiveCap()
        return if (current < target) target else result
    }

    /** 直写队列的真实 cap 字段（客户端 → 队列对象 → 私有 int）；字段名取定位结果，L1 下即 U+052C/U+052B */
    private fun forceQueueCap(client: Any?, cap: Int, r: Resolved) {
        if (client == null) return
        val queueField = r.clientQueueField ?: return
        val capField = r.capField ?: return
        runCatching {
            val queue = Reflect.getField(client, queueField) ?: return
            Reflect.setField(queue, capField, cap)
        }
    }

    // ============================================================ 实验侧钩子（并行安装）

    private fun hookExperiment(r: Resolved) {
        val cls = r.experiment
        if (cls == null) {
            LogUtils.w(TAG, "install", "安装数实验类未定位，仅安装并发数部分生效（并行安装不生效）")
            return
        }
        if (!experimentHooked.compareAndSet(false, true)) return
        var ok = 0

        // 系统空间/权限不足时强制 1 的判定：让它直接返回设置值
        r.experimentConfigured?.let { m ->
            runCatching {
                HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val orig = chain.proceed()
                        return if (parallel()) maxInstall() else orig
                    }
                })
                ok++
            }.onFailure { LogUtils.w(TAG, "install", "挂 $M_EXP_CONFIGURED 失败：${it.message}") }
        }

        r.experimentByLong?.let { m ->
            runCatching {
                HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val orig = chain.proceed()
                        return if (parallel()) maxInstall() else orig
                    }
                })
                ok++
            }.onFailure { LogUtils.w(TAG, "install", "挂 $M_EXP_BY_LONG(J) 失败：${it.message}") }
        }

        // 安装配置：直接读设置值（Builder 侧同理，防止别处用 Builder 拼配置把值塞回去）
        if (parallel()) {
            runCatching {
                val cfg = Reflect.classOrNull(HookEnv.classLoader, CLS_INSTALL_CONFIG)
                val getter = methodOf(cfg, M_CFG_GET_MAX_INSTALL, emptyList())
                if (getter != null) {
                    HookEnv.module.hook(getter).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val orig = chain.proceed()
                            return if (parallel()) maxInstall() else orig
                        }
                    })
                    ok++
                }
                val builder = Reflect.classOrNull(HookEnv.classLoader, CLS_INSTALL_BUILDER)
                val setter = methodOf(builder, M_CFG_BUILDER_MAX_INSTALL, listOf(INT))
                if (setter != null) {
                    HookEnv.module.hook(setter).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            if (!parallel()) return chain.proceed()
                            val args = chain.args.toTypedArray()
                            args[0] = maxInstall()
                            return chain.proceed(args)
                        }
                    })
                    ok++
                }
            }.onFailure { LogUtils.w(TAG, "install", "挂 InstallConfig 失败：${it.message}") }
        }

        LogUtils.anchor(TAG, "install", "并行安装钩子已装（${r.origin}）：$ok 个，maxInstall=${maxInstall()}")
    }

    // ============================================================ 安装侧钩子（阶段计数）

    /**
     * 安装阶段计数：`InstallRecord` 两个 setter 是计数唯一入口，
     * 安装管理器派发/记录后从两张 Map 复核（防止有人绕过 setter 直接改 Map）。
     *
     * 这组钩子**永远装**：它是「动态补偿模式」的数据来源，只读、不改任何宿主值。
     */
    private fun hookInstallSide() {
        val loader = HookEnv.classLoader
        var ok = 0

        runCatching {
            val record = Reflect.classOrNull(loader, CLS_INSTALL_RECORD) ?: return@runCatching
            methodOf(record, M_REC_SET_INSTALLING, listOf(INT))?.let { m ->
                HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        runCatching { setInstalling((chain.getArg(0) as Number).toInt()) }
                        return chain.proceed()
                    }
                })
                ok++
            }
            methodOf(record, M_REC_SET_PENDING, listOf(INT))?.let { m ->
                HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        runCatching { setPending((chain.getArg(0) as Number).toInt()) }
                        return chain.proceed()
                    }
                })
                ok++
            }
        }.onFailure { LogUtils.w(TAG, "install", "挂 InstallRecord 失败：${it.message}") }

        runCatching {
            val mgr = Reflect.classOrNull(loader, CLS_INSTALL_MANAGER) ?: return@runCatching
            methodOf(mgr, M_INSTALL_NEXT, emptyList())?.let { m ->
                HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val r = chain.proceed()
                        runCatching { syncFromMaps(chain.thisObject) }
                        return r
                    }
                })
                ok++
            }
            val info = Reflect.classOrNull(loader, CLS_INSTALL_INFO)
            if (info != null) {
                methodOf(mgr, M_INSTALL_REC, listOf(info))?.let { m ->
                    HookEnv.module.hook(m).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val r = chain.proceed()
                            runCatching { syncFromMaps(chain.thisObject) }
                            return r
                        }
                    })
                    ok++
                }
            }
        }.onFailure { LogUtils.w(TAG, "install", "挂安装管理器失败：${it.message}") }

        if (ok > 0) LogUtils.i(TAG, "install", "安装阶段计数已接（$ok 个钩子）")
    }

    /** 从安装管理器的两张 Map 复核计数（Map 字段名跨版本稳定：U+0588 / U+0560） */
    private fun syncFromMaps(mgr: Any?) {
        if (mgr == null) return
        (Reflect.getField(mgr, F_INSTALLING_MAP) as? Map<*, *>)?.let { setInstalling(it.size) }
        (Reflect.getField(mgr, F_PENDING_MAP) as? Map<*, *>)?.let { setPending(it.size) }
    }

    // ============================================================ 并发数策略

    /**
     * 「原始基准」= 观测到的**最小**下载并发数（云端下发的 2）。
     *
     * 取最小值而不是最新值：我们自己会把值抬到 cap，若按最新值记录，基准会被自己污染成 4，
     * 之后关掉开关也回不到 2。上限 32 是为了挡住某些版本把参数当总任务数传进来的误判。
     */
    private fun observeBase(v: Int) {
        if (v < 1 || v > 32) return
        synchronized(this) {
            if (baseCap == 0 || v < baseCap) baseCap = v
        }
    }

    private fun stageCount(): Int = installing.coerceAtLeast(0) + pending.coerceAtLeast(0)

    /**
     * 目标并发数：
     *
     * - 静态模式（默认）：`max(基准, cap)` —— 始终为安装阶段预留 `cap` 个槽位；
     * - 动态模式：`基准 + 安装阶段任务数` —— **无安装任务时并发严格等于原版**，副作用最小。
     *
     * 一律夹在 [2,10]：低于 2 等于把功能关掉，高于 10 会压垮带宽与存储。
     */
    private fun effectiveCap(): Int {
        val base = if (baseCap > 0) baseCap else 2
        if (!unlink()) return base
        val target = if (dynamic()) base + stageCount() else maxOf(base, cap())
        return target.coerceIn(CAP_MIN, CAP_MAX)
    }

    private fun setInstalling(v: Int) {
        val n = v.coerceAtLeast(0)
        if (n == installing) return
        installing = n
        onStageChanged()
    }

    private fun setPending(v: Int) {
        val n = v.coerceAtLeast(0)
        if (n == pending) return
        pending = n
        onStageChanged()
    }

    private fun onStageChanged() {
        if (LogUtils.isEnabled()) {
            LogUtils.d(TAG, "stage", "安装中=$installing 待安装=$pending 目标并发=${effectiveCap()}")
        }
        requestReapply()
    }

    /**
     * 动态模式下安装阶段变化 ⇒ 回主线程重放一次并发数。
     *
     * 传的是 [effectiveCap] 本身（不是基准值）：重放会再次经过客户端钩子，
     * 钩子内部会重新计算一次，两次结果一致所以幂等；直接传正确值也让「钩子未装」的降级路径行为正确。
     */
    private fun requestReapply() {
        if (!dynamic() || !unlink()) return
        val target = effectiveCap()
        if (target == lastApplied) return
        val client = clientRef?.get() ?: return
        mainHandler.post {
            runCatching {
                Reflect.callByName(client, M_CLIENT_SET_MAX, target)
                LogUtils.d(TAG, "reapply", "重放并发上限 -> $target")
            }.onFailure { LogUtils.w(TAG, "reapply", "重放失败：${it.message}") }
        }
    }

    // ============================================================ 配置读取（remote prefs 内存镜像）

    private fun unlink(): Boolean = HookEnv.settingBoolean(MarketDecoupleConfig.KEY_UNLINK, false)

    private fun dynamic(): Boolean = HookEnv.settingBoolean(MarketDecoupleConfig.KEY_DYNAMIC, false)

    private fun parallel(): Boolean = HookEnv.settingBoolean(MarketDecoupleConfig.KEY_PARALLEL, false)

    private fun cap(): Int = HookEnv.settingInt(MarketDecoupleConfig.KEY_CAP, 4).coerceIn(CAP_MIN, CAP_MAX)

    private fun maxInstall(): Int =
        HookEnv.settingInt(MarketDecoupleConfig.KEY_MAX_INSTALL, 2).coerceIn(INSTALL_MIN, INSTALL_MAX)

    // ============================================================ 小工具

    private val INT = Integer.TYPE
    private val LONG = java.lang.Long.TYPE

    private fun methodOf(cls: Class<*>?, name: String, params: List<Class<*>?>): Method? {
        if (cls == null) return null
        return cls.declaredMethods.firstOrNull { m ->
            m.name == name && m.parameterTypes.size == params.size &&
                params.withIndex().all { (i, want) -> want == null || m.parameterTypes[i] == want }
        }?.apply { isAccessible = true }
    }

    /**
     * 取**实现类**上的具体重写方法，而不是接口上的抽象声明。
     *
     * LSPosed 拒绝 hook 抽象方法（`Cannot hook abstract methods`）：接口方法在 DEX 里
     * 没有方法体，hook 上去也不会被执行 —— 真正被调用的是实现类里的重写。
     * 所以定位一律以实现类为准，接口只用来推导名字与签名。
     *
     * 实现类上找不到时（方法定义在更上层的基类里）再沿父类链找，仍然只接受具体方法。
     *
     * @param required 传 false 表示该通道可选（如 getter 只是兜底路径），缺失不算降级、不打 WARN。
     */
    private fun concreteOverride(
        impl: Class<*>?,
        iface: Class<*>?,
        name: String,
        params: List<Class<*>?>,
        required: Boolean = true,
    ): Method? {
        fun pick(c: Class<*>?): Method? = c?.declaredMethods?.firstOrNull { m ->
            m.name == name && m.parameterTypes.size == params.size &&
                params.withIndex().all { (i, want) -> want == null || m.parameterTypes[i] == want } &&
                !Modifier.isAbstract(m.modifiers)
        }?.apply { isAccessible = true }

        var c: Class<*>? = impl
        while (c != null && c != Any::class.java) {
            pick(c)?.let { return it }
            c = c.superclass
        }
        // 接口上只有抽象声明，落到这里说明实现类没重写 —— 宁可报错也不要 hook 个空壳
        if (required) {
            LogUtils.w(
                TAG, "locate",
                "实现类 ${impl?.name ?: "null"} 里找不到 $name 的具体重写（接口 ${iface?.name}），该通道跳过",
            )
        }
        return null
    }

    /** 一次定位的结果：L1 与 L3 共用同一套装配代码 */
    private class Resolved(
        val client: Class<*>,
        val clientSetMax: Method,
        val clientLater: Method?,
        val queueIface: Class<*>?,
        val queueImpl: Class<*>?,
        val queueGetter: Method?,
        val queueSetter: Method,
        val capField: String?,
        val clientQueueField: String?,
        val experiment: Class<*>?,
        val experimentConfigured: Method?,
        val experimentByLong: Method?,
        val origin: String,
    )
}

/**
 * 软件商店「下载并发解耦」的功能开关（App 功能页写入、hook 侧读取，同一份 remote prefs）。
 *
 * 与上游模块的差异：**没有 `enabled` 总开关** —— 是否生效完全由 [KEY_UNLINK]（核心开关）
 * 与 [KEY_PARALLEL]（并行安装）各自决定，装上模块即可见日志、可跟踪安装阶段计数。
 */
internal object MarketDecoupleConfig {
    /** 核心：解除下载并发占用（抬高 worker 上限并拦截云配置降级） */
    const val KEY_UNLINK = "market_unlink_downloads"

    /** 动态补偿：并发 = 原始值 + 安装阶段任务数（无安装任务时与原版一致） */
    const val KEY_DYNAMIC = "market_dynamic_mode"

    /** 并行安装：抬高 maxInstallCount 加快安装队列排空 */
    const val KEY_PARALLEL = "market_parallel_install"

    /** 下载队列 worker 上限（2-10，默认 4） */
    const val KEY_CAP = "market_cap"

    /** 最大并行安装数（1-8，默认 2） */
    const val KEY_MAX_INSTALL = "market_max_install"
}