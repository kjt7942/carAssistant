// 카카오모빌리티 길찾기 SDK 시험용 모듈. 본 앱(:app)과 따로 빌드·설치한다.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kjt7942.carassistant.navitest"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kjt7942.carassistant.navitest"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // 카카오 콘솔에 등록한 키 해시와 같은 릴리스 키로 서명해야 SDK 인증이 된다.
    val keystorePath: String? = System.getenv("KEYSTORE_PATH")
    signingConfigs {
        if (keystorePath != null && file(keystorePath).exists()) {
            create("fixed") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("fixed")?.let { signingConfig = it }
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs.pickFirsts += "**/*.so" }
}

dependencies {
    implementation("com.kakaomobility.knsdk:knsdk_ui:1.12.8-hotfix06")
    implementation("androidx.appcompat:appcompat:1.6.1")
    // KNNaviView가 ConstraintLayout을 쓰는데 SDK의 POM에는 빠져 있어 직접 넣는다.
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
}
