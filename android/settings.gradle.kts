// apppt の Android 側（設定 SDK など）。各アプリからは composite build で参照する:
//   settings.gradle.kts:  includeBuild("../apppt/android")
//   app/build.gradle.kts: implementation("uk.mm0.apppt:settings")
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
    }
}

rootProject.name = "apppt-android"
include(":settings")
