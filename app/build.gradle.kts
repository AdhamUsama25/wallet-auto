import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// The release key, see docs/RELEASE.md. The file is never committed. Without it the release APK is unsigned.
val releaseKey = rootProject.file("keystore.properties").takeIf { it.exists() }
    ?.let { file -> Properties().apply { file.reader().use(::load) } }

android {
    namespace = "app.walletauto"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.walletauto"
        minSdk = 26
        // Stay on 36: targeting 37 delays OTP-like SMS by three hours (see SRS, Permissions).
        targetSdk = 36
        versionCode = 2 // one more for every APK that is given out
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseKey != null) create("release") {
            storeFile = file(releaseKey.getProperty("storeFile"))
            keyAlias = releaseKey.getProperty("keyAlias")
            storePassword = releaseKey.getProperty("password")
            keyPassword = storePassword // keytool gives both the same one
        }
    }

    buildTypes {
        release {
            // Code shrinking stays off: see docs/RELEASE.md.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        // The languages offered in Android's settings. The filter drops the many languages of the libraries, which would
        // otherwise count as the app's: a phone set to French, then Arabic, would show English.
        generateLocaleConfig = true
        localeFilters += listOf("en", "ar")
    }

    // The parser tests run on both, because the desktop and Android have different regex engines.
    sourceSets {
        for (name in listOf("test", "androidTest")) {
            getByName(name) {
                kotlin.directories.add("src/sharedTest/java")
                resources.directories.addAll(listOf("src/sharedTest/resources", "src/main/assets"))
            }
        }
        getByName("androidTest").resources.directories.add("schemas") // for the migration test
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)

    implementation(libs.hilt.android)
    implementation(libs.hilt.viewmodel.compose)
    ksp(libs.hilt.compiler)

    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.work.runtime)
    implementation(libs.retrofit)
    implementation(libs.re2j) // for the patterns that users write, see RuleEngine.kt

    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.json) // Android's own org.json is an empty stub in desktop tests

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.test.ext.junit)
    androidTestImplementation(libs.test.runner)
    // Compose pulls in an older Espresso that crashes on API 36.
    androidTestImplementation(libs.espresso.core)
    debugImplementation(libs.compose.ui.test.manifest)
}
