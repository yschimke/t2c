// What the Android app and the desktop app share, in plain Kotlin on the JVM: negotiating what a
// receiver plays, the IPTV inputs (M3U, HLS, DASH, MPEG-TS over HTTP/UDP/RTP), the proxy, the live
// TS relay, the fMP4 index behind progressive HLS, and the HTTP server the receiver fetches from.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.ktfmt)
  `java-test-fixtures`
}

ktfmt { googleStyle() }

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
  testImplementation(libs.junit)
  testImplementation(libs.truth)
  testFixturesImplementation(libs.junit)
}
