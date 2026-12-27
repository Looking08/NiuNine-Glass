plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.niunine.theme"
    /*
     * compileSdk / targetSdk = 36。
     *
     * 这不是「顺手升级」，是流体云能不能用的**硬性前提**：真机对比下来
     * 「targetSdk >= 36」和「manifest 声明 POST_PROMOTED_NOTIFICATIONS」两个条件缺一不可，
     * 只满足后者时 `canPostPromotedNotifications()` 仍然返回 false，通知就永远进不了流体云。
     */
    compileSdk = 36
    buildToolsVersion = "34.0.0"

    defaultConfig {
        applicationId = "com.niunine.theme"
        minSdk = 29
        targetSdk = 36
        versionCode = 36
        versionName = "2.21.9"
    }

    /*
     * 签名信息只从环境变量读取，仓库不放 keystore 与口令。
     *
     * 本地打签名包的姿势：
     *   export NIU_KEYSTORE=/abs/path/to/your.jks
     *   export NIU_STORE_PASS=...
     *   export NIU_KEY_ALIAS=...
     *   export NIU_KEY_PASS=...
     * 不设置时 release 产出未签名 APK（除签名外内容一致）。
     */
    val niuStore = System.getenv("NIU_KEYSTORE")
    signingConfigs {
        if (!niuStore.isNullOrBlank()) {
            create("niu") {
                storeFile = file(niuStore)
                storePassword = System.getenv("NIU_STORE_PASS") ?: ""
                keyAlias = System.getenv("NIU_KEY_ALIAS") ?: "release"
                keyPassword = System.getenv("NIU_KEY_PASS") ?: ""
            }
        }
    }

    buildTypes {
        release {
            // Xposed 模块绝不混淆：依赖类名/方法名/入口名稳定
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfigs.findByName("niu")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    // Modern Xposed API 102（优先）；运行时由 LSPosed 提供
    compileOnly(files("libs/libxposed-api-102.jar"))
    // 经典 XposedBridge API 82（仅回退入口用）
    compileOnly(files("libs/xposed-api-82.jar"))
}
