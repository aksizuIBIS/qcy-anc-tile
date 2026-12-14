plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI では実行番号をバージョンにする (アプリ内アップデートはこの数字で新旧を比べる)
val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
// 固定の署名鍵 (signing/release.jks、パスワードで暗号化済み)。パスワードは Actions のシークレット。
// これが無い手元ビルドはデバッグ鍵で署名する (その APK は CI 版の上には上書きできない)。
val signingPassword = System.getenv("SIGNING_PASSWORD")?.takeIf { it.isNotEmpty() }

android {
    namespace = "dev.local.qcyanc"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.local.qcyanc"
        minSdk = 26
        targetSdk = 35
        versionCode = runNumber
        versionName = "1.$runNumber"
    }

    signingConfigs {
        if (signingPassword != null) {
            create("fixed") {
                storeFile = rootProject.file("signing/release.jks")
                storeType = "pkcs12"
                storePassword = signingPassword
                keyAlias = "qcyanc"
                keyPassword = signingPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("fixed") ?: signingConfigs.getByName("debug")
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
}
