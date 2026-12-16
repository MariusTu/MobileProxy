plugins {
  // AGP 9 compiles Kotlin sources itself (built-in Kotlin); no separate Kotlin plugin needed.
  alias(libs.plugins.android.application)
}

android {
  namespace = "lt.mobileproxy"
  compileSdk = 36

  defaultConfig {
    applicationId = "lt.mobileproxy"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      // Signed with the debug key so the release APK installs directly by side-loading.
      // Replace with your own signingConfig for distribution.
      signingConfig = signingConfigs.getByName("debug")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    aidl = false
    buildConfig = false
    shaders = false
  }
}
