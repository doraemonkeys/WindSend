import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val releaseKeystoreProperties = Properties().apply {
    val propsFile = file("key.properties")
    if (propsFile.isFile) {
        propsFile.inputStream().use { load(it) }
    }
}

fun releaseSigningValue(propKey: String, vararg envKeys: String): String? {
    releaseKeystoreProperties.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    for (envKey in envKeys) {
        System.getenv(envKey)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return null
}

val releaseStoreFilePath = releaseSigningValue("storeFile", "WINDSEND_ANDROID_STORE_FILE", "KEY_PATH")
val releaseStoreFile = releaseStoreFilePath?.let(::file)?.takeIf { it.isFile }
val releaseStorePassword = releaseSigningValue("storePassword", "WINDSEND_ANDROID_STORE_PASSWORD", "KEY_STORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("keyAlias", "WINDSEND_ANDROID_KEY_ALIAS", "ALIAS")
val releaseKeyPassword = releaseSigningValue("keyPassword", "WINDSEND_ANDROID_KEY_PASSWORD", "KEY_PASSWORD")
val hasReleaseSigning = releaseStoreFile != null &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null
// Explicit opt-in for installing R8-minified release builds on local devices/emulators when no
// release keystore is configured; default CI `assembleRelease` remains unsigned if unconfigured.
val signReleaseWithDebug = providers.gradleProperty("windsend.signReleaseWithDebug")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
    .get()

android {
    namespace = "com.doraemon.windsend"
    compileSdk = 36

    defaultConfig {
        // Fresh package ID so native Kotlin builds coexist cleanly alongside Flutter's com.doraemon.wind_send.
        applicationId = "com.doraemon.windsend"
        // API 26 gives native java.time, adaptive icons, and notification channels without desugaring,
        // while still supporting Android 10+ devices. X25519 is handled cross-version in :core:protocol.
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-alpha"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    bundle {
        language {
            // Keep EN + ZH string tables bundled so in-app language switching works offline.
            enableSplit = false
        }
    }

    lint {
        // Keep lint explicit via `./gradlew lint`; Windows cache cleanup can hit transient locks during release packaging.
        checkReleaseBuilds = false
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = when {
                hasReleaseSigning -> signingConfigs.getByName("release")
                signReleaseWithDebug -> signingConfigs.getByName("debug")
                else -> null
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:diagnostics"))
    implementation(project(":core:protocol"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    // Prefer material-icons-core + vector drawables over material-icons-extended to avoid ~11 MB of unused DEX classes.
    implementation(libs.androidx.compose.material.icons.core)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit4)
}
