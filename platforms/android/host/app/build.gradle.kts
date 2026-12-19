plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.crispdesk.host"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.crispdesk.host"
        minSdk = 26
        targetSdk = 34
        versionCode = 8
        versionName = "0.2.7"
    }

    signingConfigs {
        create("crispPersistent") {
            val ksPath = System.getenv("CRISPDESK_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("CRISPDESK_KEYSTORE_PASS") ?: "crispdesk-dev-sign"
                keyAlias = "crispdesk"
                keyPassword = System.getenv("CRISPDESK_KEYSTORE_PASS") ?: "crispdesk-dev-sign"
            }
        }
    }

    buildTypes {
        debug {
            val ksPath = System.getenv("CRISPDESK_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfig = signingConfigs.getByName("crispPersistent")
            }
        }
        release {
            val ksPath = System.getenv("CRISPDESK_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfig = signingConfigs.getByName("crispPersistent")
            }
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
}
