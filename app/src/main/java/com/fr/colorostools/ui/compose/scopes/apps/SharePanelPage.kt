package com.fr.colorostools.ui.compose.scopes.apps

import com.fr.colorostools.R
import com.fr.colorostools.hook.HookEnv
import com.fr.colorostools.hook.hookers.SharePanelBluetoothIconConfig
import com.fr.colorostools.hook.hookers.SharePanelIconConfig
import com.fr.colorostools.hook.hookers.SharePanelShapeConfig
import com.fr.colorostools.ui.compose.scopes.ScopePageSpec
import com.fr.colorostools.utils.SettingsPrefs

/**
 * 「分享面板」功能页（宿主 `com.android.intentresolver`，`pageKey = "share_panel"`）。
 *
 * 三个独立开关：一加互传图标主题化、蓝牙图标深色模式、分享面板图标形状统一。
 * hook 侧见 `hook/hookers/SharePanelIconHook.kt`。
 */
val SharePanelSpec = ScopePageSpec(
    pageKey = "share_panel",
    prefsName = SettingsPrefs,
    packName = HookEnv.PKG_INTENT_RESOLVER,
    scopes = arrayOf(HookEnv.PKG_INTENT_RESOLVER),
    restartEnabled = true,
) {
    val ctx = context ?: return@ScopePageSpec
    switch(
        key = SharePanelIconConfig.KEY_ENABLED,
        title = ctx.getString(R.string.share_panel_icon_enable),
        summary = ctx.getString(R.string.share_panel_icon_enable_summary),
        requiredScopes = arrayOf(HookEnv.PKG_INTENT_RESOLVER),
    )
    switch(
        key = SharePanelBluetoothIconConfig.KEY_ENABLED,
        title = ctx.getString(R.string.share_panel_bluetooth_dark_enable),
        summary = ctx.getString(R.string.share_panel_bluetooth_dark_enable_summary),
        requiredScopes = arrayOf(HookEnv.PKG_INTENT_RESOLVER),
    )
    switch(
        key = SharePanelShapeConfig.KEY_ENABLED,
        title = ctx.getString(R.string.share_panel_shape_enable),
        summary = ctx.getString(R.string.share_panel_shape_enable_summary),
        requiredScopes = arrayOf(HookEnv.PKG_INTENT_RESOLVER),
    )
}
