plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// PhoneCast for Meta Quest (Horizon OS): a client of the phone, like the Mac and Windows apps.
// No Google Play services (Horizon OS has none) and no other libraries.
android {
    namespace = "de.finn.phonecast.quest"
    compileSdk = 35
    defaultConfig {
        applicationId = "de.finn.phonecast.quest"
        minSdk = 29
        targetSdk = 34
        versionCode = 64   // kept equal to the phone app's, so in-app updates install
        versionName = "0.15.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
