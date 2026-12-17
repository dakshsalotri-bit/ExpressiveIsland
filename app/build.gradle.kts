plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.expressiveisland"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.expressiveisland"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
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

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // Intentionally empty: the project uses only the Android framework
    // (plain Activity, android.widget.*, framework animations) so Gradle
    // has nothing to download and builds cleanly on a phone.
	    implementation("androidx.appcompat:appcompat:1.7.0")
}
