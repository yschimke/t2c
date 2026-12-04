package ee.schimke.t2c

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** What a URI turned out to be. */
sealed interface Resolved {
  data class Source(val info: SourceInfo) : Resolved

  /** An IPTV playlist: the user picks a channel. */
  data class Channels(val title: String, val channels: List<Channel>) : Resolved
}

/**
 * Works out what a location is (a file, an IPTV channel list, HLS, DASH, or a raw transport stream
 * over HTTP, UDP or RTP) and probes it for what the receiver needs to know. The network side is the
 * same everywhere; a platform supplies how it reads local files and probes a progressive file
 * (Android's MediaExtractor, ffprobe on a desktop).
 */
abstract class StreamResolver(
  private val multicastLock: () -> AutoCloseable?,
  private val tempDir: File,
) {
  /** Probes a progressive file at [url] (not HLS, DASH or TS): its container and tracks. */
  protected abstract fun probeProgressive(
    url: String,
    intentType: String?,
    headers: Map<String, String>,
  ): SourceInfo

  /** The first video and audio MIME types of the fragmented MP4 in [file]. */
  protected abstract fun probeFmp4File(file: File): Pair<String?, String?>

  /** Resolves a location that isn't on the network: a file path, or Android's content URI. */
  protected abstract fun resolveLocal(
    location: String,
    intentType: String?,
    title: String?,
  ): Resolved

  fun resolve(
    location: String,
    intentType: String?,
    headers: Map<String, String>,
    title: String?,
  ): Resolved {
    val scheme = location.substringBefore(':', "").lowercase()
    return when (scheme) {
      "udp",
      "rtp" -> Resolved.Source(probeUdp(location, title))
      "rtsp",
      "rtsps",
      "rtmp",
      "rtmps",
      "mms",
      "mmsh" ->
        throw IOException(
          "${scheme.uppercase()} isn't supported: Cast receivers only fetch over HTTP. " +
            "Many IPTV providers offer the same channel as HLS (.m3u8) or MPEG-TS over HTTP.",
        )
      "http",
      "https" -> resolveHttp(location, intentType, headers, title)
      else -> resolveLocal(location, intentType, title)
    }
  }

  /** A channel list from an M3U file's text, or null if it isn't one. */
  /**
   * Channels in an M3U [text], or null when it isn't one. [headerRequired] false accepts a plain
   * URL list without `#EXTM3U`, for input already known to be a playlist by name or type.
   */
  protected fun channelsIn(
    text: String,
    name: String,
    baseUrl: String? = null,
    headerRequired: Boolean = true,
  ): Resolved? {
    if (headerRequired && !text.trimStart(BOM, ' ', '\r', '\n').startsWith("#EXTM3U")) return null
    val channels = M3uParser.parse(text, baseUrl)
    if (channels.isEmpty()) throw IOException("$name has no channels")
    return Resolved.Channels(name, channels)
  }

  private fun resolveHttp(
    url: String,
    intentType: String?,
    headers: Map<String, String>,
    title: String?,
  ): Resolved {
    val origin = Origin(headers)
    val response = origin.get(url)
    if (response.code >= 400) {
      response.body.close()
      throw IOException("HTTP ${response.code} from ${Origin.hostOf(url)}")
    }
    val finalUrl = response.url
    val cors = response.headers["access-control-allow-origin"]?.isNotBlank() == true
    val body = BufferedInputStream(response.body, 64 * 1024)
    body.mark(4 * 1024 * 1024)
    val head = body.readNBytesCompat(16 * 1024)
    val name = title ?: nameOf(finalUrl)
    val kind = Sniffer.classify(head, response.contentType ?: intentType, finalUrl)
    try {
      return when (kind) {
        Sniffed.M3U_PLAYLIST -> {
          val text = String(head + body.readNBytesCompat(16 * 1024 * 1024), Charsets.UTF_8)
          val channels = M3uParser.parse(text, finalUrl)
          if (channels.isEmpty()) throw IOException("The playlist has no channels")
          Resolved.Channels(name, channels)
        }
        Sniffed.HLS -> {
          val text = String(head + body.readNBytesCompat(8 * 1024 * 1024), Charsets.UTF_8)
          Resolved.Source(probeHls(origin, finalUrl, text, name, cors))
        }
        Sniffed.DASH -> {
          val text = String(head + body.readNBytesCompat(8 * 1024 * 1024), Charsets.UTF_8)
          val dash = DashManifest.parse(text)
          val best = dash.variants.filter { it.videoMime != null }.maxByOrNull { it.bandwidth }
          Resolved.Source(
            SourceInfo(
              title = name,
              containerMime = Mime.DASH,
              videoMime = best?.videoMime,
              audioMime = dash.variants.firstNotNullOfOrNull { it.audioMime },
              width = best?.width ?: 0,
              height = best?.height ?: 0,
              remote = true,
              kind = SourceKind.DASH,
              live = dash.live,
              url = finalUrl,
              headers = headers,
              corsOpen = cors,
              variants = dash.variants,
              drm = dash.drm,
            ),
          )
        }
        Sniffed.TS -> {
          body.reset()
          val layout =
            TsProbe.probe(body) ?: throw IOException("No MPEG-TS program found in the stream")
          Resolved.Source(
            tsSource(name, finalUrl, headers, layout, live = response.contentLength == null),
          )
        }
        Sniffed.OTHER -> {
          body.close()
          Resolved.Source(
            probeProgressive(finalUrl, intentType, headers).copy(title = name, headers = headers),
          )
        }
      }
    } finally {
      body.close()
    }
  }

  private fun probeUdp(url: String, title: String?): SourceInfo {
    val input = UdpTsInputStream(UdpTsInputStream.uriOf(url), multicastLock)
    val layout =
      input.use { TsProbe.probe(it) } ?: throw IOException("No MPEG-TS program arrived on $url")
    return tsSource(title ?: url, url, emptyMap(), layout, live = true)
  }

  private fun tsSource(
    title: String,
    url: String,
    headers: Map<String, String>,
    layout: TsLayout,
    live: Boolean,
  ) =
    SourceInfo(
      title = title,
      containerMime = Mime.TS,
      videoMime = layout.videoMime,
      audioMime = layout.audioMime,
      width = layout.width,
      height = layout.height,
      remote = true,
      seekable = false,
      kind = SourceKind.TS_STREAM,
      live = live,
      url = url,
      headers = headers,
    )

  private fun probeHls(
    origin: Origin,
    url: String,
    text: String,
    title: String,
    cors: Boolean,
  ): SourceInfo {
    val variants =
      if (HlsPlaylist.isMaster(text)) HlsPlaylist.parseMaster(text, url) else emptyList()
    val best = variants.maxByOrNull { it.bandwidth }
    val (mediaUrl, mediaText) = if (best != null) origin.text(best.url) else url to text
    val media = HlsPlaylist.parseMedia(mediaText, mediaUrl)
    val first =
      media.segments.firstOrNull() ?: throw IOException("The HLS playlist has no segments")
    val path = first.url.substringBefore('?').lowercase()
    val format =
      if (media.initUrl != null || path.endsWith(".m4s") || path.endsWith(".mp4"))
        SegmentFormat.FMP4
      else SegmentFormat.TS

    var videoMime = best?.videoMime
    var audioMime = best?.audioMime
    // IPTV playlists often leave CODECS out: read the first segment for them.
    if (best == null || best.codecs.isEmpty()) {
      val probed =
        if (format == SegmentFormat.TS) probeHlsTs(origin, mediaUrl) else probeFmp4(origin, media)
      videoMime = probed.first
      audioMime = probed.second
    }
    return SourceInfo(
      title = title,
      containerMime = Mime.HLS,
      videoMime = videoMime,
      audioMime = audioMime,
      width = best?.width ?: 0,
      height = best?.height ?: 0,
      durationMs =
        if (media.ended) (media.segments.sumOf { it.duration } * 1000).toLong() else null,
      remote = true,
      kind = SourceKind.HLS,
      live = !media.ended,
      url = url,
      headers = origin.headers,
      corsOpen = cors,
      segmentFormat = format,
      variants = variants,
    )
  }

  private fun probeHlsTs(origin: Origin, mediaUrl: String): Pair<String?, String?> =
    HlsTsInputStream(origin, mediaUrl) { null }
      .use { input ->
        val layout =
          TsProbe.probe(input) ?: throw IOException("No MPEG-TS program in the HLS segments")
        layout.videoMime to layout.audioMime
      }

  private fun probeFmp4(origin: Origin, media: HlsPlaylist.Media): Pair<String?, String?> {
    val file = File.createTempFile("probe", ".mp4", tempDir)
    try {
      file.outputStream().use { out ->
        for (part in listOfNotNull(media.initUrl, media.segments.first().url)) {
          origin.get(part).body.use { it.copyTo(out) }
        }
      }
      return probeFmp4File(file)
    } finally {
      file.delete()
    }
  }

  /**
   * The transport stream the relay re-cuts: the HTTP body, the multicast group, or an HLS
   * playlist's segments, one after another.
   */
  fun openTs(source: SourceInfo, receiver: ReceiverCapabilities): InputStream {
    val url = source.url ?: throw IOException("The stream has no URL")
    val origin = Origin(source.headers)
    return when {
      url.startsWith("udp:") || url.startsWith("rtp:") ->
        UdpTsInputStream(UdpTsInputStream.uriOf(url), multicastLock)
      source.kind == SourceKind.HLS ->
        HlsTsInputStream(origin, url) { variants ->
          val maxLong = maxOf(receiver.maxWidth, receiver.maxHeight)
          variants
            .filter {
              (it.videoMime == null || it.videoMime in receiver.videoCodecs) &&
                maxOf(it.width, it.height) <= maxLong
            }
            .maxByOrNull { it.bandwidth } ?: variants.minByOrNull { it.bandwidth }
        }
      else -> {
        val response = origin.get(url, readTimeoutMs = 30_000)
        if (response.code >= 400) {
          response.body.close()
          throw IOException("HTTP ${response.code} from ${Origin.hostOf(url)}")
        }
        response.body
      }
    }
  }

  companion object {
    fun nameOf(url: String): String =
      runCatching { java.net.URI(url).path }
        .getOrNull()
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() } ?: Origin.hostOf(url)
  }
}
