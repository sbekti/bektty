// sshlib, the SSH library, built from its pinned release with sshlib.patch applied. The fetch script next
// to this file unpacks the patched sources into build/sshlib. Its dependencies are those of the release.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.connectbot.sshlib"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.android.buildTools.get()
    defaultConfig.minSdk = libs.versions.android.minSdk.get().toInt()
    // As upstream builds it. Its dependencies' inline functions target Java 17 too.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main") {
        java.directories += "../../build/sshlib/main/java"
        kotlin.directories += "../../build/sshlib/main/kotlin"
        resources.directories += "../../build/sshlib/main/resources"
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.sshlib.protocol)
    implementation(libs.kstatemachine)
    implementation(libs.ktor.network)
    implementation(libs.slf4j.api)
    implementation(libs.tink)
    implementation(libs.kyber)
    implementation(libs.keccak)
    implementation(libs.jbcrypt)
}
