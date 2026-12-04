package ee.schimke.t2c.desktop

import ee.schimke.t2c.BOM
import ee.schimke.t2c.HlsPlaylist
import ee.schimke.t2c.Mime
import ee.schimke.t2c.Resolved
import ee.schimke.t2c.SegmentFormat
import ee.schimke.t2c.SourceInfo
import ee.schimke.t2c.SourceKind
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
      if (isHls(text))
        localHls(file, text, title ?: name)?.let {
          return Resolved.Source(it)
        }
      return channelsIn(text, name, file.toURI().toString(), headerRequired = !looksLikePlaylist)
        ?: throw IOException("$name isn't a channel list")
    }
    return Resolved.Source(
      Ffmpeg.probe(file.absolutePath, title = title ?: name)
        .copy(remote = false, seekable = true, url = file.absolutePath),
    )
  }

  /**
   * An HLS presentation on disk: the receiver gets its playlists and segments from this computer,
   * read in place, so it plays as one video rather than as a list of segment "channels". Null when
   * its renditions aren't local.
   */
  private fun localHls(file: File, text: String, title: String): SourceInfo? {
    val base = file.toURI().toString()
    val variants =
      if (HlsPlaylist.isMaster(text)) HlsPlaylist.parseMaster(text, base) else emptyList()
    val best = variants.maxByOrNull { it.bandwidth }
    // A master on disk whose renditions are on the network: those open as channels, each resolved
    // over HTTP when picked.
    if (variants.any { !it.url.startsWith("file:", ignoreCase = true) }) return null
    val mediaFile = best?.let { fileOf(it.url) } ?: file
    val media = HlsPlaylist.parseMedia(mediaFile.readText(), mediaFile.toURI().toString())
    val first = media.segments.firstOrNull() ?: throw IOException("${file.name} has no segments")
    val path = first.url.substringBefore('?').lowercase()
    val format =
      if (media.initUrl != null || path.endsWith(".m4s") || path.endsWith(".mp4"))
        SegmentFormat.FMP4
      else SegmentFormat.TS
    val probed = Ffmpeg.probe(mediaFile.absolutePath, title = title)
    // What the segments hold wins over a CODECS attribute that contradicts it (ffmpeg writes MP3's
    // for MP2 audio): renditions without CODECS are planned by the probed codecs.
    val trusted =
      if (
        best != null &&
          best.codecs.isNotEmpty() &&
          (best.videoMime != probed.videoMime || best.audioMime != probed.audioMime)
      ) {
        variants.map { it.copy(codecs = emptyList()) }
      } else variants
    return SourceInfo(
      title = title,
      containerMime = Mime.HLS,
      videoMime = probed.videoMime ?: best?.videoMime,
      audioMime = probed.audioMime ?: best?.audioMime,
      width = best?.width?.takeIf { it > 0 } ?: probed.width,
      height = best?.height?.takeIf { it > 0 } ?: probed.height,
      frameRate = probed.frameRate,
      durationMs =
        if (media.ended) (media.segments.sumOf { it.duration } * 1000).toLong() else null,
      remote = false,
      kind = SourceKind.HLS,
      live = !media.ended,
      url = file.absolutePath,
      segmentFormat = format,
      variants = trusted,
    )
  }

  companion object {
    /** HLS rather than a channel list: it has a master's renditions or a media playlist's tags. */
    fun isHls(text: String): Boolean =
      HlsPlaylist.isMaster(text) ||
        "#EXT-X-TARGETDURATION" in text ||
        "#EXT-X-MEDIA-SEQUENCE" in text

    /** A path, or a `file:` URI, as a file. */
    fun fileOf(location: String): File =
      if (location.startsWith("file:", ignoreCase = true)) File(URI(location)) else File(location)
  }
}
