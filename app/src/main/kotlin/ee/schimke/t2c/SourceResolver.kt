package ee.schimke.t2c

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.IOException

/** [StreamResolver] on Android: content URIs, and MediaExtractor for files. */
class SourceResolver(private val context: Context, multicastLock: () -> AutoCloseable?) :
  StreamResolver(multicastLock, context.cacheDir) {
  fun resolve(uri: Uri, intentType: String?, headers: Map<String, String>, title: String?) =
    resolve(uri.toString(), intentType, headers, title)

  override fun probeProgressive(url: String, intentType: String?, headers: Map<String, String>) =
    SourceProbe.probe(context, Uri.parse(url), intentType, headers)

  override fun resolveLocal(location: String, intentType: String?, title: String?): Resolved {
    val uri = Uri.parse(location)
    val name = SourceProbe.displayName(context, uri)
    val type = intentType?.lowercase().orEmpty()
    val looksLikePlaylist =
      "mpegurl" in type || name.lowercase().let { it.endsWith(".m3u") || it.endsWith(".m3u8") }
    val head =
      context.contentResolver.openInputStream(uri)?.use { it.readNBytesCompat(16) } ?: ByteArray(0)
    if (looksLikePlaylist || String(head, Charsets.UTF_8).trimStart(BOM).startsWith("#EXTM3U")) {
      val text =
        context.contentResolver.openInputStream(uri)?.use {
          String(it.readNBytesCompat(16 * 1024 * 1024), Charsets.UTF_8)
        } ?: throw IOException("Could not read $name")
      return channelsIn(text, name, headerRequired = !looksLikePlaylist)
        ?: throw IOException("$name isn't a channel list")
    }
    return Resolved.Source(SourceProbe.probe(context, uri, intentType).copy(title = title ?: name))
  }

  override fun probeFmp4File(file: File): Pair<String?, String?> {
    val extractor = MediaExtractor()
    try {
      extractor.setDataSource(file.absolutePath)
      var video: String? = null
      var audio: String? = null
      for (i in 0 until extractor.trackCount) {
        val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/") && video == null) video = mime
        if (mime.startsWith("audio/") && audio == null) audio = mime
      }
      return video to audio
    } finally {
      extractor.release()
    }
  }
}
