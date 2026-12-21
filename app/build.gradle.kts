// Every build is signed with the BekTTY key when scripts/gradle-docker provides it, so a
// debug build and a release build are the same app and replace each other on a device.
val signingDir = providers.environmentVariable("BEKTTY_SIGNING").orNull?.let(::File)

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.bekti.bektty"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.android.buildTools.get()

    defaultConfig {
        applicationId = "com.bekti.bektty"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 38
        versionName = "0.31.1"
        ndk.abiFilters += providers.gradleProperty("abi").orElse("arm64-v8a").get()
    }

    signingConfigs {
        if (signingDir != null) {
            create("bektty") {
                storeFile = signingDir.resolve("signing.p12")
                storeType = "pkcs12"
                storePassword = signingDir.resolve("signing-password").readText().trim()
                keyAlias = "bektty"
                keyPassword = storePassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        signingConfigs.findByName("bektty")?.let { key ->
            getByName("debug").signingConfig = key
            getByName("release").signingConfig = key
        }
    }

    buildFeatures { compose = true }
    // Library files nothing reads at run time: Kotlin's reflection data, the coroutines debug agent's
    // probes and protobuf's schema sources.
    packaging.resources.excludes +=
        listOf("**/*.kotlin_builtins", "DebugProbesKt.bin", "google/protobuf/*.proto")
    // The Eternal Terminal, Tailscale, and Ghostty libraries, built by the scripts in native/.
    sourceSets.getByName("main").jniLibs.directories += "../build/native-libs"
    // Unit tests run the Ghostty library built for the build machine by native/build-ghostty host.
    val hostLibraries = rootDir.resolve("build/native/host")
    testOptions.unitTests.all {
        it.inputs.dir(hostLibraries)
        it.systemProperty("java.library.path", hostLibraries.path)
        it.jvmArgs("--enable-native-access=ALL-UNNAMED")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.material3.adaptive.navigation3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.datastore)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.connectbot.sshlib)
    implementation(libs.ktor.io)
    implementation(libs.ktor.websockets)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
