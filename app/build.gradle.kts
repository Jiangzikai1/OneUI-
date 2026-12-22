plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * 固定签名。
 *
 * 默认 debug 签名会去 $HOME/.android/debug.keystore 取证书，找不到就自己生成一张 ——
 * CI 上正是踩了这个坑：容器里没有这张证书，于是每个版本指纹都不一样，
 * 用户覆盖安装会因为「签名冲突」失败，只能卸载重装（WiFi 账号全丢）。
 *
 * 所以把证书文件本身放进仓库，构建时显式指定。本地和 CI 从此是同一张证书：
 * SHA-256 = 0D:E7:87:FE:CF:16:85:8D:9B:C6:5E:64:35:0E:BF:4F:8B:6F:0F:C7:2C:D6:F7:4E:30:53:44:DD:4E:14:F0:6C
 * （这是 Android 通用的调试证书，口令 android / androiddebugkey，不适合上架商店）
 */
val keystoreFile = rootProject.file("keystore/debug.keystore")

android {
    namespace = "com.zikai.qinghe"
    compileSdk = 35

    signingConfigs {
        create("stable") {
            storeFile = keystoreFile
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    defaultConfig {
        applicationId = "com.zikai.qinghe"
        minSdk = 29
        targetSdk = 35
        versionCode = 38
        versionName = "0.8.16"
    }

    buildTypes {
        // 只改了签名，代码与体积不变；目的是让本地和 CI 签出同一张证书
        debug {
            signingConfig = signingConfigs.getByName("stable")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // LSPosed / Vector 的 API 只在编译期可见，运行期由框架注入，不打包进 APK
    compileOnly(project(":xposed-stub"))
}
