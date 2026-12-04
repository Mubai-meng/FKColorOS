import java.io.FileInputStream
import java.util.Properties

val keystorePropertiesFile: File = rootProject.file("keystore/keystore.properties")
val keystoreProperties = Properties()
// keystore/ 整个目录被 .gitignore 忽略，仓库里没有这两样东西：
// CI 上靠 Secrets 在构建前还原，本地靠自备。缺文件时不能让配置阶段直接炸掉
// （FileNotFoundException 会连 assembleDebug 都跑不起来），改为留空，
// 由 app/build.gradle.kts 在没有签名信息时退回 Gradle 的 debug 签名。
if (keystorePropertiesFile.isFile) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
} else {
    logger.lifecycle("未找到 keystore/keystore.properties，签名信息留空（release 构建会失败，debug 走默认签名）")
}

// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.lsplugin.lsparanoid) apply false
}

extra["jdkVersion"] = 21

extra["storeFile"] = keystoreProperties.getProperty("storeFile")
extra["storePassword"] = keystoreProperties.getProperty("storePassword")
extra["keyAlias"] = keystoreProperties.getProperty("keyAlias")
extra["keyPassword"] = keystoreProperties.getProperty("keyPassword")

tasks {
    register("clean", Delete::class) {
        delete(layout.buildDirectory)
        description = ""
    }
}