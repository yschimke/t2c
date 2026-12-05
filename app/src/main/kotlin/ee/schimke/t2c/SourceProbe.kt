package ee.schimke.t2c

import android.content.ContentResolver
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap

/** Reads the container, tracks and size of a video with the platform's extractor. */
object SourceProbe {
  fun isRemote(uri: Uri) = uri.scheme == "http" || uri.scheme == "https"

  fun probe(
    context: Context,
    uri: Uri,
    intentType: String?,
    headers: Map<String, String> = emptyMap(),
  ): SourceInfo {
    val remote = isRemote(uri)
    var videoMime: String? = null
    var audioMime: String? = null
    var width = 0
    var height = 0
    var rotation = 0
    var frameRate: Float? = null
    var hdr = false
    var durationUs: Long? = null

    val extractor = MediaExtractor()
    try {
      if (remote) extractor.setDataSource(uri.toString(), headers)
      else extractor.setDataSource(context, uri, null)
      for (i in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(i)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
        if (format.containsKey(MediaFormat.KEY_DURATION)) {
          durationUs = maxOf(durationUs ?: 0, format.getLong(MediaFormat.KEY_DURATION))
        }
        if (mime.startsWith("video/") && videoMime == null) {
          videoMime = mime
          width = format.intOrNull(MediaFormat.KEY_WIDTH) ?: 0
          height = format.intOrNull(MediaFormat.KEY_HEIGHT) ?: 0
          rotation = format.intOrNull(MediaFormat.KEY_ROTATION) ?: 0
          frameRate = format.numberOrNull(MediaFormat.KEY_FRAME_RATE)
          val transfer = format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)
          hdr =
            transfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
              transfer == MediaFormat.COLOR_TRANSFER_HLG
        } else if (mime.startsWith("audio/") && audioMime == null) {
          audioMime = mime
        }
      }
    } finally {
      extractor.release()
    }

    val retriever = MediaMetadataRetriever()
    var container: String? = null
    try {
      if (remote) retriever.setDataSource(uri.toString(), headers)
      else retriever.setDataSource(context, uri)
      container = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
      if (frameRate == null) {
        frameRate =
          retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
            ?.toFloatOrNull()
      }
      if (durationUs == null) {
        durationUs =
          retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()
            ?.times(1000)
      }
    } catch (_: RuntimeException) {
      // Leave the container to the type the intent or the provider gave.
    } finally {
      retriever.release()
    }
    if (container == null || container == "application/octet-stream") {
      val providerType =
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) context.contentResolver.getType(uri)
        else null
      val extensionType =
        MimeTypeMap.getFileExtensionFromUrl(uri.toString())?.let {
          MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase())
        }
      container =
        listOf(intentType, providerType, extensionType).firstOrNull {
          it != null && it != "video/*" && it != "application/octet-stream"
        }
    }

    return SourceInfo(
      title = displayName(context, uri),
      containerMime = normalizeContainer(container),
      videoMime = videoMime,
      audioMime = audioMime,
      width = width,
      height = height,
      rotationDegrees = rotation,
      frameRate = frameRate,
      hdr = hdr,
      durationMs = durationUs?.div(1000),
      remote = remote,
      seekable = remote || isSeekable(context, uri),
    )
  }

  /**
   * The times of the video's keyframes: hopping from one to the next through the extractor's index,
   * or, where a seek doesn't move forward (Android's Matroska extractor seeks to the cue at or
   * before the time, whatever the mode), stepping through the samples to the next. Null when there
   * is no video, it can't be opened, or this takes longer than [budgetMs].
   */
  fun keyframeTimesUs(
    context: Context,
    uri: Uri,
    headers: Map<String, String> = emptyMap(),
    budgetMs: Long = 10_000,
  ): List<Long>? {
    val deadline = System.nanoTime() + budgetMs * 1_000_000
    val extractor = MediaExtractor()
    try {
      if (isRemote(uri)) extractor.setDataSource(uri.toString(), headers)
      else extractor.setDataSource(context, uri, null)
      val track =
        (0 until extractor.trackCount).firstOrNull {
          extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: return null
      extractor.selectTrack(track)
      extractor.seekTo(0, MediaExtractor.SEEK_TO_NEXT_SYNC)
      val times = mutableListOf<Long>()
      var time = extractor.sampleTime
      while (time >= 0) {
        if (System.nanoTime() > deadline) return null
        times += time
        extractor.seekTo(time + 1, MediaExtractor.SEEK_TO_NEXT_SYNC)
        if (extractor.sampleTime <= time) {
          // The seek went back: from this keyframe, step to the next one.
          extractor.seekTo(time, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
          while (
            extractor.advance() &&
              (extractor.sampleTime <= time ||
                extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC == 0)
          ) {
            if (System.nanoTime() > deadline) return null
          }
        }
        time = extractor.sampleTime
        if (time in 0..times.last()) break
      }
      return times
    } catch (_: Exception) {
      return null
    } finally {
      extractor.release()
    }
  }

  /** Opens the source for serving as it is; null when it is a pipe or has no known length. */
  fun openSeekable(context: Context, uri: Uri): ParcelFileDescriptor? {
    val pfd =
      try {
        context.contentResolver.openFileDescriptor(uri, "r")
      } catch (_: Exception) {
        null
      } ?: return null
    if (pfd.statSize <= 0) {
      pfd.close()
      return null
    }
    return pfd
  }

  private fun isSeekable(context: Context, uri: Uri): Boolean =
    openSeekable(context, uri)?.also { it.close() } != null

  fun displayName(context: Context, uri: Uri): String {
    if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
      try {
        context.contentResolver
          .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
          ?.use { c ->
            if (c.moveToFirst())
              c.getString(0)?.let {
                return it
              }
          }
      } catch (_: Exception) {}
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "Video"
  }

  private fun normalizeContainer(mime: String?): String? =
    when (mime?.lowercase()) {
      null -> null
      "video/x-m4v",
      "audio/mp4",
      "application/mp4" -> Mime.MP4
      "audio/webm" -> Mime.WEBM
      "video/mkv",
      "video/x-mkv" -> Mime.MATROSKA
      else -> mime.lowercase()
    }

  private fun MediaFormat.intOrNull(key: String): Int? =
    if (containsKey(key)) numberOrNull(key)?.toInt() else null

  /** Some extractors store frame rate as an int, some as a float. */
  private fun MediaFormat.numberOrNull(key: String): Float? {
    if (!containsKey(key)) return null
    return try {
      getInteger(key).toFloat()
    } catch (_: ClassCastException) {
      try {
        getFloat(key)
      } catch (_: ClassCastException) {
        null
      }
    }
  }
}
