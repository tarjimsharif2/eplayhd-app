plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

android {
    namespace = "net.eplayhd.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "net.eplayhd.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 219
        versionName = "1.2.19"
        // Only the languages/resources the app actually ships.
        resourceConfigurations.add("en")
    }

    // Small APK is a requirement: R8 + resource shrinking on EVERY
    // build type, including debug (the installable build). Unused
    // code/resources from AndroidX/Firebase are stripped.
    // STABLE SIGNING (stability, not secrecy — see the header of
    // this patch file). Every CI build used to sign with a fresh
    // random debug keystore, so updates refused to install over the
    // old app. This dedicated keystore is uploaded ONCE to the repo
    // (app/eplayhd-signing.keystore) and every build signs with it.
    // The passwords below are public by design; the trust anchor is
    // the panel-controlled apk_url, never this key. Inert until the
    // keystore file exists in the repo.
    if (project.file("eplayhd-signing.keystore").exists()) {
        signingConfigs {
            create("stable") {
                storeFile = project.file("eplayhd-signing.keystore")
                storePassword = "f3660482c660254c17b1100a855fb9fb9576d24aac296ee6"
                keyAlias = "eplayhd"
                keyPassword = "f3660482c660254c17b1100a855fb9fb9576d24aac296ee6"
            }
        }
    }

    buildTypes {
        debug {
            // Stable signing once the dedicated keystore is in the
            // repo; otherwise the default debug signing applies.
            if (project.file("eplayhd-signing.keystore").exists()) {
                signingConfig = signingConfigs.getByName("stable")
            }
            // Not debuggable: behaves like a release build for sideloading.
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    // Minimal set on purpose: every extra library costs APK size.
    // No constraintlayout (unused), no firebase-analytics (unused).
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    // Native home feed lists + banner carousel (Phase 1): the only new
    // dependency. RecyclerView is the standard AndroidX list/carousel
    // widget; writing the grid/carousel by hand would be larger and
    // buggier than this small, R8-shrunk library.
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("com.google.android.material:material:1.12.0")
    // Native Network Stream player (ExoPlayer / Media3) with HLS, DASH and ClearKey DRM.
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation(platform("com.google.firebase:firebase-bom:32.8.1"))
    implementation("com.google.firebase:firebase-messaging-ktx")
}
