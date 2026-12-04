// The desktop app: the same negotiation, IPTV inputs, relay and progressive HLS as the Android app
// (from :core), with the Cast v2 protocol spoken directly, receivers found over mDNS, and ffmpeg
// doing the probing and the transcode.
import java.time.Duration
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.compose.multiplatform)
  alias(libs.plugins.ktfmt)
}

val desktopVersion = "0.1.0" // x-release-please-version
// The release workflow passes the tag (-PdesktopVersion=1.2.3); release-please keeps the default in
// step for local builds.
val distributionVersion = providers.gradleProperty("desktopVersion").getOrElse(desktopVersion)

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

tasks.test {
  // The ffmpeg tests start real processes: a stuck one fails the build, named, instead of holding
  // CI until the job's own limit.
  timeout.set(Duration.ofMinutes(10))
  testLogging {
    events("started", "passed", "skipped", "failed")
    exceptionFormat = TestExceptionFormat.FULL
  }
}

compose.desktop {
  application {
    mainClass = "ee.schimke.t2c.desktop.MainKt"
    nativeDistributions {
      targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
      packageName = "t2c"
      packageVersion = distributionVersion
      description = "Casts videos and IPTV streams to Chromecast and Nest receivers"
      vendor = "Yuri Schimke"
      // The modules the app and its libraries load, Compose's reflection included: a smaller
      // runtime isn't worth a missing-class crash on a user's machine.
      includeAllModules = true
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
        // jpackage rejects a zero major in CFBundleVersion: offset every major, so 0.x builds
        // and upgrades stay in order.
        packageVersion =
          distributionVersion.split(".").let { parts ->
            listOf((parts[0].toInt() + 1).toString(), parts[1], parts[2]).joinToString(".")
          }
      }
      windows {
        menuGroup = "t2c"
        menu = true
        shortcut = true
        // Fixed, so a new .msi upgrades the installed one in place.
        upgradeUuid = "4d7e6f0b-2a8c-4b9e-9f43-5c1d8e2a7b61"
        videos.forEach { (ext, mime) -> fileAssociation(mime, ext, "Video") }
      }
      linux {
        packageName = "t2c"
        appCategory = "AudioVideo;Video;Player;"
        videos.forEach { (ext, mime) -> fileAssociation(mime, ext, "Video") }
      }
    }
  }
}
