plugins {
  // AGP 9 compiles Kotlin sources itself (built-in Kotlin); no separate Kotlin plugin needed.
  alias(libs.plugins.android.application)
}

// Release signing: from environment variables (CI) or Gradle properties (local, e.g. in
// ~/.gradle/gradle.properties – never in this repository). Without them, release builds fall back
// to the debug key so anyone can still build and side-load the app.
fun setting(env: String, prop: String): String? =
  providers.environmentVariable(env).orElse(providers.gradleProperty(prop)).orNull?.takeIf { it.isNotBlank() }

val releaseKeystore = setting("MP_KEYSTORE_FILE", "mp.keystore.file")
val releaseStorePassword = setting("MP_KEYSTORE_PASSWORD", "mp.keystore.password")
val releaseKeyAlias = setting("MP_KEY_ALIAS", "mp.key.alias")
val releaseKeyPassword = setting("MP_KEY_PASSWORD", "mp.key.password")
val hasReleaseKey = listOf(releaseKeystore, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
  .all { it != null }

// Version: set by the release workflow from the git tag (v1.2.3 -> "1.2.3", code 10203).
val appVersionName = setting("MP_VERSION_NAME", "mp.version.name") ?: "1.0.0"
val appVersionCode = setting("MP_VERSION_CODE", "mp.version.code")?.toInt() ?: 10000

android {
  namespace = "lt.mobileproxy"
  compileSdk = 36

  defaultConfig {
    applicationId = "lt.mobileproxy"
    minSdk = 26
    targetSdk = 36
    versionCode = appVersionCode
    versionName = appVersionName
  }

  signingConfigs {
    if (hasReleaseKey) {
      create("release") {
        storeFile = file(releaseKeystore!!)
        storePassword = releaseStorePassword
        keyAlias = releaseKeyAlias
        keyPassword = releaseKeyPassword
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      signingConfig = signingConfigs.getByName(if (hasReleaseKey) "release" else "debug")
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
