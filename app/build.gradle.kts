import java.util.Properties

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
    lint {
        checkReleaseBuilds = false
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // 有本地 keystore.properties 就顺带签 debug（覆盖安装同一签名）；没有则用默认 debug 签名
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
            // 未配置密钥时退化为 unsigned，CI 里先恢复 keystore 再构建
        }
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("com.github.wendykierp:JTransforms:3.1")
}