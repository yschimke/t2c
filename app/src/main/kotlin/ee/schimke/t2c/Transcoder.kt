package ee.schimke.t2c

import android.content.Context
import android.media.MediaCodecInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppFragmentedMp4Muxer
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Writes the MP4 a [CastPlan.Convert] describes, with Media3 Transformer, as fragmented MP4: each
 * 2-second fragment is on disk as soon as it is encoded, so [ProgressiveHls] can serve it while the
 * rest is still being written. Only the tracks the plan names are re-encoded; the others are
 * copied. Media3's default encoder setup already picks a hardware encoder and asks it to run as
 * fast as it can rather than in real time.
 */
@OptIn(UnstableApi::class)
class Transcoder(private val context: Context) {
  /** Runs on the main thread (Transformer's looper); [onProgress] gets 0..1 when it is known. */
  suspend fun convert(
    source: Uri,
    info: SourceInfo,
    plan: CastPlan.Convert,
    output: File,
    onProgress: (Float?) -> Unit,
  ): File = suspendCancellableCoroutine { cont ->
    val handler = Handler(Looper.getMainLooper())
    lateinit var poll: Runnable

    val builder =
      Transformer.Builder(context)
        // The muxer closes a fragment at the first keyframe past this, so it sits under the
        // keyframe interval: fragments then end on every keyframe, 2 s apart.
        .setMuxerFactory(InAppFragmentedMp4Muxer.Factory(MIN_FRAGMENT_MS))
        .setEncoderFactory(
          DefaultEncoderFactory.Builder(context)
            .apply {
              // Settings other than the defaults make Transformer encode the video
              // (videoNeedsEncoding), so they are only asked for when it is re-encoded anyway: a
              // remux, or an audio-only conversion, copies the video's samples.
              if (plan.reencodesVideo) {
                setRequestedVideoEncoderSettings(
                  VideoEncoderSettings.Builder()
                    .setBitrate(Negotiator.videoBitrate(info, plan))
                    .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    // A keyframe per fragment: segments start on time, and seeking lands near.
                    .setiFrameIntervalSeconds(FRAGMENT_MS / 1000f)
                    .build(),
                )
              }
            }
            .setEnableFallback(true)
            .build(),
        )
    if (info.headers.isNotEmpty()) builder.setAssetLoaderFactory(headerAwareLoader(info.headers))
    plan.videoMime?.let(builder::setVideoMimeType)
    plan.audioMime?.let(builder::setAudioMimeType)
    val transformer =
      builder
        .addListener(
          object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
              handler.removeCallbacks(poll)
              cont.resume(output)
            }

            override fun onError(
              composition: Composition,
              exportResult: ExportResult,
              exportException: ExportException,
            ) {
              handler.removeCallbacks(poll)
              output.delete()
              cont.resumeWithException(exportException)
            }
          },
        )
        .build()

    val videoEffects =
      buildList<Effect> {
        plan.frameRate?.let { add(FrameDropEffect.createDefaultFrameDropEffect(it.toFloat())) }
        plan.shortSide?.let { add(Presentation.createForShortSide(it)) }
        // Transformer copies video whose format already matches the target, so "Always
        // transcode" of H.264 to H.264 would change nothing: an effect that is never a no-op makes
        // it decode and encode.
        if (plan.videoMime != null && isEmpty()) add(ForceReencode)
      }
    val item =
      EditedMediaItem.Builder(MediaItem.fromUri(source))
        .setEffects(Effects(emptyList(), videoEffects))
        .build()
    val composition =
      Composition.Builder(
          EditedMediaItemSequence.Builder(
              buildSet {
                if (info.audioMime != null) add(C.TRACK_TYPE_AUDIO)
                if (info.videoMime != null) add(C.TRACK_TYPE_VIDEO)
              },
            )
            .addItem(item)
            .build(),
        )
        .apply {
          if (plan.toneMapHdr) {
            setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
          }
        }
        .build()

    output.parentFile?.mkdirs()
    output.delete()
    transformer.start(composition, output.absolutePath)

    val holder = ProgressHolder()
    poll = Runnable {
      val state = transformer.getProgress(holder)
      onProgress(
        if (state == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress / 100f else null,
      )
      handler.postDelayed(poll, 500)
    }
    handler.post(poll)

    cont.invokeOnCancellation {
      handler.post {
        handler.removeCallbacks(poll)
        transformer.cancel()
        output.delete()
      }
    }
  }

  /** Reads the source with the headers its playlist gave it (User-Agent, Referer, Cookie, …). */
  private fun headerAwareLoader(headers: Map<String, String>): DefaultAssetLoaderFactory {
    val http =
      DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setDefaultRequestProperties(headers)
    headers.entries
      .firstOrNull { it.key.equals("User-Agent", true) }
      ?.let { http.setUserAgent(it.value) }
    return DefaultAssetLoaderFactory(
      context,
      DefaultDecoderFactory.Builder(context).build(),
      Clock.DEFAULT,
      DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http)),
      DataSourceBitmapLoader(context),
    )
  }

  companion object {
    const val FRAGMENT_MS = 2000L
    /** The muxer's fragment duration: it closes a fragment at the first keyframe past this. */
    const val MIN_FRAGMENT_MS = FRAGMENT_MS * 3 / 4
  }
}

/** The identity transformation, but never reported as a no-op, so Transformer re-encodes. */
@OptIn(UnstableApi::class)
private object ForceReencode : GlEffect {
  private val identity = ScaleAndRotateTransformation.Builder().build()

  override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
    identity.toGlShaderProgram(context, useHdr)

  override fun isNoOp(inputWidth: Int, inputHeight: Int) = false
}
