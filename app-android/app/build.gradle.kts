plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.uma.offline"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.uma.offline"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // 固定签名：保证覆盖安装不丢数据
    signingConfigs {
        create("stable") {
            storeFile = file("../../uma.keystore")
            storePassword = "umaoffline"
            keyAlias = "uma"
            keyPassword = "umaoffline"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("stable")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // 不让 aapt 压缩 .so，避免 Unity 加载失败
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }

    // assets 里可能有大文件，关闭压缩
    androidResources {
        noCompress += listOf("unity3d", "bundle", "assets", "resS", "dat",
                             "globalgamemanagers", "globalgamemanagers.assets")
        // level*/sharedassets* 走默认（体积小，压缩收益低但兼容性更好）
    }
}

dependencies {
    // Unity 官方 Java 封装（从 classes.dex 转出，含 com.unity3d.player.*）
    implementation(files("libs/unity-classes.jar"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
