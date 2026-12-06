plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.zikai.qinghe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zikai.qinghe"
        minSdk = 29
        targetSdk = 35
        versionCode = 8
        versionName = "0.4.3"
    }

    buildTypes {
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
