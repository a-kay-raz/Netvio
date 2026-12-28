import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

val localProperties = Properties().apply {
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        localPropertiesFile.inputStream().use { stream ->
            load(stream)
        }
    }
}

android {
    namespace = "com.netvio.core"
    compileSdk = 36

    defaultConfig {
        minSdk = 26

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")

        buildConfigField("String", "SUBDL_API_KEY", "\"${localProperties.getProperty("SUBDL_API_KEY", "")}\"")
        buildConfigField("String", "TRAKT_CLIENT_ID", "\"${localProperties.getProperty("TRAKT_CLIENT_ID", "")}\"")
        buildConfigField("String", "TRAKT_CLIENT_SECRET", "\"${localProperties.getProperty("TRAKT_CLIENT_SECRET", "")}\"")
        buildConfigField("String", "SIMKL_CLIENT_ID", "\"${localProperties.getProperty("SIMKL_CLIENT_ID", "")}\"")
        buildConfigField("String", "TMDB_API_KEY", "\"${localProperties.getProperty("TMDB_API_KEY", "")}\"")
        buildConfigField("String", "FREEKZ_KEY_TOKEN", "\"${localProperties.getProperty("FREEKZ_KEY_TOKEN", "")}\"")
        buildConfigField("String", "SUPABASE_URL", "\"${localProperties.getProperty("SUPABASE_URL", "")}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${localProperties.getProperty("SUPABASE_ANON_KEY", "")}\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${localProperties.getProperty("GOOGLE_WEB_CLIENT_ID", "")}\"")
        buildConfigField("String", "GIFT_RECEIPT_PUBLIC_KEY", "\"${localProperties.getProperty("GIFT_RECEIPT_PUBLIC_KEY", "")}\"")
        buildConfigField("String", "GIFT_WORKER_BASE_URL", "\"${localProperties.getProperty("GIFT_WORKER_BASE_URL", "https://euthopiar-gifts.sehgalvansh716.workers.dev")}\"")
        buildConfigField("String", "STATIC_CATALOG_BASE_URL", "\"${localProperties.getProperty("STATIC_CATALOG_BASE_URL", "https://thearcreactorguy.github.io/Euthopiar-Catalogs")}\"")
        buildConfigField("boolean", "IS_SIDELOAD_BUILD", (localProperties.getProperty("IS_SIDELOAD_BUILD", "true").trim().lowercase() == "true").toString())
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
        freeCompilerArgs = listOf("-Xskip-metadata-version-check")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(2)
        }
    }
}

dependencies {
    // P2P torrent engine (com.nuvio.engine): compileOnly here,
    // packaged by :app; tests need it on the test classpath.
    compileOnly(files("libs/lib-nuvio-engine-android-0.1.6.aar"))
    testImplementation(files("libs/lib-nuvio-engine-android-0.1.6.aar"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.16.1")
    implementation("com.google.android.material:material:1.12.0")
    testImplementation("junit:junit:4.13.2")

    // CS3 (CloudStream) runtime: users add repos/providers
    // themselves, nothing bundled. The runtime AAR is api so it
    // packages into the app APK (a library-local AAR on
    // implementation does not). Plugin dex looks every host
    // library below up by name at runtime; all must be present
    // or install/load fails with NoClassDefFoundError. Versions
    // match the StremBox host unless Netvio already carries a
    // compatible one (jackson 2.16.1, serialization-json via the
    // version catalog, material 1.12.0, okhttp 4.12.0).
    compileOnly(files("libs/cloudstream-runtime-api-4.8.0-3496e5f.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jsoup:jsoup:1.22.1")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
    implementation("com.github.Blatzar:NiceHttp:0.4.18")
    implementation("org.conscrypt:conscrypt-android:2.7.0")
    implementation("me.xdrop:fuzzywuzzy:1.4.0")
    implementation("org.mozilla:rhino:1.8.1")
    implementation("com.uwetrottmann.tmdb2:tmdb-java:2.13.0")
    implementation(kotlin("reflect"))
    implementation("io.ktor:ktor-http:3.5.0")
    implementation("io.ktor:ktor-client-android:3.5.0")
    implementation("dev.whyoleg.cryptography:cryptography-core:0.6.0")
    implementation("dev.whyoleg.cryptography:cryptography-provider-optimal:0.6.0")
    implementation("com.fleeksoft.ksoup:ksoup:0.2.6")
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.26.3")
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    // Plugin UI classes extend Material/AppCompat/Fragment
    // widgets and open Compose dialogs; the host must carry
    // those classes or plugin settings screens fail resolution.
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // Plugin settings toggle handlers reference host classes
    // the dialog itself never inflates (PreferenceManager,
    // WebView helpers, Custom Tabs, CardView/ConstraintLayout
    // in plugin layouts). Missing any one crashes the app on
    // toggle tap with NoClassDefFoundError, so carry the same
    // AndroidX surface the CloudStream host app carries.
    implementation("androidx.preference:preference:1.2.1")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.browser:browser:1.8.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation("androidx.compose.runtime:runtime")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    // Compose Material (M2): plugin Compose settings dialogs
    // build M2 Switch/Button, not only Material3.
    implementation("androidx.compose.material:material")
}
