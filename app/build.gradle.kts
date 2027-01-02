plugins {
    id("com.android.application") version "9.4.0"
}

android {
    namespace = "personal.dot.dashboard"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "personal.dot.dashboard"
        minSdk = 29
        targetSdk = 37
        versionCode = 7
        versionName = "1.0.6"
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.19.0-alpha04")
    implementation("androidx.media3:media3-transformer:1.11.2")
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation("com.google.android.material:material:1.14.0-rc01")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
}



