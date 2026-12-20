plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

// composite build で各アプリの "net.hasumi.apppt:settings" をこのプロジェクトに置き換えるための座標
group = "net.hasumi.apppt"
version = "0.1.0"

android {
    namespace = "net.hasumi.apppt.settings"
    compileSdk = 35
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.datastore.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
