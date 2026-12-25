plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "top.imsyy.splayernext"
    compileSdk = 35

    defaultConfig {
        applicationId = "top.imsyy.splayernext"
        minSdk = 26
        targetSdk = 35
        versionCode = 15
        versionName = "1.4.1"

        // 与桌面端一致的渲染层入口
        buildConfigField("String", "WEB_ENTRY", "\"https://appassets.androidplatform.net/assets/web/index.html\"")

        // 只打包 arm64-v8a：APK 体积大头是原生解码库，逐架构线性增长；
        // x86 / x86_64 只服务模拟器，armeabi-v7a 的 32 位专属机型在 minSdk 26 之后已很少见。
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // 固定调试签名证书（仓库内 ci/debug-signing.pkcs12，口令为 Android 默认调试口令 android）：
    // 本地与 GitHub Actions 构建共用同一把密钥，APK 才能互相覆盖安装、无需卸载。
    signingConfigs {
        create("fixedDebug") {
            storeFile = rootProject.file("ci/debug-signing.pkcs12")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixedDebug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    androidResources {
        // 渲染层产物以 raw 方式随 assets 打包，不需要压缩
        noCompress += listOf("woff2", "ttf", "otf")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // 播放内核：Media3 + OkHttp 数据源（支持网络音源与自定义请求头）
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 兜底解码：随包裁剪版 FFmpeg（libsplayer_audio.so，见 android/ffmpeg/），替代 ffmpeg-kit
    implementation("androidx.media:media:1.7.0")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
}

