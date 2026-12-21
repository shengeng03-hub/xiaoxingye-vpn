plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.xiaoxingye.vpn"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.xiaoxingye.vpn"
        minSdk = 26
        targetSdk = 34
        versionCode = 10
        versionName = "1.9"
        ndk {
            // libv2ray.aar contains multiple ABIs; keep the common ones to limit APK size.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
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
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Xray core (downloaded by CI into app/libs/libv2ray.aar from
    // https://github.com/2dust/AndroidLibXrayLite/releases)
    implementation(files("libs/libv2ray.aar"))

    // QR code scanning
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
