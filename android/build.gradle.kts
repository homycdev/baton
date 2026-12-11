// AGP 9 built-in Kotlin: no org.jetbrains.kotlin.android plugin. Declaring the Kotlin compose and
// serialization plugins at 2.4.21 aligns the Kotlin Gradle Plugin AGP brings in.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
