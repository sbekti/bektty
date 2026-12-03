plugins {
    id("com.android.application") version "9.1.1"
    id("org.jetbrains.kotlin.android") version "2.4.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20"
}

android {
    namespace = "com.bekti.terminal"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.bekti.terminal"
        minSdk = 31
        targetSdk = 36
        testInstrumentationRunner = "com.bekti.terminal.FixtureInstrumentation"
        versionCode = 4
        versionName = "0.3.1"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            ndk.abiFilters.add(providers.gradleProperty("terminalAbi").orElse("arm64-v8a").get())
        }
        release { ndk.abiFilters.add("arm64-v8a") }
    }

    buildFeatures { compose = true }
    sourceSets["main"].jniLibs.srcDir("../build/native-libs")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("org.connectbot.sshlib:sshlib:0.5.0")
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
