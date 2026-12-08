plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
    `maven-publish`
}

group = "ai.kwayri"
version = "0.3.0"

android {
    namespace = "ai.kwayri.stickers"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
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
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    // Zero third-party runtime dependencies: core & Views use Android SDK + Kotlin stdlib only.
    // Compose UI APIs are compileOnly so Compose apps use their own Compose runtime and View-only apps stay dependency-free.
    compileOnly("androidx.compose.runtime:runtime:1.7.8")
    compileOnly("androidx.compose.ui:ui:1.7.8")
    compileOnly("androidx.compose.foundation:foundation:1.7.8")

    testImplementation("androidx.compose.runtime:runtime:1.7.8")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "ai.kwayri"
                artifactId = "stickers"
                version = "0.3.0"

                pom {
                    name.set("Kwayri Stickers SDK for Android")
                    description.set("Zero-dependency Android Kotlin library for Kwayri stickers (Compose & View, LRU cache, offline & revocation support).")
                    url.set("https://stickers.kwayri.ai")
                    licenses {
                        license {
                            name.set("MIT")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                }
            }
        }
        repositories {
            maven {
                name = "localRepo"
                url = uri(rootProject.layout.buildDirectory.dir("maven"))
            }
        }
    }
}
