pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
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

// The Flutter UI (apps/flutter/nova_module), included by source (add-to-app). Run
// `flutter pub get` in apps/flutter/nova_module first: it generates .android/.
apply(from = File(settingsDir.parentFile, "flutter/nova_module/.android/include_flutter.groovy"))
