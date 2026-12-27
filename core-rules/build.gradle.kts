plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.warden.rules"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) { minorApiLevel = libs.versions.compileSdkMinor.get().toInt() }
    }
    defaultConfig.minSdk = libs.versions.minSdk.get().toInt()

    // App bundles are only for Google Play, so they always get the Play version (see PLAY_BUILD); -Pplay does it for an APK.
    val play = providers.gradleProperty("play").isPresent ||
        gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }
    defaultConfig.buildConfigField("boolean", "PLAY", play.toString())
    buildFeatures.buildConfig = true
}

dependencies {
    api(libs.coroutines.core)
    testImplementation(libs.junit)
}
