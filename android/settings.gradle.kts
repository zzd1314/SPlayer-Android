pluginManagement {
    repositories {
        // 国内镜像优先，解析不到再回落到官方仓库；
        // 设置环境变量 SPLAYER_OFFICIAL_REPOS=1 时跳过阿里云镜像
        // （GitHub Actions 海外运行器访问镜像偶发 502，改用官方仓库更稳）。
        if (System.getenv("SPLAYER_OFFICIAL_REPOS") != "1") {
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/public")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // 仓库内置依赖（ffmpeg-kit 已从 Maven Central / JitPack 下架，仅本地保留）
        maven(url = uri("local-maven"))
        if (System.getenv("SPLAYER_OFFICIAL_REPOS") != "1") {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/public")
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "SPlayer-Next-Android"
include(":app")