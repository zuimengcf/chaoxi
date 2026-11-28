import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    namespace = "com.meng.audio"
    compileSdk = 35
    // 无需 NDK / CMake：native 库以预制 .so 形式放在 src/main/jniLibs/arm64-v8a/
    // （libqnn_direct.so / libaudio_codecs.so / libc++_shared.so），直接打包进 APK。

    defaultConfig {
        applicationId = "com.meng.audio"
        minSdk = 27
        targetSdk = 35
        versionCode = 15
        versionName = "0.6.2"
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
            // QNN 运行库由用户在应用内从外部 ZIP 导入，绝不打入 APK
            excludes += setOf("**/libQnn*.so")
        }
    }

    lint {
        checkReleaseBuilds = false
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            val ks = rootProject.file("keystore.properties")
            if (ks.exists()) {
                val p = Properties().apply { ks.inputStream().use { load(it) } }
                signingConfigs.maybeCreate("debug").apply {
                    storeFile = rootProject.file(p.getProperty("storeFile"))
                    storePassword = p.getProperty("storePassword")
                    keyAlias = p.getProperty("keyAlias")
                    keyPassword = p.getProperty("keyPassword")
                }
            }
        }
        release {
            isMinifyEnabled = false
            val ks = rootProject.file("keystore.properties")
            if (ks.exists()) {
                val p = Properties().apply { ks.inputStream().use { load(it) } }
                signingConfig = signingConfigs.maybeCreate("release").apply {
                    storeFile = rootProject.file(p.getProperty("storeFile"))
                    storePassword = p.getProperty("storePassword")
                    keyAlias = p.getProperty("keyAlias")
                    keyPassword = p.getProperty("keyPassword")
                }
            }
        }
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("com.github.wendykierp:JTransforms:3.1")
}
