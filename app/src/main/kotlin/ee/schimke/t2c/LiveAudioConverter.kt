package ee.schimke.t2c

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Whether this phone has a decoder for [mime] (MP2, AC-3 and E-AC-3 decoders vary by maker). */
object PhoneCodecs {
  private val decoders: Set<String> by lazy {
    MediaCodecList(MediaCodecList.REGULAR_CODECS)
      .codecInfos
      .filter { !it.isEncoder }
      .flatMap { it.supportedTypes.map(String::lowercase) }
      .toSet()
  }

  fun canDecode(mime: String) = mime.lowercase() in decoders
}

/**
 * Converts a live stream's audio, frame by frame, to stereo AAC-LC in ADTS: MediaCodec decodes the
 * source codec to PCM, any channels past two are folded down, and MediaCodec encodes AAC. Each PES
 * in gives the AAC encoded so far, stamped from the source's own PTS, so it stays in sync with the
 * video it travels with.
 */
class LiveAudioConverter(private val mime: String) : AudioConverter {
  private var decoder: MediaCodec? = null
  private var encoder: MediaCodec? = null
  private var sampleRate = 48000
  private var outChannels = 2
  private var inChannels = 2
  private val info = MediaCodec.BufferInfo()

  override fun convert(pts: Long?, payload: ByteArray): List<Pair<Long, ByteArray>> {
    val frames = Ts.audioFrames(mime, payload)
    if (frames.isEmpty()) return drain()
    val decoder = decoder ?: start(frames.first())
    var us = (pts ?: 0L) * 1000 / 90
    for (frame in frames) {
      val index = decoder.dequeueInputBuffer(10_000)
      if (index < 0) break // The decoder is behind: drop this frame rather than stall the video.
      val buffer = decoder.getInputBuffer(index)!!
      buffer.clear()
      buffer.put(payload, frame.offset, minOf(frame.length, buffer.remaining()))
      decoder.queueInputBuffer(index, 0, buffer.position(), us, 0)
      us += frame.samples * 1_000_000L / frame.sampleRate
      pump()
    }
    pump()
    return drain()
  }

  private fun start(first: Ts.AudioFrame): MediaCodec {
    sampleRate = first.sampleRate
    val format = MediaFormat.createAudioFormat(mime, first.sampleRate, first.channels)
    format.setInteger("max-output-channel-count", 2)
    return MediaCodec.createDecoderByType(mime).also {
      it.configure(format, null, null, 0)
      it.start()
      decoder = it
    }
  }

  private fun startEncoder() {
    val format = MediaFormat.createAudioFormat(Mime.AAC, sampleRate, outChannels)
    format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
    format.setInteger(MediaFormat.KEY_BIT_RATE, if (outChannels == 1) 96_000 else 160_000)
    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
    encoder =
      MediaCodec.createEncoderByType(Mime.AAC).also {
        it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        it.start()
      }
  }

  /** Moves decoded PCM into the encoder. */
  private fun pump() {
    val decoder = decoder ?: return
    while (true) {
      val index = decoder.dequeueOutputBuffer(info, 0)
      when {
        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
          val format = decoder.outputFormat
          sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
          inChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
          outChannels = minOf(inChannels, 2)
          encoder?.let {
            it.stop()
            it.release()
          }
          startEncoder()
        }
        index >= 0 -> {
          val pcm = decoder.getOutputBuffer(index)!!
          pcm.position(info.offset)
          pcm.limit(info.offset + info.size)
          val samples = downmix(pcm.slice().order(ByteOrder.nativeOrder()))
          val time = info.presentationTimeUs
          decoder.releaseOutputBuffer(index, false)
          if (encoder == null) {
            outChannels = minOf(inChannels, 2)
            startEncoder()
          }
          encode(samples, time)
        }
        else -> return
      }
    }
  }

  private fun encode(pcm: ByteArray, timeUs: Long) {
    val encoder = encoder ?: return
    var at = 0
    val bytesPerSecond = sampleRate * outChannels * 2
    while (at < pcm.size) {
      val index = encoder.dequeueInputBuffer(10_000)
      if (index < 0) return
      val buffer = encoder.getInputBuffer(index)!!
      buffer.clear()
      val n = minOf(buffer.remaining(), pcm.size - at)
      buffer.put(pcm, at, n)
      encoder.queueInputBuffer(index, 0, n, timeUs + at * 1_000_000L / bytesPerSecond, 0)
      at += n
    }
  }

  /** 16-bit PCM to at most two channels: L = FL + 0.7 (C + SL), R = FR + 0.7 (C + SR). */
  private fun downmix(pcm: ByteBuffer): ByteArray {
    val shorts = pcm.asShortBuffer()
    if (inChannels <= 2) {
      val out = ByteBuffer.allocate(shorts.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
      while (shorts.hasRemaining()) out.putShort(shorts.get())
      return out.array()
    }
    val frames = shorts.remaining() / inChannels
    val out = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
    val ch = ShortArray(inChannels)
    repeat(frames) {
      shorts.get(ch)
      val c = if (inChannels > 2) ch[2] * 0.7 else 0.0
      val sl = if (inChannels > 4) ch[4] * 0.7 else 0.0
      val sr = if (inChannels > 5) ch[5] * 0.7 else sl
      out.putShort(clip((ch[0] + c + sl) * 0.6))
      out.putShort(clip((ch[1] + c + sr) * 0.6))
    }
    return out.array()
  }

  private fun clip(v: Double): Short = v.coerceIn(-32768.0, 32767.0).toInt().toShort()

  /** The AAC the encoder has ready, one PES per frame. */
  private fun drain(): List<Pair<Long, ByteArray>> {
    val encoder = encoder ?: return emptyList()
    val out = mutableListOf<Pair<Long, ByteArray>>()
    while (true) {
      val index = encoder.dequeueOutputBuffer(info, 0)
      if (index < 0) {
        if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break else continue
      }
      val buffer = encoder.getOutputBuffer(index)!!
      if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
        val frame = ByteArrayOutputStream(info.size + 7)
        frame.write(Ts.adtsHeader(info.size, sampleRate, outChannels))
        val bytes = ByteArray(info.size)
        buffer.position(info.offset)
        buffer.get(bytes)
        frame.write(bytes)
        out += (info.presentationTimeUs * 90 / 1000) to frame.toByteArray()
      }
      encoder.releaseOutputBuffer(index, false)
    }
    return out
  }

  override fun close() {
    listOfNotNull(decoder, encoder).forEach {
      runCatching { it.stop() }
      it.release()
    }
    decoder = null
    encoder = null
  }
}
