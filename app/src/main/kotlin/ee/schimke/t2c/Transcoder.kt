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
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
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
        .setMuxerFactory(InAppFragmentedMp4Muxer.Factory(FRAGMENT_MS * 3 / 4))
        .setEncoderFactory(
          DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
              VideoEncoderSettings.Builder()
                .setBitrate(Negotiator.videoBitrate(info, plan))
                .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                // A keyframe per fragment: segments start on time, and seeking lands near.
                .setiFrameIntervalSeconds(FRAGMENT_MS / 1000f)
                .build(),
            )
            .setEnableFallback(true)
            .build(),
        )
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

  companion object {
    const val FRAGMENT_MS = 2000L
  }
}
