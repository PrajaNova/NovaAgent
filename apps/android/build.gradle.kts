plugins {
    alias(libs.plugins.android.application) apply false
    // The Flutter module (:flutter) is an Android library.
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
