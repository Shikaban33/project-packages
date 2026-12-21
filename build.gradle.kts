plugins {
    alias(libs.plugins.android.library) apply false
    // AGP 9 compiles Kotlin itself (built-in Kotlin). Declaring a Kotlin plugin here at
    // the catalog's version also moves that built-in Kotlin to it (same setup as the apps).
    alias(libs.plugins.kotlin.compose) apply false
    // Plain Kotlin/JVM packages (release-picker)
    alias(libs.plugins.kotlin.jvm) apply false
}
