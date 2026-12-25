plugins {
    id("com.android.application")
}

android {
    namespace = "br.felipe.hblock"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.felipe.hblock"
        minSdk = 21
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Sem dependências AndroidX: apenas o framework do Android.
dependencies {}
