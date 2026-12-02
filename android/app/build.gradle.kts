plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.manlu.reader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.manlu.reader"
        minSdk = 26
        targetSdk = 34
        versionCode = 42
        versionName = "0.29.1"
        // ORT 的 .so 体积较大，只打包真机 ABI，避免试做版 APK 膨胀到 70MB+
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
        viewBinding = true
    }
    packaging {
        resources.excludes += "META-INF/INDEX.LIST"
        resources.excludes += "META-INF/DEPENDENCIES"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.documentfile:documentfile:1.0.1")

    // 格式支持
    implementation("net.lingala.zip4j:zip4j:2.11.5")          // zip/cbz，含加密 zip、中文密码
    implementation("com.github.junrar:junrar:7.5.5")          // rar/cbr（RAR4）
    implementation("org.apache.commons:commons-compress:1.26.2") // 7z
    implementation("org.tukaani:xz:1.9")

    // 网络与服务器
    implementation("com.squareup.okhttp3:okhttp:4.12.0")      // WebDAV / OPDS
    implementation("org.codelibs:jcifs:2.1.38")               // SMB
    implementation("org.nanohttpd:nanohttpd:2.3.1")           // WiFi 传书
    implementation("commons-io:commons-io:2.15.1")

    // 端上 waifu2x CNN 推理（模型随 assets 打包，纯离线）
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
}
