plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    // 카카오모빌리티 길찾기 SDK: 지도 없이 안전 운행 모드(방지턱·단속카메라 안내)만 쓴다.
    implementation("com.kakaomobility.knsdk:knsdk_ui:1.12.8-hotfix06")
    // SDK의 POM에 빠져 있는, SDK 내부 화면 코드가 요구하는 라이브러리
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.databinding:viewbinding:8.5.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.0.0")
    testImplementation("junit:junit:4.13.2")
}

// 앱(네이티브) 버전: 자바/코틀린, 매니페스트, gradle을 바꿀 때만 native-version.txt를 1 올립니다.
// 화면(index.html)만 바꾸면 올리지 않아도 자동 업데이트됩니다.
val nativeVersion = file("../native-version.txt").readText().trim().toInt()

android {
    namespace = "com.kjt7942.carassistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kjt7942.carassistant"
        minSdk = 29
        targetSdk = 34
        versionCode = nativeVersion
        versionName = "0.2.$nativeVersion"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // 업데이트 설치에는 매번 같은 서명 키가 필요합니다. 키는 GitHub Actions 비밀값으로만 전달합니다.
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
            // 쓰지 않는 코드를 덜어 내 설치 파일(업데이트 때 받는 양)을 줄인다.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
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
}
