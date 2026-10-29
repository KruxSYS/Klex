plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.plexsync"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        // The installed app's ID. The Kotlin packages (namespace) stay com.example.plexsync; a different
        // applicationId installs as a separate app, so devices with the old ID need it uninstalled.
        applicationId = "com.kruxsys.klex"
        minSdk = 28
        targetSdk = 36
        versionCode = 2
        versionName = "2.0.0"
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
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation("androidx.activity:activity-ktx:1.8.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.media3:media3-exoplayer:1.9.2")
    implementation("androidx.media3:media3-ui:1.9.2")
    implementation("com.google.zxing:core:3.5.4")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    // Installs src/main/baseline-prof.txt on sideloaded installs, so the browse and player code is compiled ahead of time.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.2")

    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.paging:paging-runtime:3.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("androidx.media3:media3-exoplayer-dash:1.9.2")
    implementation("io.coil-kt:coil:2.7.0")

    implementation("androidx.cardview:cardview:1.0.0")

    // JVM unit tests (app/src/test): pure logic only. android.jar's org.json is a stub, so the real one is added.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}
