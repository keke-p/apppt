// apppt のハブアプリ。android/ とは別のビルドにしている：
// android/ は各アプリから composite build で参照されるので、AGP を使うモジュールを入れると版が衝突する（SPEC §7.3）。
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
rootProject.name = "apppt-hub"
includeBuild("../android")
include(":app")
