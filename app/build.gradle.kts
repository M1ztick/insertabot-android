import java.io.FileInputStream
import java.util.Properties

// Release signing comes from key.properties, which is gitignored and never
// committed. Absent it, assembleRelease still builds but stays unsigned —
// deliberately, so CI and fresh clones do not fail on a missing key.
val keystorePropertiesFile = rootProject.file("key.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) FileInputStream(keystorePropertiesFile).use { load(it) }
}
val hasReleaseSigning = keystorePropertiesFile.exists()
if (hasReleaseSigning) {
    // A half-filled key.properties otherwise surfaces as a null path deep in
    // the signing config. Name the missing entries instead.
    val missing = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        .filter { keystoreProperties.getProperty(it).isNullOrBlank() }
    if (missing.isNotEmpty()) {
        throw GradleException(
            "key.properties is missing ${missing.joinToString()}. " +
                "Fill them in, or remove the file to build an unsigned release.",
        )
    }
}

plugins {
    alias(libs.plugins.android.application)
    // kotlin-android is auto-applied by AGP 9.x — declaring it explicitly
    // causes "Cannot add extension with name 'kotlin'".
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "org.mistykmedia.insertabot"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.mistykmedia.insertabot"
        minSdk = 26
        targetSdk = 37
        // Every build handed to a tester needs a higher versionCode, or it
        // will not install over the one already on their device.
        versionCode = 6
        versionName = "0.5.1"

        // Where a fresh install connects. Changeable under Settings > Server;
        // most people never need to touch it.
        buildConfigField("String", "DEFAULT_WORKER_URL", "\"https://cfworker.insertabot.io\"")
    }

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("release") {
            // Testers carry a live Cloudflare Access service token in DataStore.
            // A debuggable build hands that token to anyone with USB access via
            // run-as, so distribution builds must be release-signed.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true; buildConfig = true }

    // The parsers under test are pure Kotlin over Compose value types, so they
    // run on the JVM without Robolectric. Default returns keep an incidental
    // android.* call from failing a test with "not mocked" instead of a result.
    testOptions { unitTests { isReturnDefaultValues = true } }

    // AGP otherwise writes a dependency report into the APK signing block,
    // encrypted so only Google Play can read it. F-Droid rejects APKs that
    // carry it, and it serves no purpose outside the Play Store.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            excludes.add("/META-INF/AL2.0")
            excludes.add("/META-INF/LGPL2.1")
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.coil.compose)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
