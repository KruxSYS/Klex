plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.kruxsys.klex"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        // The installed app's ID, the same as the namespace. Changing it installs a separate app
        // (devices with an older ID need that one uninstalled and a new sign-in).
        applicationId = "com.kruxsys.klex"
        minSdk = 28
        targetSdk = 36
        // TEST ONLY, opt-in: -PklexVersionCode=19 -PklexVersionName=2.8.1-test builds a higher-numbered copy for
        // checking the in-app updater against a local feed. Never publish such a build.
        versionCode = providers.gradleProperty("klexVersionCode").orNull?.toIntOrNull() ?: 18
        versionName = providers.gradleProperty("klexVersionName").orNull
            ?.takeIf { Regex("""[0-9A-Za-z.\-]{1,32}""").matches(it) } ?: "2.8.0"

        // The watch-party server a fresh install starts with (Settings › Watch party can change it):
        // the public Klex server. KRUXSYS_SYNC_URL (in ~/.gradle/gradle.properties or -P) overrides it
        // for a self-hosted build; set it to "none" for a build with no server preset.
        val syncUrl = (providers.gradleProperty("KRUXSYS_SYNC_URL").orNull ?: "wss://klex.kruxsys.com")
            .let { if (it.equals("none", ignoreCase = true)) "" else it }
            .replace("\\", "").replace("\"", "")
        buildConfigField("String", "SYNC_SERVER_URL", "\"$syncUrl\"")

        // The in-app updater's feed (written by service/web/publish-apk.sh). KRUXSYS_UPDATE_URL overrides it, e.g.
        // a local test feed; "none" builds without the updater. Only an overridden feed may use plain http.
        val updateOverride = providers.gradleProperty("KRUXSYS_UPDATE_URL").orNull
        val updateUrl = (updateOverride ?: "https://klex.kruxsys.com/downloads/latest.json")
            .let { if (it.equals("none", ignoreCase = true)) "" else it }
            .replace("\\", "").replace("\"", "")
        buildConfigField("String", "UPDATE_FEED_URL", "\"$updateUrl\"")
        buildConfigField("boolean", "UPDATE_FEED_OVERRIDDEN", (updateOverride != null).toString())
    }

    buildFeatures {
        buildConfig = true
    }

    // Release signing comes from ~/.gradle/gradle.properties (PLEXSYNC_*), never from the repo.
    // Without those properties the release build is simply left unsigned.
    val releaseStoreFile = providers.gradleProperty("PLEXSYNC_STORE_FILE").orNull
    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = providers.gradleProperty("PLEXSYNC_STORE_PASSWORD").get()
                keyAlias = providers.gradleProperty("PLEXSYNC_KEY_ALIAS").get()
                keyPassword = providers.gradleProperty("PLEXSYNC_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        // Opt-in, debug only: -PklexIdSuffix=.shots installs a debug build beside the signed release (a separate
        // app, so the release keeps its sign-in). The screenshot rig (tools/screenshots) uses it; default builds
        // are unchanged.
        debug {
            providers.gradleProperty("klexIdSuffix").orNull
                ?.takeIf { Regex("""\.[a-z][a-z0-9_]*""").matches(it) }
                ?.let { applicationIdSuffix = it }
        }
        release {
            if (releaseStoreFile != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    // Opt-in inputs for JVM tests, empty by default:
    //   -PsyncTestUrl=ws://host:port/ -PsyncTestToken=…   SyncSocketLiveTest against a running server
    //   -PlinkPagePreview=/path/page.html                 LinkPageTest writes the phone page there
    //   -PphoneSignInUrlFile=/path/url [-PphoneSignInDialect=emby]   PhoneSignInLiveTest waits for a curl sign-in
    testOptions {
        // android.util.Log in code under test (SyncSocket) returns 0 instead of throwing.
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            for (name in listOf("syncTestUrl", "syncTestToken", "linkPagePreview", "phoneSignInUrlFile", "phoneSignInDialect")) {
                it.systemProperty(name, providers.gradleProperty(name).orNull.orEmpty())
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation("androidx.activity:activity-ktx:1.8.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    // Installs src/main/baseline-prof.txt on sideloaded installs, so the browse and player code is compiled ahead of time.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.2")

    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.paging:paging-runtime:3.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.2")
    // Downloads (SimpleCache, CacheDataSource, the download index); already pulled in by exoplayer, used directly.
    implementation("androidx.media3:media3-datasource:1.11.2")
    implementation("androidx.media3:media3-database:1.11.2")
    implementation("io.coil-kt:coil:2.7.0")

    implementation("androidx.cardview:cardview:1.0.0")

    // JVM unit tests (app/src/test): pure logic only. android.jar's org.json is a stub, so the real one is added.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
