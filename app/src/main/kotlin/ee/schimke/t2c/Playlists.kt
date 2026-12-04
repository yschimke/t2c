package ee.schimke.t2c

import java.net.URI

/** The byte-order mark some playlist files start with. */
internal val BOM = 0xfeff.toChar()

private fun resolve(base: String, ref: String): String =
  try {
    URI(base).resolve(ref.trim().replace(" ", "%20")).toString()
  } catch (_: Exception) {
    ref.trim()
  }

/** Splits `KEY=value,KEY2="a,b"` HLS and M3U attribute lists. */
internal fun parseAttributes(text: String): Map<String, String> {
  val out = linkedMapOf<String, String>()
  var i = 0
  while (i < text.length) {
    while (i < text.length && (text[i] == ',' || text[i] == ' ')) i++
    val eq = text.indexOf('=', i)
    if (eq < 0) break
    val key = text.substring(i, eq).trim()
    i = eq + 1
    val value: String
    if (i < text.length && text[i] == '"') {
      val close = text.indexOf('"', i + 1).let { if (it < 0) text.length else it }
      value = text.substring(i + 1, close)
      i = close + 1
    } else {
      var end = i
      while (end < text.length && text[end] != ',' && text[end] != ' ') end++
      value = text.substring(i, end)
      i = end
    }
    if (key.isNotEmpty()) out[key] = value
  }
  return out
}

/** HLS playlists: just what casting and the relay need. */
object HlsPlaylist {
  data class Variant(
    val url: String,
    val bandwidth: Long,
    val width: Int,
    val height: Int,
    val codecs: List<String>,
  ) {
    val videoMime: String?
      get() = codecs.firstNotNullOfOrNull { codecMime(it)?.takeIf { m -> m.startsWith("video/") } }

    val audioMime: String?
      get() = codecs.firstNotNullOfOrNull { codecMime(it)?.takeIf { m -> m.startsWith("audio/") } }
  }

  data class Key(val method: String, val url: String, val iv: ByteArray?)

  data class Segment(val url: String, val duration: Double, val sequence: Long, val key: Key?)

  data class Media(
    val targetDuration: Double,
    val segments: List<Segment>,
    val ended: Boolean,
    /** The EXT-X-MAP init segment: fMP4 segments. */
    val initUrl: String?,
  )

  fun isHls(text: String) =
    "#EXT-X-STREAM-INF" in text ||
      "#EXT-X-TARGETDURATION" in text ||
      "#EXT-X-MEDIA-SEQUENCE" in text ||
      "#EXT-X-KEY" in text ||
      "#EXT-X-MAP" in text

  fun isMaster(text: String) = "#EXT-X-STREAM-INF" in text

  fun parseMaster(text: String, baseUrl: String): List<Variant> {
    val variants = mutableListOf<Variant>()
    var pending: Map<String, String>? = null
    for (raw in text.lineSequence()) {
      val line = raw.trim()
      when {
        line.startsWith("#EXT-X-STREAM-INF:") ->
          pending = parseAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
        line.isEmpty() || line.startsWith("#") -> {}
        pending != null -> {
          val a = pending
          val (w, h) =
            a["RESOLUTION"]
              ?.split('x')
              ?.mapNotNull { it.toIntOrNull() }
              ?.takeIf { it.size == 2 }
              ?.let { it[0] to it[1] } ?: (0 to 0)
          variants +=
            Variant(
              resolve(baseUrl, line),
              a["BANDWIDTH"]?.toLongOrNull() ?: 0,
              w,
              h,
              a["CODECS"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            )
          pending = null
        }
      }
    }
    return variants
  }

  /**
   * [text], a master playlist, without the variants [keep] turns down, along with their
   * `#EXT-X-STREAM-INF` lines. Unchanged if it would turn down every one.
   */
  fun filterMaster(text: String, baseUrl: String, keep: (Variant) -> Boolean): String {
    val variants = parseMaster(text, baseUrl)
    val kept = variants.map(keep)
    if (kept.none { it } || kept.all { it }) return text
    val out = StringBuilder()
    var index = 0
    var dropping = false
    for (raw in text.lines()) {
      val line = raw.trim()
      when {
        line.startsWith("#EXT-X-STREAM-INF:") -> {
          dropping = !kept.getOrElse(index) { true }
          index++
          if (!dropping) out.append(raw).append('\n')
        }
        line.isEmpty() || line.startsWith("#") -> if (!dropping) out.append(raw).append('\n')
        else -> {
          if (!dropping) out.append(raw).append('\n')
          dropping = false
        }
      }
    }
    return out.toString().trimEnd('\n') + if (text.endsWith("\n")) "\n" else ""
  }

  fun parseMedia(text: String, baseUrl: String): Media {
    var target = 6.0
    var sequence = 0L
    var duration = 0.0
    var key: Key? = null
    var init: String? = null
    val segments = mutableListOf<Segment>()
    for (raw in text.lineSequence()) {
      val line = raw.trim()
      when {
        line.startsWith("#EXT-X-TARGETDURATION:") ->
          target = line.substringAfter(':').trim().toDoubleOrNull() ?: target
        line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
          sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0
        line.startsWith("#EXTINF:") ->
          duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
        line.startsWith("#EXT-X-KEY:") -> {
          val a = parseAttributes(line.removePrefix("#EXT-X-KEY:"))
          val method = a["METHOD"] ?: "NONE"
          key =
            if (method == "NONE") null
            else Key(method, resolve(baseUrl, a["URI"].orEmpty()), a["IV"]?.let(::hexIv))
        }
        line.startsWith("#EXT-X-MAP:") ->
          init =
            parseAttributes(line.removePrefix("#EXT-X-MAP:"))["URI"]?.let { resolve(baseUrl, it) }
        line.isEmpty() || line.startsWith("#") -> {}
        else -> segments += Segment(resolve(baseUrl, line), duration, sequence++, key)
      }
    }
    return Media(target, segments, "#EXT-X-ENDLIST" in text, init)
  }

  private fun hexIv(text: String): ByteArray? {
    val hex = text.removePrefix("0x").removePrefix("0X").padStart(32, '0')
    if (hex.length != 32) return null
    return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
  }

  /** The MIME type of an RFC 6381 codec string, such as `avc1.64001f` or `mp4a.40.2`. */
  fun codecMime(codec: String): String? {
    val c = codec.trim().lowercase()
    return when {
      c.startsWith("avc1") || c.startsWith("avc3") -> Mime.AVC
      c.startsWith("hvc1") ||
        c.startsWith("hev1") ||
        c.startsWith("dvh1") ||
        c.startsWith("dvhe") -> Mime.HEVC
      c.startsWith("vp09") || c == "vp9" -> Mime.VP9
      c.startsWith("vp8") -> Mime.VP8
      c.startsWith("av01") -> Mime.AV1
      c.startsWith("mp4v") -> Mime.MPEG4_VIDEO
      c == "mp4a.40.34" || c == "mp4a.6b" || c == "mp4a.69" || c == "mp3" -> Mime.MP3
      c.startsWith("mp4a") -> Mime.AAC
      c == "ac-3" -> Mime.AC3
      c == "ec-3" -> Mime.EAC3
      c == "opus" -> Mime.OPUS
      c == "flac" -> Mime.FLAC
      c.startsWith("dts") -> Mime.DTS
      else -> null
    }
  }
}

/** A DASH manifest: whether it is live, DRM-protected, and its representations' codecs. */
object DashManifest {
  data class Info(val live: Boolean, val drm: Boolean, val variants: List<HlsPlaylist.Variant>)

  private val REPRESENTATION =
    Regex("""<(Representation|AdaptationSet)\b([^>]*)>""", RegexOption.IGNORE_CASE)
  private val ATTRIBUTE = Regex("""([\w:]+)\s*=\s*"([^"]*)"""")

  fun parse(text: String): Info {
    val live = Regex("""\btype\s*=\s*"dynamic"""").containsMatchIn(text)
    val drm = "ContentProtection" in text
    var setCodecs: String? = null
    val variants = mutableListOf<HlsPlaylist.Variant>()
    for (m in REPRESENTATION.findAll(text)) {
      val attributes =
        ATTRIBUTE.findAll(m.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
      if (m.groupValues[1].equals("AdaptationSet", true)) {
        setCodecs = attributes["codecs"]
        continue
      }
      val codecs = attributes["codecs"] ?: setCodecs ?: continue
      variants +=
        HlsPlaylist.Variant(
          url = "",
          bandwidth = attributes["bandwidth"]?.toLongOrNull() ?: 0,
          width = attributes["width"]?.toIntOrNull() ?: 0,
          height = attributes["height"]?.toIntOrNull() ?: 0,
          codecs = codecs.split(',').map { it.trim() }.filter { it.isNotEmpty() },
        )
    }
    return Info(live, drm, variants)
  }
}

/** One channel of an IPTV M3U playlist. */
data class Channel(
  val name: String,
  val url: String,
  val group: String? = null,
  val logo: String? = null,
  /** Headers the origin wants (User-Agent, Referer, Cookie, …). */
  val headers: Map<String, String> = emptyMap(),
)

/**
 * IPTV M3U playlists, as Xtream panels, VLC and Kodi write them: `#EXTINF` with `tvg-*` and
 * `group-title` attributes, `#EXTGRP`, headers from `#EXTVLCOPT:http-user-agent=` /
 * `http-referrer=`, `#EXTHTTP:{json}`, `#KODIPROP:inputstream.adaptive.stream_headers=`, and the
 * Kodi `url|User-Agent=…&Referer=…` suffix.
 */
object M3uParser {
  fun parse(text: String, baseUrl: String? = null): List<Channel> {
    val channels = mutableListOf<Channel>()
    var name: String? = null
    var attributes: Map<String, String> = emptyMap()
    var group: String? = null
    val headers = linkedMapOf<String, String>()
    for (raw in text.lineSequence()) {
      val line = raw.trim().trimStart(BOM)
      when {
        line.startsWith("#EXTINF:", ignoreCase = true) -> {
          val body = line.substringAfter(':')
          val comma = firstUnquotedComma(body)
          name = if (comma >= 0) body.substring(comma + 1).trim() else null
          attributes = parseExtinfAttributes(if (comma >= 0) body.substring(0, comma) else body)
        }
        line.startsWith("#EXTGRP:", ignoreCase = true) -> group = line.substringAfter(':').trim()
        line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
          val option = line.substringAfter(':')
          val key = option.substringBefore('=').trim().lowercase()
          val value = option.substringAfter('=', "").trim()
          when (key) {
            "http-user-agent" -> headers["User-Agent"] = value
            "http-referrer",
            "http-referer" -> headers["Referer"] = value
            "http-origin" -> headers["Origin"] = value
            "http-cookie" -> headers["Cookie"] = value
          }
        }
        line.startsWith("#EXTHTTP:", ignoreCase = true) ->
          headers += jsonHeaders(line.substringAfter(':'))
        line.startsWith("#KODIPROP:", ignoreCase = true) -> {
          val prop = line.substringAfter(':')
          if (prop.substringBefore('=').trim().endsWith("stream_headers")) {
            headers += queryHeaders(prop.substringAfter('='))
          }
        }
        line.isEmpty() || line.startsWith("#") -> {}
        else -> {
          val (url, pipeHeaders) = splitPipe(line)
          channels +=
            Channel(
              name =
                name?.takeIf { it.isNotEmpty() }
                  ?: attributes["tvg-name"]
                  ?: url.substringAfterLast('/'),
              url = if (baseUrl != null && !url.contains("://")) resolve(baseUrl, url) else url,
              group = attributes["group-title"]?.takeIf { it.isNotEmpty() } ?: group,
              logo = attributes["tvg-logo"]?.takeIf { it.isNotEmpty() },
              headers =
                headers +
                  pipeHeaders +
                  listOfNotNull(attributes["user-agent"]?.let { "User-Agent" to it }),
            )
          name = null
          attributes = emptyMap()
          headers.clear()
        }
      }
    }
    return channels
  }

  /** `url|User-Agent=x&Referer=y`: Kodi's way of giving a URL its headers. */
  fun splitPipe(line: String): Pair<String, Map<String, String>> {
    val pipe = line.indexOf('|')
    if (pipe < 0) return line to emptyMap()
    return line.substring(0, pipe).trim() to queryHeaders(line.substring(pipe + 1))
  }

  private fun queryHeaders(query: String): Map<String, String> =
    query
      .split('&')
      .mapNotNull { pair ->
        val eq = pair.indexOf('=')
        if (eq <= 0) null
        else canonical(decode(pair.substring(0, eq))) to decode(pair.substring(eq + 1))
      }
      .toMap()

  private fun jsonHeaders(json: String): Map<String, String> =
    Regex(""""([^"]+)"\s*:\s*"((?:[^"\\]|\\.)*)"""").findAll(json).associate {
      canonical(it.groupValues[1]) to it.groupValues[2].replace("\\\"", "\"")
    }

  private fun canonical(name: String): String =
    when (name.trim().lowercase()) {
      "user-agent" -> "User-Agent"
      "referer",
      "referrer" -> "Referer"
      "cookie" -> "Cookie"
      "origin" -> "Origin"
      else -> name.trim()
    }

  private fun decode(s: String): String =
    try {
      java.net.URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
      s
    }

  private fun parseExtinfAttributes(text: String): Map<String, String> =
    Regex("""([\w-]+)\s*=\s*"([^"]*)"""").findAll(text).associate {
      it.groupValues[1].lowercase() to it.groupValues[2]
    }

  /** The comma between the attributes and the title, which may hold commas itself. */
  private fun firstUnquotedComma(text: String): Int {
    var quoted = false
    for ((i, c) in text.withIndex()) {
      if (c == '"') quoted = !quoted else if (c == ',' && !quoted) return i
    }
    return -1
  }
}
