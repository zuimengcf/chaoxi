plugins {
    id("com.android.application")
}

android {
    namespace = "com.meng.audio"
    compileSdk = 35
    // 无需 NDK / CMake：native 库以预制 .so 形式放在 src/main/jniLibs/arm64-v8a/
    // （libqnn_direct.so / libaudio_codecs.so / libc++_shared.so），直接打包进 APK。
    // 如需重新编译 native 层，把 jniLibs 目录删除并恢复 externalNativeBuild 配置即可。

    defaultConfig {
        applicationId = "com.meng.audio"
        minSdk = 27
        targetSdk = 35
        versionCode = 14
        versionName = "0.6.1"
        ndk {
            abiFilters += "arm64-v8a"
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // QNN HTP 运行库（libQnnHtp.so / libQnnSystem.so / libQnnHtpV<arch>Stub/Skel.so）
            // 由用户在应用内从外部 ZIP 导入，绝不打入 APK。
            excludes += setOf("**/libQnn*.so")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("com.github.wendykierp:JTransforms:3.1")
}