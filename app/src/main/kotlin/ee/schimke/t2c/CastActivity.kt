package ee.schimke.t2c

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.framework.CastContext
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * The screen an "Open with" lands on: the video, the cast devices on the network, what the chosen
 * one gets (as it is, remuxed or transcoded) and remote controls.
 */
class CastActivity : ComponentActivity() {
  private val routes = mutableStateListOf<MediaRouter.RouteInfo>()
  private var castError by mutableStateOf<String?>(null)
  private var selector: MediaRouteSelector? = null
  private val router by lazy { MediaRouter.getInstance(this) }
  private val prefs by lazy { getSharedPreferences("t2c", MODE_PRIVATE) }
  private val handler = Handler(Looper.getMainLooper())
  private var autoCast by mutableStateOf(true)

  /** Until when an "Open with" still waits to cast to the default device, or 0. */
  private var autoCastUntil = 0L
  private var autoCastPending = false

  private val routerCallback =
    object : MediaRouter.Callback() {
      override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()

      override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()

      override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()

      override fun onRouteSelected(
        router: MediaRouter,
        route: MediaRouter.RouteInfo,
        reason: Int,
      ) {
        // The device last cast to is the default for the next "Open with".
        val selector = selector
        if (!route.isDefault && selector != null && route.matchesSelector(selector)) {
          prefs
            .edit()
            .putString(LAST_ROUTE_ID, route.id)
            .putString(LAST_ROUTE_NAME, route.name)
            .apply()
        }
        refresh()
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    installSplashScreen()
    super.onCreate(savedInstanceState)
    CastPipeline.init(this)
    autoCast = prefs.getBoolean(AUTO_CAST, true)
    // Cast starts once local network access is answered: a media router registered before the grant
    // gets no network routes from the system, and keeps getting none after it, so the device list
    // would stay empty until the process restarted.
    val wanted = missingPermissions()
    if (wanted.isEmpty()) startCast() else permissionRequest.launch(wanted)
    handle(intent)
    setContent { MaterialTheme { Surface { Screen() } } }
  }

  private val permissionRequest =
    registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startCast() }

  private fun missingPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    if (Build.VERSION.SDK_INT >= 37) add(LOCAL_NETWORK)
  }
    .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    .toTypedArray()

  private fun startCast() {
    CastContext.getSharedInstance(this, Executors.newSingleThreadExecutor())
      .addOnSuccessListener(this) { cast ->
        CastPipeline.attach(cast)
        selector = cast.mergedSelector
        startDiscovery()
        armAutoCast()
      }
      .addOnFailureListener(this) { e ->
        castError = "Cast is not available on this phone (Google Play services): ${e.message}"
      }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    // Kept, so a recreated activity (a rotation) doesn't reopen the previous video.
    setIntent(intent)
    handle(intent)
  }

  override fun onStart() {
    super.onStart()
    startDiscovery()
  }

  override fun onStop() {
    if (selector != null) router.removeCallback(routerCallback)
    super.onStop()
  }

  override fun onDestroy() {
    handler.removeCallbacksAndMessages(null)
    super.onDestroy()
  }

  private fun startDiscovery() {
    val selector = selector ?: return
    router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
    refresh()
  }

  private fun refresh() {
    val selector = selector ?: return
    routes.clear()
    routes +=
      router.routes.filter {
        !it.isDefault && !it.isBluetooth && it.isEnabled && it.matchesSelector(selector)
      }
    castToDefault(alone = false)
  }

  private fun handle(intent: Intent?) {
    if (intent != null) {
      Log.i(
        TAG,
        "Intent ${intent.action} data=${LogRedaction.url(intent.dataString)} type=${intent.type} " +
          "from=$referrer flags=0x${Integer.toHexString(intent.flags)} " +
          "extras=${intent.extras?.keySet()} " +
          "text=${LogRedaction.text(intent.getStringExtra(Intent.EXTRA_TEXT))}",
      )
    }
    val (uri, type) = sourceOf(intent) ?: return
    // Another app's player hand-off: its title, and the headers its provider wants.
    CastPipeline.setSource(uri, type, PlayerExtras.headers(intent!!), PlayerExtras.title(intent))
    if (autoCast) {
      autoCastPending = true
      armAutoCast()
    }
  }

  /**
   * Opened as another app's player: casts to the default device without asking, and the pipeline
   * starts by itself once a session is up. The wait starts once Cast is up (after the permission
   * prompt), so time spent answering it doesn't use up the discovery window.
   */
  private fun armAutoCast() {
    if (!autoCastPending || selector == null) return
    autoCastPending = false
    autoCastUntil = SystemClock.elapsedRealtime() + AUTO_CAST_WAIT_MS
    castToDefault(alone = false)
    handler.postDelayed({ castToDefault(alone = true) }, 3_000)
    handler.postDelayed({ castToDefault(alone = true) }, 8_000)
  }

  /**
   * Connects to the default cast device while an "Open with" waits for one: the one already
   * connected, else the one cast to last, else, once discovery has had a few seconds ([alone]), the
   * only one on the network. With several and none used before, the list is left to the user.
   */
  private fun castToDefault(alone: Boolean) {
    if (autoCastUntil == 0L) return
    if (SystemClock.elapsedRealtime() > autoCastUntil) {
      autoCastUntil = 0
      return
    }
    val selector = selector ?: return
    val selected = router.selectedRoute
    if (
      CastPipeline.state.value.deviceName != null ||
        (!selected.isDefault && selected.matchesSelector(selector))
    ) {
      autoCastUntil = 0
      return
    }
    val lastId = prefs.getString(LAST_ROUTE_ID, null)
    val lastName = prefs.getString(LAST_ROUTE_NAME, null)
    val target =
      routes.firstOrNull { it.id == lastId }
        ?: routes.firstOrNull { it.name == lastName }
        ?: routes.singleOrNull()?.takeIf { alone }
        ?: return
    autoCastUntil = 0
    router.selectRoute(target)
  }

  @Suppress("DEPRECATION")
  private fun sourceOf(intent: Intent?): Pair<Uri, String?>? {
    intent ?: return null
    return when (intent.action) {
      Intent.ACTION_VIEW -> intent.data?.let { it to intent.type }
      Intent.ACTION_SEND ->
        (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: intent.clipData?.getItemAt(0)?.uri)
          ?.let { it to intent.type }
          ?: intent.getStringExtra(Intent.EXTRA_TEXT)?.let(::linkIn)?.let { Uri.parse(it) to null }
      else -> null
    }
  }

  /** The first stream link in shared text: a browser or chat app shares a page's text with it. */
  private fun linkIn(text: String): String? =
    Regex("""(https?|udp|rtp|rtsp|rtmp)://\S+""").find(text)?.value?.trimEnd('.', ',', ')', '"')

  @Composable
  private fun Screen() {
    val state by CastPipeline.state.collectAsState()
    val pick =
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) CastPipeline.setSource(uri, null)
      }

    var filter by remember { mutableStateOf("") }
    val channels =
      remember(state.channels, filter) {
        if (filter.isBlank()) state.channels
        else
          state.channels.filter {
            it.name.contains(filter, ignoreCase = true) ||
              it.group?.contains(filter, ignoreCase = true) == true
          }
      }
    LazyColumn(
      Modifier.fillMaxSize().safeDrawingPadding(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item { Text("t2c", style = MaterialTheme.typography.headlineMedium) }
      castError?.let { error -> item { Text(error, color = MaterialTheme.colorScheme.error) } }
      item { SourceCard(state) { pick.launch(arrayOf("*/*")) } }
      item { DeviceCard(state) }
      state.plan?.let { plan -> item { PlanCard(state, plan) } }
      item { StatusCard(state) }
      if (state.channels.isNotEmpty()) {
        item {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
              "${state.channelsTitle ?: "Channels"} · ${state.channels.size}",
              Modifier.weight(1f),
              style = MaterialTheme.typography.titleMedium,
            )
            TextButton(onClick = CastPipeline::clearChannels) { Text("Close") }
          }
        }
        item {
          OutlinedTextField(
            value = filter,
            onValueChange = { filter = it },
            label = { Text("Search channels or groups") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )
        }
        items(channels) { channel ->
          val playing =
            state.source?.url == channel.url || state.sourceUri?.toString() == channel.url
          Card(
            onClick = { CastPipeline.playChannel(channel) },
            modifier = Modifier.fillMaxWidth(),
          ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
              Text(
                channel.name,
                style = MaterialTheme.typography.bodyLarge,
                color =
                  if (playing) MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.onSurface,
              )
              channel.group?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
          }
        }
      }
    }
  }

  @Composable
  private fun SourceCard(state: UiState, onPick: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Source", style = MaterialTheme.typography.titleMedium)
        val source = state.source
        when {
          state.stage == Stage.PROBING -> Text("Reading ${state.sourceUri?.lastPathSegment}…")
          source == null ->
            Text(
              "Open a video or IPTV stream from another app with t2c, paste a stream or " +
                "playlist URL, or pick a file.",
            )
          else -> {
            Text(source.title, style = MaterialTheme.typography.bodyLarge)
            Text(describe(source), style = MaterialTheme.typography.bodyMedium)
          }
        }
        var link by remember { mutableStateOf("") }
        OutlinedTextField(
          value = link,
          onValueChange = { link = it },
          label = { Text("Stream or playlist URL") },
          placeholder = { Text("https://…/playlist.m3u, .m3u8, .ts, udp://@239…") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Button(
            onClick = {
              val (url, headers) = M3uParser.splitPipe(link.trim())
              CastPipeline.setSource(Uri.parse(url), null, headers)
            },
            enabled = link.isNotBlank(),
          ) {
            Text("Open")
          }
          OutlinedButton(onClick = onPick) { Text("Pick a file") }
        }
      }
    }
  }

  @Composable
  private fun DeviceCard(state: UiState) {
    Card(Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Cast device", style = MaterialTheme.typography.titleMedium)
        if (state.deviceName != null) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(state.deviceName, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            TextButton(onClick = CastPipeline::disconnect) { Text("Disconnect") }
          }
          state.detected?.let { Text("Detected: ${it.label}") }
          ProfilePicker(state)
          AutoCastSwitch()
        } else if (routes.isEmpty()) {
          // Discovery answers within a few seconds; after that, say what usually stops it.
          var searchedLong by remember { mutableStateOf(false) }
          LaunchedEffect(Unit) {
            delay(NO_DEVICES_HINT_MS)
            searchedLong = true
          }
          Text(
            if (searchedLong)
              "No cast devices found. The phone and the cast device need to be on the same " +
                "Wi-Fi network."
            else "Looking for cast devices on this network…",
          )
        } else {
          routes.forEach { route ->
            OutlinedButton(onClick = { router.selectRoute(route) }, Modifier.fillMaxWidth()) {
              Text(route.name)
            }
          }
          AutoCastSwitch()
        }
      }
    }
  }

  @Composable
  private fun AutoCastSwitch() {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Cast to the last device when another app opens a video", Modifier.weight(1f))
      Switch(
        checked = autoCast,
        onCheckedChange = {
          autoCast = it
          prefs.edit().putBoolean(AUTO_CAST, it).apply()
        },
      )
    }
  }

  @Composable
  private fun ProfilePicker(state: UiState) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Decodes", Modifier.weight(1f))
      TextButton(onClick = { open = true }) { Text(state.override?.label ?: "As detected") }
      DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(
          text = { Text("As detected") },
          onClick = {
            open = false
            CastPipeline.setOverride(null)
          },
        )
        ReceiverCapabilities.choices.forEach { caps ->
          DropdownMenuItem(
            text = { Text(caps.label) },
            onClick = {
              open = false
              CastPipeline.setOverride(caps)
            },
          )
        }
      }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Always transcode", Modifier.weight(1f))
      Switch(checked = state.forceConvert, onCheckedChange = CastPipeline::setForceConvert)
    }
  }

  @Composable
  private fun PlanCard(state: UiState, plan: CastPlan) {
    Card(Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val title =
          when (plan) {
            is CastPlan.Direct -> "Plays as it is"
            is CastPlan.Convert ->
              if (plan.isRemux) "Remux to MP4" else "Transcode to ${target(plan, state.source)}"
            is CastPlan.Stream ->
              if (plan.proxied) "Stream through this phone" else "Stream from its origin"
            is CastPlan.Relay ->
              if (plan.convertAudio) "Re-cut into HLS, audio to AAC" else "Re-cut into HLS"
            is CastPlan.Unsupported -> "Cannot cast"
          }
        Text(title, style = MaterialTheme.typography.titleMedium)
        plan.reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
      }
    }
  }

  @Composable
  private fun StatusCard(state: UiState) {
    if (state.deviceName == null && state.stage != Stage.FAILED) return
    Card(Modifier.fillMaxWidth()) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val status =
          when (state.stage) {
            Stage.IDLE -> if (state.source == null) "Waiting for a video" else "Ready"
            Stage.PROBING -> "Reading the source"
            Stage.RELAYING -> "Starting the stream: ${state.relay ?: "…"}"
            Stage.CONVERTING ->
              "Converting" + (state.progress?.let { " ${(it * 100).roundToInt()}%" } ?: "…")
            Stage.LOADING -> "Sending to ${state.deviceName}"
            Stage.BUFFERING -> "Buffering"
            Stage.PLAYING ->
              "Playing on ${state.deviceName}" +
                (state.relay?.let { " · $it" } ?: "") +
                (state.progress?.let { " · transcoded ${(it * 100).roundToInt()}%" } ?: "")
            Stage.PAUSED -> "Paused"
            Stage.ENDED -> "Finished"
            Stage.FAILED -> state.message ?: "Failed"
          }
        Text(
          status,
          color =
            if (state.stage == Stage.FAILED) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurface,
        )
        if (state.stage == Stage.CONVERTING || state.stage == Stage.RELAYING) {
          val progress = state.progress
          if (progress != null) {
            LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
          } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
          }
        }
        val playing = state.stage in setOf(Stage.PLAYING, Stage.PAUSED, Stage.BUFFERING)
        val live = state.source?.live == true || state.plan is CastPlan.Relay
        if (playing && live) Text("● LIVE", color = MaterialTheme.colorScheme.error)
        if (playing && !live && state.durationMs > 0) {
          var dragging by remember { mutableStateOf<Float?>(null) }
          Slider(
            value = dragging ?: state.positionMs.toFloat(),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
              dragging?.let { CastPipeline.seekTo(it.toLong()) }
              dragging = null
            },
            valueRange = 0f..state.durationMs.toFloat(),
          )
          Text("${time(state.positionMs)} / ${time(state.durationMs)}")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (playing) {
            Button(onClick = CastPipeline::togglePlayPause) {
              Text(if (state.stage == Stage.PAUSED) "Play" else "Pause")
            }
          }
          if (state.stage != Stage.IDLE && state.stage != Stage.FAILED) {
            OutlinedButton(onClick = CastPipeline::stop) { Text("Stop") }
          } else if (state.deviceName != null && state.source != null) {
            Button(onClick = CastPipeline::start) { Text("Cast") }
          }
        }
      }
    }
  }

  private fun describe(source: SourceInfo): String = buildString {
    append(
      when (source.kind) {
        SourceKind.HLS ->
          "HLS" + if (source.segmentFormat == SegmentFormat.FMP4) " (fMP4)" else " (TS)"
        SourceKind.DASH -> "DASH"
        SourceKind.TS_STREAM -> "MPEG-TS stream"
        SourceKind.FILE -> Negotiator.containerName(source.containerMime)
      },
    )
    if (source.live) append(" · live")
    if (source.variants.size > 1) append(" · ${source.variants.size} renditions")
    source.videoMime?.let {
      append(" · ${Negotiator.codecName(it)}")
      val upright = source.rotationDegrees % 180 == 0
      val w = if (upright) source.width else source.height
      val h = if (upright) source.height else source.width
      if (w > 0 && h > 0) append(" ${w}×$h")
      source.frameRate?.let { fps -> append(" ${fps.roundToInt()} fps") }
      if (source.hdr) append(" HDR")
    }
    source.audioMime?.let { append(" · ${Negotiator.codecName(it)}") }
    source.durationMs?.let { append(" · ${time(it)}") }
  }

  private fun target(plan: CastPlan.Convert, source: SourceInfo?): String {
    val video = plan.videoMime ?: source?.videoMime
    val parts = mutableListOf(Negotiator.codecName(video))
    plan.shortSide?.let { parts += "${it}p" }
    plan.frameRate?.let { parts += "$it fps" }
    if (plan.toneMapHdr) parts += "SDR"
    parts += Negotiator.codecName(plan.audioMime ?: source?.audioMime)
    return parts.joinToString(" · ")
  }

  private companion object {
    const val TAG = "CastActivity"
    const val AUTO_CAST = "auto_cast"
    const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    const val LAST_ROUTE_ID = "last_route_id"
    const val LAST_ROUTE_NAME = "last_route_name"
    const val AUTO_CAST_WAIT_MS = 15_000L
    const val NO_DEVICES_HINT_MS = 10_000L
  }

  private fun time(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
  }
}
