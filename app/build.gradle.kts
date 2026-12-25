import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
    id("com.google.gms.google-services")
}

val keystorePropertiesFile = rootProject.file("../../credential/keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}
val targetAbisProp = project.findProperty("targetAbis")
    ?.toString()
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    .orEmpty()
val buildAbiSplits = targetAbisProp.isEmpty() && (
    gradle.startParameter.taskNames.any {
        it.contains("Release", ignoreCase = true) && !it.contains("bundle", ignoreCase = true)
    } || project.findProperty("enableAbiSplits")?.toString()?.toBoolean() == true
)
val buildArmV7Only = project.findProperty("includeArmV7")?.toString()?.toBoolean() == true
val localPropsFile = rootProject.file("local.properties")
val localProps = Properties().apply {
    if (localPropsFile.exists()) {
        localPropsFile.inputStream().use { load(it) }
    }
}
val contactUsEndpoint = (
    project.findProperty("CONTACT_US_ENDPOINT_URL")?.toString()
        ?: localProps.getProperty("CONTACT_US_ENDPOINT_URL")
        ?: ""
    ).trim().replace("\\", "\\\\").replace("\"", "\\\"")
val contactUsToken = (
    project.findProperty("CONTACT_US_APP_TOKEN")?.toString()
        ?: localProps.getProperty("CONTACT_US_APP_TOKEN")
        ?: ""
    ).trim().replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "com.videodownloader.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.videodownloader.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.1"

        buildConfigField("String", "CONTACT_US_ENDPOINT_URL", "\"$contactUsEndpoint\"")
        buildConfigField("String", "CONTACT_US_APP_TOKEN", "\"$contactUsToken\"")

        if (targetAbisProp.isNotEmpty()) {
            ndk { abiFilters += targetAbisProp }
        } else if (!buildAbiSplits) {
            // Ship arm64-v8a (full binary suite for real devices) and x86_64 (native yt-dlp/ffmpeg on emulators).
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        create("release") {
            val sf = keystoreProperties.getProperty("storeFile")
            if (!sf.isNullOrBlank()) {
                val ksFile = rootProject.file("../../credential/$sf")
                if (ksFile.exists()) {
                    storeFile = ksFile
                    storePassword = keystoreProperties.getProperty("storePassword")
                    keyAlias = keystoreProperties.getProperty("keyAlias")
                    keyPassword = keystoreProperties.getProperty("keyPassword")
                    enableV1Signing = true
                    enableV2Signing = true
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.takeIf { it.storeFile != null }?.let {
                signingConfig = it
            }
        }
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
        }
    }

    if (buildAbiSplits) {
        splits {
            abi {
                isEnable = true
                reset()
                if (buildArmV7Only) {
                    include("armeabi-v7a")
                } else {
                    include("arm64-v8a", "x86_64")
                }
                isUniversalApk = false
            }
        }
    }

    compileOptions {
        // Required by NewPipe Extractor for java.time APIs on pre-API-33 devices
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}"
                    excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF" }
        // N_m3u8DL-RE ships as a native executable placed under jniLibs so the APK
        // installer extracts it with the exec bit set. See data/engine/N_m3u8dlEngine.kt.
        jniLibs {
            useLegacyPackaging = true
            if (buildArmV7Only || (targetAbisProp.isNotEmpty() && !targetAbisProp.contains("arm64-v8a"))) {
                excludes += "**/libnm3u8dlre.so"
            }
        }
    }
}

dependencies {
    // --- Compose ---
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.google.android.material:material:1.12.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.activity:activity-compose:1.9.1")
    implementation("androidx.navigation:navigation-compose:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    // In-app browser sniffer: document-start JS injection + WebMessageListener (all frames).
    implementation("androidx.webkit:webkit:1.11.0")

    // --- Coroutines ---
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // --- Persistence ---
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // --- Background work ---
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // --- Download engines ---
    // yt-dlp wrapper: bundles yt-dlp + a Python runtime, no separate Python setup needed. GPL-3.0.
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    // FFmpeg + ffprobe runtime for yt-dlp SponsorBlock segment cuts and chapter embedding (§4.11).
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    // FFmpeg and N_m3u8DL-RE are vendored as standalone binaries under
    // app/src/main/jniLibs/<abi>/ and invoked via ProcessBuilder.
    // Both share the same FFmpeg binary (N_m3u8DL-RE uses --ffmpeg-binary-path).

    // --- Serialization (header sets, format lists) ---
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    // --- Image loading (thumbnails in Download Manager) ---
    implementation("io.coil-kt:coil-compose:2.6.0")

    // --- Encrypted header storage ---
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    // --- Core library desugaring (needed for NewPipe Extractor's java.time on pre-33) ---
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.0.4")

    // --- NewPipe Extractor: pure-Java video info extraction (fallback when yt-dlp fails) ---
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.0")
    // OkHttp for NewPipe's Downloader implementation
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // --- Firebase Analytics (BoM 33.7.0 is the max version compatible with Kotlin 1.9.24 / compileSdk 34) ---
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-analytics")
}
