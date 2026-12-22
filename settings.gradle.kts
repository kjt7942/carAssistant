pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // 카카오모빌리티 길찾기 SDK(시험 모듈 :knsdktest)
        maven("https://devrepo.kakaomobility.com/repository/kakao-mobility-android-knsdk-public/")
        maven("https://www.jitpack.io")
    }
}
rootProject.name = "carAssistant"
include(":app")
include(":knsdktest")
