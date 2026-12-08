plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val kwayriOriginProp = (project.findProperty("kwayriOrigin") as String?) ?: "https://stickers.kwayri.ai"

android {
    namespace = "ai.kwayri.stickers.sample"
    compileSdk = 36

    defaultConfig {
        applicationId = "ai.kwayri.stickers.sample"
        minSdk = 24
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        buildConfigField("String", "KWAYRI_ORIGIN", "\"$kwayriOriginProp\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":stickers"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.runtime:runtime:1.7.8")
    implementation("androidx.compose.ui:ui:1.7.8")
    implementation("androidx.compose.foundation:foundation:1.7.8")
}
