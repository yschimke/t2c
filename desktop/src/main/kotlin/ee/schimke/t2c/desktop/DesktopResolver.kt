package ee.schimke.t2c.desktop

import ee.schimke.t2c.BOM
import ee.schimke.t2c.Resolved
import ee.schimke.t2c.SourceInfo
import ee.schimke.t2c.StreamResolver
import java.io.File
import java.io.IOException
import java.net.URI

/** Opens what the desktop app is handed: files on disk and network streams, probed by ffprobe. */
class DesktopResolver(tempDir: File) : StreamResolver({ null }, tempDir) {
  override fun probeProgressive(
    url: String,
    intentType: String?,
    headers: Map<String, String>,
  ): SourceInfo = Ffmpeg.probe(url, headers, nameOf(url)).copy(remote = true, headers = headers)

  override fun probeFmp4File(file: File): Pair<String?, String?> =
    Ffmpeg.probe(file.absolutePath, title = file.name).let { it.videoMime to it.audioMime }

  override fun resolveLocal(location: String, intentType: String?, title: String?): Resolved {
    val file = fileOf(location)
    if (!file.isFile) throw IOException("${file.path} isn't a file")
    val name = file.name
    val looksLikePlaylist =
      "mpegurl" in intentType.orEmpty().lowercase() ||
        name.lowercase().let { it.endsWith(".m3u") || it.endsWith(".m3u8") }
    val head = file.inputStream().use { it.readNBytes(16) }
    if (looksLikePlaylist || String(head, Charsets.UTF_8).trimStart(BOM).startsWith("#EXTM3U")) {
      val text = file.readText()
      // A local HLS media playlist: its segments are relative to the file.
      return channelsIn(text, name, file.toURI().toString(), headerRequired = !looksLikePlaylist)
        ?: throw IOException("$name isn't a channel list")
    }
    return Resolved.Source(
      Ffmpeg.probe(file.absolutePath, title = title ?: name)
        .copy(remote = false, seekable = true, url = file.absolutePath),
    )
  }

  companion object {
    /** A path, or a `file:` URI, as a file. */
    fun fileOf(location: String): File =
      if (location.startsWith("file:", ignoreCase = true)) File(URI(location)) else File(location)
  }
}
