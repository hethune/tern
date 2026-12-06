plugins { id("com.android.application") }
android {
    namespace = "dev.surgebridge.probe"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig { applicationId = "dev.surgebridge.probe"; minSdk = 29; targetSdk = 35; versionCode = 1; versionName = "1.0" }
    flavorDimensions += "identity"
    productFlavors {
        create("alpha") { dimension = "identity"; applicationIdSuffix = ".alpha" }
        create("beta") { dimension = "identity"; applicationIdSuffix = ".beta" }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
