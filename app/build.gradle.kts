import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun sanitizeAppName(raw: String?): String {
    val cleaned = (raw ?: "")
        .replace(Regex("[\\p{Cntrl}]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
    return cleaned.ifEmpty { "SlimApp" }
}

fun normalizeAbiMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "both" -> "both"
    "armeabi-v7a" -> "armeabi-v7a"
    else -> "arm64-v8a"
}

val appIdOverride = (findProperty("APP_ID") as String?)?.takeIf { it.isNotBlank() } ?: "com.example.slimapp"
val appNameOverride = sanitizeAppName(findProperty("APP_NAME") as String?)
val abiMode = normalizeAbiMode(findProperty("ABI_MODE") as String?)

val keystoreFile = file("${rootDir}/release-keystore.jks")
val keystorePropsFile = file("${rootDir}/keystore.properties")
val hasKeystoreFile = keystoreFile.exists()
val hasKeystoreProps = keystorePropsFile.exists()
val hasReleaseKey = hasKeystoreFile && hasKeystoreProps
val keystoreProps = Properties().apply {
    if (hasKeystoreProps) {
        load(keystorePropsFile.inputStream())
    }
}

android {
    namespace = appIdOverride
    compileSdk = 35

    defaultConfig {
        applicationId = appIdOverride
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        resValue("string", "app_name", appNameOverride)
    }

    val rootDebugKeystore = file("${rootDir}/debug.keystore")
    val hasRootDebugKeystore = rootDebugKeystore.exists()

    signingConfigs {
        if (hasRootDebugKeystore) {
            create("debugConfig") {
                storeFile = rootDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("releaseConfig") {
            if (hasReleaseKey) {
                storeFile = keystoreFile
                storePassword = keystoreProps.getProperty("storePassword", "")
                keyAlias = keystoreProps.getProperty("keyAlias", "")
                keyPassword = keystoreProps.getProperty("keyPassword", "")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("releaseConfig")
            } else {
                val reason = when {
                    !hasKeystoreFile && !hasKeystoreProps -> "未检测到 release-keystore.jks 与 keystore.properties"
                    !hasKeystoreFile -> "未检测到 release-keystore.jks"
                    else -> "未检测到 keystore.properties"
                }
                val fallbackDebug = if (hasRootDebugKeystore) {
                    signingConfigs.getByName("debugConfig")
                } else {
                    signingConfigs.findByName("debug") ?: signingConfigs.maybeCreate("debug")
                }
                if (fallbackDebug.storeFile == null) {
                    logger.warn("[SlimApp] $reason，且当前 debug signingConfig 未配置 storeFile，release 签名回退可能不完整。")
                } else {
                    logger.warn("[SlimApp] $reason，release 构建将回退使用 debug 签名（非正式发布签名，发布前请配置正式签名）。")
                }
                fallbackDebug
            }
        }
        debug {
            if (hasRootDebugKeystore) {
                signingConfig = signingConfigs.getByName("debugConfig")
            }
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    val hasExplicitAbiMode = !(findProperty("ABI_MODE") as String?).isNullOrBlank()
    splits {
        abi {
            isEnable = hasExplicitAbiMode
            reset()
            when (abiMode) {
                "both" -> include("arm64-v8a", "armeabi-v7a")
                "armeabi-v7a" -> include("armeabi-v7a")
                else -> include("arm64-v8a")
            }
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = false
        buildConfig = false
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.version",
                "META-INF/proguard/*",
                "DebugProbesKt.bin"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val media3Version = "1.5.0"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
