// t2c: a video player other apps can hand a video to ("Open with"), which casts it to a Google
// Cast device on the local network. It reads what the receiver model decodes, plays the file as it
// is when it can, otherwise remuxes or transcodes it with Media3 Transformer, and serves the result
// from an in-app HTTP server.
plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.ktfmt)
}

ktfmt { googleStyle() }

android {
  namespace = "ee.schimke.t2c"
  // Compose 1.13 (the stable BOM) publishes minCompileSdk 37.1 metadata.
  compileSdk { version = release(37) { minorApiLevel = 1 } }
  buildFeatures { compose = true }

  defaultConfig {
    applicationId = "ee.schimke.t2c"
    // Media3 Transformer's floor.
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "0.1.2" // x-release-please-version
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  packaging { resources { excludes += "META-INF/*" } }
}

dependencies {
  implementation(project(":core"))
  implementation(platform(libs.compose.bom))
  implementation(libs.compose.ui)
  implementation(libs.compose.foundation)
  implementation(libs.compose.material3)
  implementation(libs.activity.compose)

  implementation(libs.play.services.cast.framework)
  implementation(libs.androidx.mediarouter)
  implementation(libs.androidx.fragment)
  implementation(libs.androidx.core.splashscreen)
  implementation(libs.media3.common)
  implementation(libs.media3.transformer)
  implementation(libs.media3.effect)
  implementation(libs.media3.exoplayer)
  implementation(libs.media3.datasource)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.play.services)

  testImplementation(libs.junit)
  testImplementation(libs.truth)
}
