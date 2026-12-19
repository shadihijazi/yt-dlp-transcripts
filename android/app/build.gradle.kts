plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

android {
    namespace = "io.github.shadihijazi.transcripts"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.shadihijazi.transcripts"
        minSdk = 26
        targetSdk = 36
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0) + 1
        versionName = "1.1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    signingConfigs {
        // Sideload key kept in the repo so every build (local or CI) can update the installed app.
        // Set SIGNING_KEYSTORE / SIGNING_PASSWORD / SIGNING_ALIAS in CI secrets to use a private key instead.
        create("sideload") {
            fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
            storeFile = file(env("SIGNING_KEYSTORE") ?: "../sideload.keystore")
            storePassword = env("SIGNING_PASSWORD") ?: "android"
            keyAlias = env("SIGNING_ALIAS") ?: "transcripts"
            keyPassword = env("SIGNING_PASSWORD") ?: "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sideload")
        }
        debug {
            signingConfig = signingConfigs.getByName("sideload")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

chaquopy {
    defaultConfig {
        version = "3.13"
        pip {
            install("yt-dlp")
            install("youtube-transcript-api")
            install("requests")
            install("click")
            // Offline build: -PpyWheels=/path/to/wheels uses only pre-downloaded wheels.
            providers.gradleProperty("pyWheels").orNull?.let { options("--no-index", "--find-links", it) }
        }
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2026.05.00")
    implementation(bom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.core:core-ktx:1.18.0")
    testImplementation("junit:junit:4.13.2")
}
