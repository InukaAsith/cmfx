import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// WhatsApp's bridge (whatsmeow, ios/WABridge) as an AAR: android/wabridge.sh builds it with gomobile in CI (it needs
// the NDK). Without it a stand-in with the same API (src/wastub) builds instead, and WhatsApp says it isn't available.
val waBridge: File = file("libs/wabridge.aar")

android {
    namespace = "tools.fmc.companion"
    compileSdk = 37

    if (!waBridge.exists()) sourceSets["main"].java.directories.add("src/wastub/java")

    defaultConfig {
        // Its own id: installs next to FMC Companion. The Kotlin package stays upstream's, so its fixes merge.
        applicationId = "app.cmfx.android"
        // Android 12: BLUETOOTH_SCAN/CONNECT without the location permission.
        minSdk = 31
        targetSdk = 36
        // CI passes -PversionCode/-PversionName (.github/workflows/build-android.yml): every release counts up
        versionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = findProperty("versionName") as String? ?: "1.0.0"
        // keys built in (CI secrets, as iOS's Info.plist): one typed in the app wins
        fun secret(name: String) = "\"" + ((findProperty(name) as String?) ?: System.getenv(name) ?: "").replace("\"", "") + "\""
        buildConfigField("String", "SPOTIFY_CLIENT_ID", secret("CMFX_SPOTIFY_CLIENT_ID"))
        buildConfigField("String", "GEMINI_KEY", secret("CMFX_GEMINI_KEY"))
        buildConfigField("String", "GOOGLE_CLIENT_ID", secret("CMFX_GOOGLE_ANDROID_CLIENT_ID"))
    }

    // The release key, outside the repo: android/keystore.properties (file, storePassword, keyAlias, keyPassword).
    // Every update must be signed with it; lose it and users reinstall.
    val keys = rootProject.file("keystore.properties").takeIf { it.exists() }
        ?.let { f -> Properties().apply { f.inputStream().use { load(it) } } }
    keys?.let { k ->
        signingConfigs.create("release") {
            storeFile = file(k.getProperty("file"))
            storePassword = k.getProperty("storePassword")
            keyAlias = k.getProperty("keyAlias")
            keyPassword = k.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            // without keystore.properties (CI): the debug key, which CI swaps for the ANDROID_KEYSTORE secret
            signingConfig = signingConfigs.getByName(if (keys != null) "release" else "debug")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // per-app language in system settings, from the values-* folders
    androidResources {
        generateLocaleConfig = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions.unitTests.all {
        // The protocol vectors are shared with iOS, read in place: a changed vector fails both apps.
        it.systemProperty("vectors", projectDir.resolve("src/test/vectors").path)
    }
}


dependencies {
    if (waBridge.exists()) implementation(files(waBridge))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.coroutines.android)
    implementation(libs.markdown.m3)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    // android.jar's org.json is stubs on the JVM
    testImplementation(libs.json)
}
