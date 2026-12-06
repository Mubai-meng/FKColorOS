package com.fr.colorostools.hook.hookers

/**
 * 「小布识屏」识屏限制解除的开关。
 *
 * App 设置页写入、hook 侧读取，两边同一份 remote prefs。
 *
 * 总开关默认 **false**：钩子装上不等于改变行为，用户显式打开后才生效。
 * 所有子开关只在总开关打开时参与判定；关闭总开关后每个钩子原样 `proceed()`。
 */
internal object DirectServiceConfig {

    /** 总开关：启用识屏限制解除 */
    const val KEY_ENABLED = "direct_service_unlock_enabled"

    /** 解除应用/页面/控件/OCR 白名单限制 */
    const val KEY_UNLOCK_APPS = "direct_service_unlock_apps"

    /** 允许在系统界面、桌面、最近任务、截屏界面上识屏 */
    const val KEY_ALLOW_SYSTEM_UI = "direct_service_allow_system_ui"

    /** 缩短长按触发与加载等待（2000ms → 400ms） */
    const val KEY_SHORT_PRESS = "direct_service_short_press"

    /** 商品比价不再限制淘宝/天猫/京东指定页面 */
    const val KEY_SHOP_ALL_APPS = "direct_service_shop_all_apps"

    const val DEFAULT_ENABLED = false
    const val DEFAULT_UNLOCK_APPS = true
    const val DEFAULT_ALLOW_SYSTEM_UI = false
    const val DEFAULT_SHORT_PRESS = true
    const val DEFAULT_SHOP_ALL_APPS = false

    /** 缩短后的长按触发时长（原版 2000ms） */
    const val SHORT_PRESS_MS = 400L

    /** 缩短后的长按加载等待（原版 1600ms） */
    const val SHORT_PRESS_LOAD_MS = 300L

    /** 缩短后的长按动画（原版 1200ms） */
    const val SHORT_PRESS_ANIM_MS = 150L
}