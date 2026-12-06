package com.fr.colorostools.ui.compose.scopes.apps

import com.fr.colorostools.R
import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.hook.hookers.DirectServiceConfig
import com.fr.colorostools.ui.compose.scopes.ScopePageSpec
import com.fr.colorostools.utils.SettingsPrefs

/**
 * 小布识屏（宿主 `com.coloros.colordirectservice`）功能页。
 *
 * 页面标识 `pageKey = "oplus_direct_ui"`：功能树里旧节点已存在，不新增顶层节点；
 * `pageTargetMap` 也已有 `oplusDirectUI` 自映射，搜索与 `page()` 跳转可直接命中。
 *
 * 三组开关：
 *
 * 1. **核心解锁**：总开关、应用/页面白名单、系统界面与桌面。
 * 2. **性能与功耗**：长按触发时长。
 * 3. **边界与隐私**：商品比价应用/页面白名单。
 *
 * 每个开关的 summary 都写明作用、副作用与性能/功耗影响；改动需重启小布识屏进程，
 * 首次打开总开关后钩子才在宿主进程里完成安装，之后拨动子开关即时生效
 * （钩子常驻，回调内每 64 次采样一次 remote prefs）。
 */
val DirectServiceSpec = ScopePageSpec(
    pageKey = "oplus_direct_ui",
    prefsName = SettingsPrefs,
    packName = HookEnv.PKG_COLORDIRECT,
    scopes = arrayOf(HookEnv.PKG_COLORDIRECT),
    restartEnabled = true,
) {
    val ctx = context ?: return@ScopePageSpec
    val scope = arrayOf(HookEnv.PKG_COLORDIRECT)

    category(
        ctx.getString(R.string.direct_service_category_core),
        ctx.getString(R.string.direct_service_category_core_summary),
    )
    switch(
        key = DirectServiceConfig.KEY_ENABLED,
        title = ctx.getString(R.string.direct_service_enable),
        summary = ctx.getString(R.string.direct_service_enable_summary),
        default = DirectServiceConfig.DEFAULT_ENABLED,
        requiredScopes = scope,
    )
    switch(
        key = DirectServiceConfig.KEY_UNLOCK_APPS,
        title = ctx.getString(R.string.direct_service_unlock_apps),
        summary = ctx.getString(R.string.direct_service_unlock_apps_summary),
        default = DirectServiceConfig.DEFAULT_UNLOCK_APPS,
        requiredScopes = scope,
    )
    switch(
        key = DirectServiceConfig.KEY_ALLOW_SYSTEM_UI,
        title = ctx.getString(R.string.direct_service_allow_system_ui),
        summary = ctx.getString(R.string.direct_service_allow_system_ui_summary),
        default = DirectServiceConfig.DEFAULT_ALLOW_SYSTEM_UI,
        requiredScopes = scope,
    )

    category(
        ctx.getString(R.string.direct_service_category_perf),
        ctx.getString(R.string.direct_service_category_perf_summary),
    )
    switch(
        key = DirectServiceConfig.KEY_SHORT_PRESS,
        title = ctx.getString(R.string.direct_service_short_press),
        summary = ctx.getString(R.string.direct_service_short_press_summary),
        default = DirectServiceConfig.DEFAULT_SHORT_PRESS,
        requiredScopes = scope,
    )

    category(
        ctx.getString(R.string.direct_service_category_boundary),
        ctx.getString(R.string.direct_service_category_boundary_summary),
    )
    switch(
        key = DirectServiceConfig.KEY_SHOP_ALL_APPS,
        title = ctx.getString(R.string.direct_service_shop_all_apps),
        summary = ctx.getString(R.string.direct_service_shop_all_apps_summary),
        default = DirectServiceConfig.DEFAULT_SHOP_ALL_APPS,
        requiredScopes = scope,
    )
}