plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Optional release signing: set these environment variables to sign a release build.
// Without them, `assembleDebug` still gives you an installable APK (signed with the debug key).
val keystorePath: String? = System.getenv("KEYSTORE_PATH")

android {
    namespace = "com.troysfilerenamer.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.troykavanagh.filerenamer"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "1.1.0"
    }

    signingConfigs {
        // One fixed key for every build, so a new build always installs over the previous one.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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
        compose = true
    }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/**", "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST",
                "META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/LICENSE*", "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
            )
        }
    }
}

configurations.all {
    // The old Guava pulled in by the NAS library already contains this class.
    exclude(group = "com.google.guava", module = "listenablefuture")
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Network (SMB) access to a NAS, and encrypted storage for the saved NAS password.
    implementation("com.hierynomus:smbj:0.11.5")
    implementation("com.rapid7.client:dcerpc:0.12.0")  // lists the NAS's shared drives
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}
