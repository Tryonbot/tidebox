plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.tidebox.vm"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tidebox.vm"
        // W^X 验证：Android 10 (API 29) 起对 targetSdk>=29 的 untrusted_app
        // 禁止 execve app_data_file（我们解包 ROM 的 filesDir 即此标签），
        // 报 errno=13。targetSdk<=28 落在 untrusted_app_27 域，
        // 该域保留 app_data_file:file execute_no_trans 权限（Termux 同理）。
        // 仅用于验证 execve 通道是否可通，非最终方案。
        minSdk = 28
        targetSdk = 28
        versionCode = 5
        versionName = "0.5.0-target28-wx"
        ndk { abiFilters += "arm64-v8a" }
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
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // GSI 原生 linker64 是 static-pie ELF，AGP 的 strip 对它可能失败；跳过处理
        jniLibs { keepDebugSymbols += "**/libtide_loader64.so" }
    }
    lint {
        // targetSdk=28 仅用于本地验证 execve 通道（W^X），不走 Google Play 上架。
        // lintVitalRelease 会把 ExpiredTargetSdkVersion 报成致命错误，此处跳过。
        checkReleaseBuilds = false
        abortOnError = false
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
}
