plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "dev.surgebridge.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "dev.surgebridge.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 6
        versionName = "0.4.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildTypes {
        val universalAbis = listOf("arm64-v8a", "x86_64")
        debug { ndk { abiFilters += universalAbis } }
        release { ndk { abiFilters += universalAbis } }
        create("daily") {
            // In-place upgrades of the existing local install require the same signing key.
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            ndk { abiFilters += "arm64-v8a" }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
androidComponents {
    onVariants(selector().withBuildType("daily")) { variant ->
        // Compression is opt-in for size comparisons. Default to loading directly from the APK.
        variant.packaging.jniLibs.useLegacyPackaging.set(
            providers.gradleProperty("ternCompressNative").map { it.toBooleanStrict() }.orElse(false)
        )
    }
}
dependencies {
    implementation(project(":core"))
    implementation(files("libs/libbox.aar"))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
val verifyNativeCore by tasks.registering {
    doLast {
        check(file("libs/libbox.aar").isFile) {
            "Missing libbox.aar. Run scripts/build-libbox.sh before building the Android app."
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyNativeCore) }
