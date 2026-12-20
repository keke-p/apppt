import java.util.Properties

// AGP を使わない Kotlin/JVM ライブラリにしている。
// Android ライブラリ（AGP）にすると、composite build で参照するアプリと AGP の版が1つでも違えば
// 「Using multiple versions of the Android Gradle plugin in the same build is not allowed」で失敗するため。
// Android の API（Context、Uri など）は android.jar をコンパイル時だけ参照して使う（実行時は端末のものを使う）。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// composite build で各アプリの "net.hasumi.apppt:settings" をこのプロジェクトに置き換えるための座標
group = "net.hasumi.apppt"
version = "0.1.0"

/** コンパイルに使う Android の API レベル。使う API はどれも minSdk 26 以前からあるもの */
val androidApi = 35

val androidJar: File = run {
    val local = rootProject.file("local.properties").takeIf { it.isFile }
        ?.let { f -> Properties().apply { f.inputStream().use { load(it) } }.getProperty("sdk.dir") }
    val sdk = local ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        ?: error("Android SDK が見つかりません。android/local.properties の sdk.dir か ANDROID_HOME を設定してください")
    File(sdk, "platforms/android-$androidApi/android.jar").also {
        check(it.isFile) { "${it.path} がありません。sdkmanager \"platforms;android-$androidApi\" で入れてください" }
    }
}

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    compileOnly(files(androidJar))

    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.datastore.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // AppSettings のクラスを読み込むために型だけ要る（テストでは Android の API を呼ばない）
    testImplementation(files(androidJar))
}
