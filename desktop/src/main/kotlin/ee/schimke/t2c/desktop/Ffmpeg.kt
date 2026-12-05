package ee.schimke.t2c.desktop

import ee.schimke.t2c.CastPlan
import ee.schimke.t2c.Mime
import ee.schimke.t2c.Negotiator
import ee.schimke.t2c.SourceInfo
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The ffmpeg and ffprobe the desktop app runs: `T2C_FFMPEG` / `T2C_FFPROBE`, else from the PATH.
 */
object Ffmpeg {
  val ffmpeg: String = System.getenv("T2C_FFMPEG") ?: "ffmpeg"
  val ffprobe: String = System.getenv("T2C_FFPROBE") ?: "ffprobe"

  /** Whether ffmpeg runs at all, so the window can say what to install. */
  val available: Boolean by lazy {
    runCatching { run(listOf(ffmpeg, "-hide_banner", "-version"), 10).first == 0 }
      .getOrDefault(false)
  }

  /** `-headers` for an HTTP input that needs them; must come before its `-i`. */
  fun headerArgs(headers: Map<String, String>): List<String> =
    if (headers.isEmpty()) emptyList()
    else listOf("-headers", headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" })

  /** Runs [command] to completion: its exit code and its standard output. */
  fun run(command: List<String>, timeoutSeconds: Long = 60): Pair<Int, String> {
    val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    // Read the output on the side: a process stalled on the network never closes it, and the
    // timeout has to apply all the same.
    val out = StringBuilder()
    val reader =
      Thread({ runCatching { out.append(process.inputStream.bufferedReader().readText()) } }, "out")
    reader.isDaemon = true
    reader.start()
    try {
      if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
        throw IOException("${command.first()} did not finish in $timeoutSeconds s")
      }
      reader.join(5_000)
      return process.exitValue() to out.toString()
    } catch (e: InterruptedException) {
      throw IOException("${command.first()} was interrupted", e)
    } finally {
      if (process.isAlive) process.destroyForcibly()
    }
  }

  // ---- Probing ----

  /** What ffprobe finds in [input] (a path or URL), in the same terms the Android probe uses. */
  fun probe(input: String, headers: Map<String, String> = emptyMap(), title: String): SourceInfo {
    val (code, out) =
      run(
        listOf(ffprobe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams") +
          headerArgs(headers) +
          input,
        timeoutSeconds = 60,
      )
    if (code != 0 || out.isBlank()) throw IOException("ffprobe could not read $title")
    return parseProbe(out, title, input)
  }

  /** The SourceInfo for ffprobe's JSON [json] of [input]. */
  fun parseProbe(json: String, title: String, input: String = ""): SourceInfo {
    val root = Json.parseToJsonElement(json) as JsonObject
    val streams = (root["streams"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val format = root["format"] as? JsonObject
    val video = streams.firstOrNull {
      it.str("codec_type") == "video" &&
        (it["disposition"] as? JsonObject)?.get("attached_pic")?.jsonPrimitive?.intOrNull != 1
    }
    val audio = streams.firstOrNull { it.str("codec_type") == "audio" }
    val videoMime = video?.str("codec_name")?.let(::videoMime)
    val audioMime = audio?.str("codec_name")?.let(::audioMime)
    val transfer = video?.str("color_transfer")
    val rotation =
      (video?.get("side_data_list") as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.get("rotation")?.jsonPrimitive?.intOrNull }
        ?.firstOrNull() ?: (video?.get("tags") as? JsonObject)?.str("rotate")?.toIntOrNull() ?: 0
    val durationSeconds = format?.str("duration")?.toDoubleOrNull()
    return SourceInfo(
      title = title,
      containerMime = containerMime(format?.str("format_name"), videoMime, audioMime, input),
      videoMime = videoMime,
      audioMime = audioMime,
      width = video?.get("width")?.jsonPrimitive?.intOrNull ?: 0,
      height = video?.get("height")?.jsonPrimitive?.intOrNull ?: 0,
      rotationDegrees = ((rotation % 360) + 360) % 360,
      frameRate =
        video?.str("avg_frame_rate")?.let(::rate) ?: video?.str("r_frame_rate")?.let(::rate),
      hdr = transfer == "smpte2084" || transfer == "arib-std-b67",
      durationMs = durationSeconds?.let { (it * 1000).toLong() },
    )
  }

  fun videoMime(codec: String): String =
    when (codec) {
      "h264" -> Mime.AVC
      "hevc" -> Mime.HEVC
      "vp8" -> Mime.VP8
      "vp9" -> Mime.VP9
      "av1" -> Mime.AV1
      "mpeg2video" -> Mime.MPEG2_VIDEO
      "mpeg4" -> Mime.MPEG4_VIDEO
      else -> "video/$codec"
    }

  fun audioMime(codec: String): String =
    when (codec) {
      "aac" -> Mime.AAC
      "mp3" -> Mime.MP3
      "mp2" -> Mime.MP2
      "mp1" -> Mime.MP1
      "opus" -> Mime.OPUS
      "vorbis" -> Mime.VORBIS
      "flac" -> Mime.FLAC
      "ac3" -> Mime.AC3
      "eac3" -> Mime.EAC3
      "dts" -> Mime.DTS
      else -> "audio/$codec"
    }

  /**
   * The container's MIME type. ffprobe names Matroska and WebM together, so WebM is told apart by
   * the file name or by holding only WebM's codecs.
   */
  fun containerMime(format: String?, video: String?, audio: String?, input: String): String? {
    val names = format?.split(',').orEmpty()
    return when {
      "mp4" in names || "mov" in names ->
        if (input.lowercase().substringBefore('?').endsWith(".mov")) "video/quicktime" else Mime.MP4
      "matroska" in names || "webm" in names -> {
        val webm = Mime.containerCodecs.getValue(Mime.WEBM)
        val onlyWebm = (video == null || video in webm) && (audio == null || audio in webm)
        if (input.lowercase().substringBefore('?').endsWith(".webm") || onlyWebm) Mime.WEBM
        else Mime.MATROSKA
      }
      "mpegts" in names -> Mime.TS
      "avi" in names -> "video/x-msvideo"
      "flv" in names -> "video/x-flv"
      names.isEmpty() -> null
      else -> "video/${names.first()}"
    }
  }

  private fun rate(text: String): Float? {
    val (num, den) =
      text
        .split('/')
        .map { it.toDoubleOrNull() ?: return null }
        .let { it[0] to it.getOrElse(1) { 1.0 } }
    return if (num > 0 && den > 0) (num / den).toFloat() else null
  }

  private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

  // ---- Encoders ----

  /** One way to encode a codec: the ffmpeg encoder and the options it takes for rate control. */
  data class Encoder(val name: String, val hardware: Boolean, val options: (Int) -> List<String>)

  private fun software(name: String, extra: List<String>) =
    Encoder(name, hardware = false) { bitrate ->
      listOf("-preset", "veryfast") + extra + rate(bitrate)
    }

  private fun rate(bitrate: Int) =
    listOf("-b:v", "$bitrate", "-maxrate", "${bitrate * 3 / 2}", "-bufsize", "${bitrate * 2}")

  /** Hardware first, in the order a machine is likely to have them; software last. */
  private fun candidates(mime: String): List<Encoder> {
    val prefix = if (mime == Mime.HEVC) "hevc" else "h264"
    val hw =
      listOf(
        Encoder("${prefix}_videotoolbox", true) { b -> rate(b) + listOf("-allow_sw", "0") },
        Encoder("${prefix}_nvenc", true) { b -> listOf("-preset", "p4", "-rc", "vbr") + rate(b) },
        Encoder("${prefix}_qsv", true) { b -> listOf("-preset", "faster") + rate(b) },
        Encoder("${prefix}_amf", true) { b -> listOf("-quality", "speed") + rate(b) },
        Encoder("${prefix}_mf", true) { b -> listOf("-hw_encoding", "1") + rate(b) },
      )
    val sw =
      if (mime == Mime.HEVC) software("libx265", listOf("-x265-params", "log-level=error"))
      else software("libx264", listOf("-profile:v", "high"))
    return hw + sw
  }

  private val chosen = mutableMapOf<String, Encoder>()

  /**
   * The fastest encoder for [mime] that works here: ffmpeg lists encoders it was built with, not
   * the ones this machine's GPU and drivers run, so each is tried on a few frames first.
   */
  @Synchronized
  fun encoderFor(mime: String): Encoder =
    chosen.getOrPut(mime) {
      val built = run(listOf(ffmpeg, "-hide_banner", "-encoders"), 20).second
      candidates(mime).firstOrNull { encoder ->
        Regex("""\s${Regex.escape(encoder.name)}\s""").containsMatchIn(built) &&
          (!encoder.hardware || works(encoder))
      } ?: throw IOException("This ffmpeg has no ${Negotiator.codecName(mime)} encoder")
    }

  private fun works(encoder: Encoder): Boolean = runCatching {
    run(
        listOf(
          ffmpeg,
          "-hide_banner",
          "-v",
          "error",
          "-f",
          "lavfi",
          "-i",
          "testsrc2=size=640x360:rate=30",
          "-frames:v",
          "10",
          "-pix_fmt",
          "yuv420p",
          "-c:v",
          encoder.name,
        ) + encoder.options(2_000_000) + listOf("-f", "null", "-"),
        30,
      )
      .first == 0
  }
    .getOrDefault(false)

  // ---- Transcoding ----

  /** Fragments of about this long, one keyframe each: the progressive HLS segments. */
  const val FRAGMENT_SECONDS = 2

  /** The ffmpeg command that writes [plan] for [info] from [input] to [output]. */
  fun transcodeCommand(
    input: String,
    info: SourceInfo,
    plan: CastPlan.Convert,
    output: File,
    encoder: Encoder?,
  ): List<String> = buildList {
    addAll(listOf(ffmpeg, "-hide_banner", "-nostdin", "-y", "-v", "error"))
    addAll(headerArgs(info.headers))
    addAll(listOf("-i", input, "-map", "0:v:0?", "-map", "0:a:0?", "-sn", "-dn"))
    val video = plan.videoMime
    if (video == null || encoder == null) {
      addAll(listOf("-c:v", "copy"))
    } else {
      val filters = buildList {
        if (plan.toneMapHdr) {
          add("zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709")
          add("tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv")
        }
        plan.shortSide?.let { side ->
          // Scale the short side, keeping the aspect ratio and even dimensions.
          if (info.width >= info.height) add("scale=-2:$side") else add("scale=$side:-2")
        }
        plan.frameRate?.let { add("fps=$it") }
        add("format=yuv420p")
      }
      addAll(listOf("-vf", filters.joinToString(",")))
      addAll(listOf("-c:v", encoder.name))
      addAll(encoder.options(Negotiator.videoBitrate(info, plan)))
      // A keyframe every fragment, so segments start on time and seeking lands near.
      addAll(listOf("-force_key_frames", "expr:gte(t,n_forced*$FRAGMENT_SECONDS)"))
      if (video == Mime.HEVC) addAll(listOf("-tag:v", "hvc1"))
    }
    if (plan.audioMime != null) addAll(listOf("-c:a", "aac", "-ac", "2", "-b:a", "160k"))
    else addAll(listOf("-c:a", "copy"))
    addAll(
      listOf(
        "-movflags",
        "+frag_keyframe+empty_moov+default_base_moof",
        // Passed-through video may have keyframes far apart: cut at the keyframes only.
        "-min_frag_duration",
        "${(FRAGMENT_SECONDS * 3 / 4.0 * 1_000_000).toLong()}",
        "-progress",
        "pipe:1",
        "-nostats",
        "-f",
        "mp4",
        output.absolutePath,
      ),
    )
  }

  /**
   * Writes [plan] to [output] as fragmented MP4, fragments on disk as they are encoded, with the
   * fastest working encoder. [onProgress] gets 0..1 when the duration is known.
   */
  suspend fun transcode(
    input: String,
    info: SourceInfo,
    plan: CastPlan.Convert,
    output: File,
    onProgress: (Float?) -> Unit,
  ) =
    withContext(Dispatchers.IO) {
      val encoder = plan.videoMime?.let(::encoderFor)
      output.parentFile?.mkdirs()
      val command = transcodeCommand(input, info, plan, output, encoder)
      val errors = File.createTempFile("ffmpeg", ".log")
      val process = ProcessBuilder(command).redirectError(errors).start()
      try {
        val duration = info.durationMs?.takeIf { it > 0 }
        process.inputStream.bufferedReader().useLines { lines ->
          for (line in lines) {
            if (!isActive) break
            val us = line.substringAfter("out_time_us=", "").toLongOrNull() ?: continue
            onProgress(duration?.let { (us / 1000f / it).coerceIn(0f, 1f) })
          }
        }
        currentCoroutineContext().ensureActive()
        val code = process.waitFor()
        if (code != 0) {
          val why = errors.readLines().lastOrNull { it.isNotBlank() } ?: "exit code $code"
          throw IOException("ffmpeg (${encoder?.name ?: "copy"}): $why")
        }
      } finally {
        if (process.isAlive) process.destroyForcibly()
        errors.delete()
      }
    }

  /**
   * A transport stream with its first audio converted to stereo AAC and its video as it is: [input]
   * goes through ffmpeg on the way to the relay, timestamps kept so the video stays in sync.
   */
  fun aacRelay(input: InputStream): InputStream =
    tsProcess(
      listOf("-fflags", "+genpts", "-f", "mpegts", "-i", "pipe:0"),
      convertAudio = true,
      input,
    )

  /**
   * A local file (such as an HLS presentation on disk) as one transport stream for the relay, the
   * video copied and the audio converted to AAC when [convertAudio].
   */
  fun tsFrom(path: String, convertAudio: Boolean): InputStream =
    tsProcess(listOf("-i", path), convertAudio, input = null)

  private fun tsProcess(
    inputArgs: List<String>,
    convertAudio: Boolean,
    input: InputStream?,
  ): InputStream {
    val command = buildList {
      addAll(listOf(ffmpeg, "-hide_banner", "-nostdin", "-v", "error"))
      addAll(inputArgs)
      addAll(listOf("-map", "0:v:0?", "-map", "0:a:0?", "-c:v", "copy"))
      if (convertAudio) addAll(listOf("-c:a", "aac", "-ac", "2", "-b:a", "160k"))
      else addAll(listOf("-c:a", "copy"))
      addAll(listOf("-copyts", "-muxdelay", "0", "-muxpreload", "0", "-f", "mpegts", "pipe:1"))
    }
    val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    if (input != null) {
      val pump =
        Thread(
          {
            try {
              process.outputStream.use { out -> input.copyTo(out, 188 * 64) }
            } catch (_: IOException) {
              // ffmpeg stopped, or the source closed: the output side sees the end.
            } finally {
              runCatching { input.close() }
            }
          },
          "ts-relay",
        )
      pump.isDaemon = true
      pump.start()
    } else {
      process.outputStream.close()
    }
    return object : java.io.FilterInputStream(process.inputStream) {
      override fun close() {
        // Kill ffmpeg before touching its pipes: Process.destroy() closes ffmpeg's input first,
        // which blocks behind the pump's write once ffmpeg, its output no longer read, stops
        // reading, and the process is never signalled. With ffmpeg gone the pump's write fails.
        process.toHandle().destroyForcibly()
        runCatching { input?.close() }
        super.close()
      }
    }
  }
}
