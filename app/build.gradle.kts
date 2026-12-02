// MW Drive: drive-reactive music player for phone + Android Auto. Kotlin is built into AGP 9.
plugins {
    id("com.android.application")
    kotlin("plugin.compose")
}

android {
    packaging { resources { excludes += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/versions/9/OSGI-INF/MANIFEST.MF") } }
    namespace = "ture.mwdrive"
    compileSdk = 37

    defaultConfig {
        applicationId = "ture.mwdrive"
        minSdk = 29
        targetSdk = 36
        versionCode = 3
        versionName = "0.3"
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {

    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.car.app:app:1.7.0")
    // on-phone adb client (Wireless debugging pairing) for the no-PC one-time setup
    implementation("com.flyfishxu:kadb:2.1.5")

    testImplementation(kotlin("test-junit"))
}
