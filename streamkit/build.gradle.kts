plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

group = "com.github.andretodman"
version = "1.0.1"

android {
    namespace = "com.pubfuse.streamkit"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    publishing { singleVariant("release") { withSourcesJar() } }
}

dependencies {
    // Both are part of the public API: StateFlow, and WebRTC's VideoTrack and SurfaceViewRenderer.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    api("io.github.webrtc-sdk:android-prefixed:137.7151.05")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "streamkit-android"
            afterEvaluate { from(components["release"]) }
            // Keep this block: without a contact here, JitPack fills in the GitHub owner's own email.
            pom {
                name.set("Pubfuse Stream Kit for Android")
                description.set("Live video, audio and data for Android apps")
                url.set("https://streamkit.pubfuse.com")
                licenses { license { name.set("MIT License"); url.set("https://opensource.org/license/mit") } }
                developers { developer { id.set("pubfuse"); name.set("Pubfuse"); email.set("support@pubfuse.com") } }
                scm { url.set("https://github.com/andretodman/streamkit-android") }
            }
        }
    }
}
