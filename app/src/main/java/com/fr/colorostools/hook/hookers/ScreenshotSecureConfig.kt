package com.fr.colorostools.hook.hookers

/**
 * 「截屏解除安全窗口限制」（系统框架页）的开关。
 *
 * App 设置页写入、hook 侧读取，两边同一份 remote prefs。
 *
 * 默认 **false**：这是一个全局行为开关，装上模块不等于立刻改变所有窗口的
 * secure 语义；用户显式打开后才生效。UI 的 `default=` 只做展示，
 * 未落盘时 hook 侧读到的是这里的默认值。
 */
internal object ScreenshotSecureConfig {

    /** 总开关：允许截取带 FLAG_SECURE / 敏感内容策略的窗口 */
    const val KEY_ENABLED = "screenshot_secure_unlock_enabled"
}