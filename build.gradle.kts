plugins {
    alias(libs.plugins.android.application) apply false
    // AGP 9 compiles Kotlin itself. Listed only to pin its Kotlin to the Compose plugin's version.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}
