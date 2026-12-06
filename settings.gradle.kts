enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // GitHub Actions 的 runner 在 Azure 海外区，访问 aliyun 国内镜像会间歇性返回 502，
        // 表现为插件"明明存在却 was not found"（Gradle 只报找不到，不报 502，极难定位）。
        // Actions 会自动注入 CI=true，据此把官方源提到前面；本地仍优先 aliyun 加速。
        if (System.getenv("CI").isNullOrBlank()) {
            maven("https://maven.aliyun.com/repository/public")
            mavenCentral()
        } else {
            // runner 在 Azure 海外区，访问 aliyun 间歇 502；表现为插件"明明存在却 was not found"。
            // 官方源在前，再补一个 Google 托管的 Central 镜像兜底，最后才是 aliyun。
            mavenCentral()
            maven("https://maven-central.storage-download.googleapis.com/maven2")
            maven("https://maven.aliyun.com/repository/public")
        }
        gradlePluginPortal()
        maven("https://jitpack.io")
        maven("https://api.xposed.info")
        // 详情请前往：https://github.com/HighCapable/maven-repository
        // 中国大陆用户请将下方的 "raw.githubusercontent.com" 修改为 "raw.gitmirror.com"
        maven("https://raw.githubusercontent.com/HighCapable/maven-repository/main/repository/releases")
    }
}

plugins {
    id("com.highcapable.gropify") version "1.0.2"
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

gropify {
    isEnabled = true
    debugMode = false
    global {
        sourceCode {
            includeKeys("^project\\..*$".toRegex())
            isRestrictedAccessEnabled = true
        }
    }
    rootProject {
        common {
            isEnabled = true
        }
    }
    projects(":app", ":hidden-api-stub") {
        common {
            isEnabled = true
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenLocal {
            content { includeGroup("com.highcapable.yukihookapi") }
            content { includeGroup("com.highcapable.kavaref") }
        }
        google()
        // 与 pluginManagement 同理：CI 上 aliyun 不稳定，官方源优先。
        if (System.getenv("CI").isNullOrBlank()) {
            maven("https://maven.aliyun.com/repository/public")
            mavenCentral()
        } else {
            // runner 在 Azure 海外区，访问 aliyun 间歇 502；表现为插件"明明存在却 was not found"。
            // 官方源在前，再补一个 Google 托管的 Central 镜像兜底，最后才是 aliyun。
            mavenCentral()
            maven("https://maven-central.storage-download.googleapis.com/maven2")
            maven("https://maven.aliyun.com/repository/public")
        }
        maven("https://jitpack.io")
        maven("https://api.xposed.info")
        // 详情请前往：https://github.com/HighCapable/maven-repository
        // 中国大陆用户请将下方的 "raw.githubusercontent.com" 修改为 "raw.gitmirror.com"
        maven("https://raw.githubusercontent.com/HighCapable/maven-repository/main/repository/releases")
    }
}

rootProject.name = "ColorOSTools"
include(":app", ":hidden-api-stub")
