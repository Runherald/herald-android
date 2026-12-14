plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.herald.ui"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":herald-core"))
    api(platform("androidx.compose:compose-bom:2024.09.02"))
    api("androidx.compose.ui:ui")
    // ContentCardFeed takes a PaddingValues, so apps must see compose-foundation.
    api("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Surveys' app rating opens Google Play's in-app review prompt.
    implementation("com.google.android.play:review:2.0.2")

    testImplementation("junit:junit:4.13.2")
}
