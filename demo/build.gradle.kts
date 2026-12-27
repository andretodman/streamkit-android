plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pubfuse.streamkit.demo"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.pubfuse.streamkit.demo"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }
    // Pubfuse signs its own download with these. Without them a release build is signed with your debug key.
    val keystore = providers.environmentVariable("DEMO_KEYSTORE").orNull
    if (keystore != null) signingConfigs.create("pubfuse") {
        storeFile = file(keystore)
        storePassword = System.getenv("DEMO_KEYSTORE_PASSWORD")
        keyAlias = "streamkit-demo"
        keyPassword = System.getenv("DEMO_KEYSTORE_PASSWORD")
    }
    buildTypes.getByName("release") { signingConfig = signingConfigs.findByName("pubfuse") ?: signingConfigs.getByName("debug") }
    buildFeatures { compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs.excludes += "lib/x86/**" }
}

dependencies {
    // In your own app: implementation("com.github.andretodman:streamkit-android:1.0.1")
    implementation(project(":streamkit"))
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    testImplementation("junit:junit:4.13.2")
}
