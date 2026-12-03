// Every build is signed with the BekTTY key when scripts/gradle-docker provides it, so a
// debug build and a release build are the same app and replace each other on a device.
val signingDir = providers.environmentVariable("BEKTTY_SIGNING").orNull?.let(::File)

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.bekti.bektty"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.bekti.bektty"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "com.bekti.bektty.FixtureInstrumentation"
        ndk.abiFilters += providers.gradleProperty("abi").orElse("arm64-v8a").get()
    }

    signingConfigs {
        if (signingDir != null) create("bektty") {
            storeFile = signingDir.resolve("signing.p12")
            storeType = "pkcs12"
            storePassword = signingDir.resolve("signing-password").readText().trim()
            keyAlias = "bektty"
            keyPassword = storePassword
        }
    }

    buildTypes {
        signingConfigs.findByName("bektty")?.let { key ->
            getByName("debug").signingConfig = key
            getByName("release").signingConfig = key
        }
    }

    buildFeatures { compose = true }
    // The Eternal Terminal client library, built by native/build-et.
    sourceSets.getByName("main").jniLibs.directories += "../build/native-libs"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":termux"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.connectbot.sshlib)
    implementation(libs.conscrypt.android)
    testImplementation(libs.junit)
}
