package com.fr.colorostools.ui.compose.scopes.apps

import com.fr.colorostools.R
import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.hook.hookers.MarketDecoupleConfig
import com.fr.colorostools.ui.compose.scopes.ScopePageSpec
import com.fr.colorostools.utils.SettingsPrefs

/**
 * 软件商店（宿主 `com.heytap.market`）功能页 —— 功能树里的「软件商店」节点。
 *
 * 只挂一个宿主：商店的下载队列与安装管理器都在同一进程，不存在第二作用域。
 * 上游模块同时兼容 `com.oppo.market`（旧包名），本机不装该包故不纳入作用域 ——
 * 作用域越小，注入面与性能影响越小。
 *
 * 五项配置（同一宿主，故合并为一页）：
 *
 * 1. **解除下载并发占用**：抬高 Thor 下载队列 worker 上限（默认 4），并拦截云端配置把上限降回 2。
 *    hook 侧 `MarketDownloadDecoupleHook#onClientSetMax` / `#onQueueSetMax` / `#onClientLater`。
 * 2. **动态补偿模式**：并发 = 原始值 + 安装中/待安装任务数；无安装任务时严格保持原版并发。
 *    hook 侧 `#effectiveCap`（数据来源 `InstallRecord` 计数 + 安装管理器两张 Map 复核）。
 * 3. **允许并行安装**：抬高 `maxInstallCount`（应用默认 1，空间 < 10 GB 或缺权限时强制 1），
 *    加快安装队列排空。hook 侧 `#hookExperiment`。
 * 4. **worker 上限** / 5. **最大并行安装数**：数值参数。
 *
 * 下载解耦本身不依赖并行安装：关掉第 3 项，安装期间的下载仍可继续。
 *
 * 改完**重启软件商店**生效（钩子装在应用进程启动时；开关值本身在拦截体内即时读取）。
 *
 * 页面标识 `pageKey = "oplus_market"`，与旧功能树节点、搜索索引、`page()` 跳转自映射一致。
 */
val MarketSpec = ScopePageSpec(
    pageKey = "oplus_market",
    prefsName = SettingsPrefs,
    packName = HookEnv.PKG_MARKET,
    scopes = arrayOf(HookEnv.PKG_MARKET),
    restartEnabled = true,
) {
    val ctx = context ?: return@ScopePageSpec

    category(ctx.getString(R.string.market_category_download))
    switch(
        key = MarketDecoupleConfig.KEY_UNLINK,
        title = ctx.getString(R.string.market_unlink_downloads),
        summary = ctx.getString(R.string.market_unlink_downloads_summary),
        // 作用域门禁：打开开关前先检测 com.heytap.market 是否在作用域内，缺失则弹窗补全
        requiredScopes = arrayOf(HookEnv.PKG_MARKET),
    )
    switch(
        key = MarketDecoupleConfig.KEY_DYNAMIC,
        title = ctx.getString(R.string.market_dynamic_mode),
        summary = ctx.getString(R.string.market_dynamic_mode_summary),
        requiredScopes = arrayOf(HookEnv.PKG_MARKET),
    )
    slider(
        key = MarketDecoupleConfig.KEY_CAP,
        title = ctx.getString(R.string.market_cap),
        summary = ctx.getString(R.string.market_cap_summary),
        valueRange = 2..10,
        default = 4,
    )

    category(ctx.getString(R.string.market_category_install))
    switch(
        key = MarketDecoupleConfig.KEY_PARALLEL,
        title = ctx.getString(R.string.market_parallel_install),
        summary = ctx.getString(R.string.market_parallel_install_summary),
        requiredScopes = arrayOf(HookEnv.PKG_MARKET),
    )
    slider(
        key = MarketDecoupleConfig.KEY_MAX_INSTALL,
        title = ctx.getString(R.string.market_max_install),
        summary = ctx.getString(R.string.market_max_install_summary),
        valueRange = 1..8,
        default = 2,
    )
}