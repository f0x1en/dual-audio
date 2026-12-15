plugins { id("com.android.application") }

android {
    namespace = "io.github.f0x1en.dualaudio"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.f0x1en.dualaudio"
        minSdk = 29 // audio playback capture
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
}
