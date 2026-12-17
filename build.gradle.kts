// Top-level build file.
// Note: AGP 9.4+ provides built-in Kotlin for Android modules — do NOT apply
// `org.jetbrains.kotlin.android` in subprojects. Declaring `kotlin.jvm` and
// `kotlin.compose` here pins Kotlin Gradle Plugin 2.4.21 on the build classpath
// so built-in Kotlin aligns with the Compose compiler, KSP2, Hilt 2.61, and SceneView 4.80.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}
