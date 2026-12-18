// แอป Android ของเพื่อน (TraderSaiL_Bot) - สร้าง 2026-12-18
// เวอร์ชันอ่านจากไฟล์ VERSION (เช่น 1.0) -> versionName "A1.0", versionCode 1000
// สร้าง APK บน GitHub Actions (.github/workflows/android.yml) เซ็นด้วยกุญแจจาก secret TSB_KEYSTORE
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVer = File(rootDir, "VERSION").readText().trim()
val verParts = appVer.split(".")
val appCode = verParts[0].toInt() * 1000 + verParts.getOrElse(1) { "0" }.toInt()

android {
    namespace = "com.tradersail.bot"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tradersail.bot"
        minSdk = 24
        targetSdk = 34
        versionCode = appCode
        versionName = "A$appVer"
    }

    signingConfigs {
        create("rel") {
            storeFile = file(System.getenv("KS_FILE") ?: "missing.p12")
            storePassword = System.getenv("KS_PASS") ?: ""
            keyAlias = System.getenv("KS_ALIAS") ?: "tsb"
            keyPassword = System.getenv("KS_PASS") ?: ""
            storeType = "pkcs12"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("rel")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    sourceSets["main"].java.srcDirs("src/main/kotlin")
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
}
// build 1797609976
