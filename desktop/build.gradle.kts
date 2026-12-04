// The desktop app: the same negotiation, IPTV inputs, relay and progressive HLS as the Android app
// (from :core), with the Cast v2 protocol spoken directly, receivers found over mDNS, and ffmpeg
// doing the probing and the transcode.
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.compose.multiplatform)
  alias(libs.plugins.ktfmt)
}

ktfmt { googleStyle() }

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
  implementation(project(":core"))
  implementation(compose.desktop.currentOs)
  implementation(compose.material3)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.coroutines.swing)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.jmdns)
  testImplementation(libs.junit)
  testImplementation(libs.truth)
  testImplementation(libs.kotlinx.coroutines.core)
}

compose.desktop {
  application {
    mainClass = "ee.schimke.t2c.desktop.MainKt"
    nativeDistributions {
      targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
      packageName = "t2c"
      packageVersion = "1.0.0"
      description = "Casts videos and IPTV streams to Chromecast and Nest receivers"
      // java.prefs keeps the last receiver; jdk.crypto.ec for the receivers' TLS.
      modules("java.prefs", "jdk.crypto.ec", "java.net.http")
      val videos =
        listOf(
          "mp4" to "video/mp4",
          "mkv" to "video/x-matroska",
          "webm" to "video/webm",
          "avi" to "video/x-msvideo",
          "mov" to "video/quicktime",
          "ts" to "video/mp2t",
          "m3u" to "audio/x-mpegurl",
          "m3u8" to "application/vnd.apple.mpegurl",
        )
      macOS {
        bundleID = "ee.schimke.t2c"
        videos.forEach { (ext, mime) -> fileAssociation(mime, ext, "Video") }
      }
      windows {
        menuGroup = "t2c"
        videos.forEach { (ext, mime) -> fileAssociation(mime, ext, "Video") }
      }
      linux { videos.forEach { (ext, mime) -> fileAssociation(mime, ext, "Video") } }
    }
  }
}
