plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "kz.gintszko.chinagid"
    compileSdk = 35

    defaultConfig {
        applicationId = "kz.gintszko.chinagid"
        minSdk = 26
        targetSdk = 35
        versionCode = 118
        versionName = "1.1.7"
    }

    // Подпись release: данные приходят из переменных окружения (их задаёт workflow).
    val ksPath = System.getenv("PDD_KEYSTORE")
    if (ksPath != null) {
        signingConfigs {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("PDD_STORE_PASS")
                keyAlias = System.getenv("PDD_KEY_ALIAS")
                keyPassword = System.getenv("PDD_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (ksPath != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.12.1")
}
