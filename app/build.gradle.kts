plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.oggiju.autodialer"
    compileSdk = 34

    // 저장소에 포함된 공용 디버그 서명 키.
    // CI 러너가 매번 새 키를 만들면 앱을 덮어 설치할 수 없으므로, 같은 키로 서명한다.
    val sharedDebugKeyStore = rootProject.file("keystore/debug.keystore")

    signingConfigs {
        if (sharedDebugKeyStore.exists()) {
            create("sharedDebug") {
                storeFile = sharedDebugKeyStore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    defaultConfig {
        applicationId = "com.oggiju.autodialer"
        minSdk = 29
        targetSdk = 34
        versionCode = 6
        versionName = "1.3.2"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            if (sharedDebugKeyStore.exists()) {
                signingConfig = signingConfigs.getByName("sharedDebug")
            }
        }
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

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
