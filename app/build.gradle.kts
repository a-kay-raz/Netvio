plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.netvio"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.netvio"
        minSdk = 26
        targetSdk = 35
        versionCode = 29
        versionName = "1.9.11"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // English-only app: drop library locale resources.
    androidResources {
        localeFilters += "en"
    }

    // Separate APK per ABI (arm64-v8a + armeabi-v7a), no universal APK.
    // CI matrix jobs pass -PnetvioAbi=<abi> to build one ABI per runner;
    // without the property both ABIs build as before.
    val netvioAbi = (project.findProperty("netvioAbi") as String?)?.takeIf { it.isNotBlank() }
    require(netvioAbi == null || netvioAbi in listOf("arm64-v8a", "armeabi-v7a")) {
        "netvioAbi must be arm64-v8a or armeabi-v7a, was: $netvioAbi"
    }
    splits {
        abi {
            isEnable = true
            reset()
            if (netvioAbi != null) include(netvioAbi) else include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    // Release signing: when KEYSTORE_FILE is set (GitHub Actions secrets),
    // sign with the release key; otherwise fall back to the debug key so
    // local/unsigned builds keep working.
    val releaseKeystoreFile = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
        if (releaseKeystoreFile != null) {
            create("release") {
                storeFile = file(releaseKeystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (releaseKeystoreFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
        freeCompilerArgs = listOf("-Xskip-metadata-version-check", "-nowarn")
    }

    buildFeatures {
        compose = true
    }

    // Open-core overlay: official builds merge the 5 Vault-linked launcher aliases & vector
    // backgrounds from src/official/. Public mirrors strip src/official/ so forks compile cleanly
    // with only the 3 free icons (`Obsidian`, `Arctic Slate`, `Midnight Sapphire`).
    if (file("src/official").exists()) {
        sourceSets {
            getByName("debug") {
                manifest.srcFile("src/official/AndroidManifest.xml")
                res.srcDir("src/official/res")
            }
            getByName("release") {
                manifest.srcFile("src/official/AndroidManifest.xml")
                res.srcDir("src/official/res")
            }
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.sqliteMode", "NATIVE")
            it.maxHeapSize = "2048m"
            it.forkEvery = 4
            it.jvmArgs(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED"
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(project(":core"))
    // P2P torrent engine: core compiles against it compileOnly,
    // so the app must package the AAR itself.
    implementation(files(rootProject.file("core/libs/lib-nuvio-engine-android-0.1.6.aar")))
    implementation(files(rootProject.file("core/libs/cloudstream-runtime-api-4.8.0-3496e5f.aar")))

    // AndroidX & Lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    // MainActivity is an AppCompatActivity so CS3 plugin
    // settings dialog fragments have a FragmentManager host.
    implementation("androidx.appcompat:appcompat:1.7.0")
    // Theme.Netvio parent is Theme.Material3: plugin settings
    // dialogs build Material widgets needing Material attrs.
    implementation("com.google.android.material:material:1.12.0")

    // Jetpack Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    compileOnly(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.haze)

    // CS3 plugin settings are Compose screens compiled against a
    // newer Material3 than the app compiles with: IStreamFlare
    // calls darkColorScheme-_VG5OTI$default (material3 1.4.0
    // signature), absent from the BOM 2024.11 material3 1.3.1,
    // so its settings dialog died with NoSuchMethodError on open.
    // Align the runtime Compose stack with the StremBox host
    // (BOM 2026.06.01: ui/foundation/animation/runtime 1.11.4,
    // material3 1.4.0). runtimeOnly keeps app compilation on the
    // proven BOM; conflict resolution puts the newer stack in
    // the APK, and Compose libraries are binary compatible for
    // code compiled against older versions.
    runtimeOnly(platform("androidx.compose:compose-bom:2026.06.01"))
    runtimeOnly("androidx.compose.runtime:runtime:1.11.4")
    runtimeOnly("androidx.compose.runtime:runtime-saveable:1.11.4")
    runtimeOnly("androidx.compose.ui:ui:1.11.4")
    runtimeOnly("androidx.compose.ui:ui-graphics:1.11.4")
    runtimeOnly("androidx.compose.ui:ui-text:1.11.4")
    runtimeOnly("androidx.compose.foundation:foundation:1.11.4")
    runtimeOnly("androidx.compose.foundation:foundation-layout:1.11.4")
    runtimeOnly("androidx.compose.animation:animation:1.11.4")
    runtimeOnly("androidx.compose.animation:animation-core:1.11.4")
    runtimeOnly("androidx.compose.material3:material3:1.4.0")
    // Compose 1.11 runtime classes are built with Kotlin 2.3;
    // ship its stdlib so no 2.3-only stdlib call can miss.
    runtimeOnly("org.jetbrains.kotlin:kotlin-stdlib:2.3.0")

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Coroutines & Serialization
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Coil 3
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // mpvEx libmpv engine (io.github.marlboro-advance:mpv-android)
    implementation(libs.mpv.android)

    // Media3 (trailer/ambient/download)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.datasource)
    implementation(libs.media3.database)
    implementation(libs.androidx.media)

    // Room Database
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // DataStore Preferences (1.1.7 fixes 1.1.1 OkioStorage ENOENT crash, switches back to FileStorage & includes ProGuard rules)
    implementation("androidx.datastore:datastore-preferences:1.1.7")

    // Palette
    implementation("androidx.palette:palette-ktx:1.0.0")

    // Android YouTube Player
    implementation(libs.youtube.player)

    // Google Identity & Credentials
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)
    implementation(libs.google.id)
    implementation("com.google.android.gms:play-services-auth:20.7.0")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

tasks.matching { it.name.contains("AarMetadata") }.configureEach {
    enabled = false
}
