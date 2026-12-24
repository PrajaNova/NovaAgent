pluginManagement {
    // The Flutter SDK path comes from the git-ignored local.properties (`flutter.sdk=`); `flutter build` writes it.
    val flutterSdkPath =
        run {
            val properties = java.util.Properties()
            file("local.properties").inputStream().use { properties.load(it) }
            val flutterSdkPath = properties.getProperty("flutter.sdk")
            require(flutterSdkPath != null) { "flutter.sdk not set in local.properties" }
            flutterSdkPath
        }

    includeBuild("$flutterSdkPath/packages/flutter_tools/gradle")

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

// The Android and Kotlin plugin versions live here, not in gradle/libs.versions.toml: the Flutter Gradle plugin
// needs them on the settings classpath. Kotlin is AGP's built-in Kotlin (android.builtInKotlin=true).
plugins {
    id("dev.flutter.flutter-plugin-loader") version "1.0.0"
    id("com.android.application") version "9.5.3" apply false
    // On the classpath only (not applied): it keeps the settings classpath on Kotlin 2.5.0 instead of Gradle's embedded one.
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
}

dependencyResolutionManagement {
    // PREFER_SETTINGS, not FAIL_ON_PROJECT_REPOS: the Flutter Gradle plugin adds its engine repo to
    // each project; with PREFER_SETTINGS those are ignored and the repos below are used instead.
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        // Flutter engine artifacts (io.flutter:flutter_embedding_*, arm64_v8a_*).
        maven("https://storage.googleapis.com/download.flutter.io")
    }
}

rootProject.name = "NovaAgent"
include(":app")
