package ee.schimke.t2c.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import ee.schimke.t2c.CastPlan
import ee.schimke.t2c.Negotiator
import ee.schimke.t2c.ReceiverCapabilities
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/**
 * Opens what it is given (a file, a stream URL, an M3U channel list) from the command line or the
 * system's "Open with", and casts it to the receiver used last.
 */
fun main(args: Array<String>) {
  val pipeline = DesktopPipeline()
  pipeline.start()
  args.firstOrNull()?.let { pipeline.open(it, autoCast = true) }
  installOpenHandlers(pipeline)
  application {
    Window(
      onCloseRequest = {
        pipeline.close()
        exitApplication()
      },
      title = "t2c",
      state = rememberWindowState(width = 720.dp, height = 640.dp),
    ) {
      MaterialTheme { Surface(Modifier.fillMaxSize()) { CastScreen(pipeline) } }
    }
  }
}

/** macOS hands files and URLs to a running app through these, not through the arguments. */
private fun installOpenHandlers(pipeline: DesktopPipeline) {
  if (!Desktop.isDesktopSupported()) return
  val desktop = Desktop.getDesktop()
  if (desktop.isSupported(Desktop.Action.APP_OPEN_FILE)) {
    desktop.setOpenFileHandler { event ->
      event.files.firstOrNull()?.let { pipeline.open(it.absolutePath, autoCast = true) }
    }
  }
  if (desktop.isSupported(Desktop.Action.APP_OPEN_URI)) {
    desktop.setOpenURIHandler { event -> pipeline.open(event.uri.toString(), autoCast = true) }
  }
}

@Composable
fun CastScreen(pipeline: DesktopPipeline) {
  val state by pipeline.state.collectAsState()
  var location by remember { mutableStateOf("") }
  Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    if (!Ffmpeg.available) {
      Text(
        "ffmpeg isn't installed: converting and relaying need it on the PATH (or T2C_FFMPEG).",
        color = MaterialTheme.colorScheme.error,
      )
    }
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      OutlinedTextField(
        value = location,
        onValueChange = { location = it },
        label = { Text("File, stream URL or M3U playlist") },
        singleLine = true,
        modifier = Modifier.weight(1f),
      )
      Button(onClick = { if (location.isNotBlank()) pipeline.open(location.trim()) }) {
        Text("Open")
      }
      OutlinedButton(
        onClick = {
          val dialog = FileDialog(null as Frame?, "Open a video", FileDialog.LOAD)
          dialog.isVisible = true
          val name = dialog.file
          if (name != null) {
            val path = File(dialog.directory, name).absolutePath
            location = path
            pipeline.open(path)
          }
        },
      ) {
        Text("Browse…")
      }
    }

    DevicePicker(state, pipeline)

    state.source?.let { source ->
      Text(source.title, style = MaterialTheme.typography.titleMedium)
      Text(
        listOfNotNull(
            Negotiator.containerName(source.containerMime),
            source.videoMime?.let {
              "${Negotiator.codecName(it)} ${source.width}×${source.height}"
            },
            source.audioMime?.let(Negotiator::codecName),
            if (source.live) "live" else null,
          )
          .joinToString(" · "),
        style = MaterialTheme.typography.bodyMedium,
      )
    }
    state.plan?.let { plan -> PlanSummary(plan, state.encoder) }

    Row(verticalAlignment = Alignment.CenterVertically) {
      Checkbox(state.forceConvert, onCheckedChange = pipeline::setForceConvert)
      Text("Always convert")
      Spacer(Modifier.weight(1f))
      ProfilePicker(state, pipeline)
    }

    Text(
      buildString {
        append(state.stage.name.lowercase().replaceFirstChar { it.uppercase() })
        state.relay?.let { append(" · ").append(it) }
        state.message?.let { append(" — ").append(it) }
      },
      color =
        if (state.stage == Stage.FAILED) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurface,
    )
    val progress = state.progress
    if (progress != null) {
      LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
    } else if (state.stage == Stage.CONVERTING || state.stage == Stage.PROBING) {
      LinearProgressIndicator(Modifier.fillMaxWidth())
    }

    if (state.mediaUrl != null) Controls(state, pipeline)

    if (state.channels.isNotEmpty()) {
      HorizontalDivider()
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(state.channelsTitle ?: "Channels", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = pipeline::clearChannels) { Text("Close list") }
      }
      LazyColumn(Modifier.weight(1f)) {
        items(state.channels) { channel ->
          Text(
            listOfNotNull(channel.group, channel.name).joinToString(" / "),
            Modifier.fillMaxWidth()
              .clickable { pipeline.playChannel(channel) }
              .padding(vertical = 6.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun DevicePicker(state: DesktopState, pipeline: DesktopPipeline) {
  var open by remember { mutableStateOf(false) }
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      state.device?.let { device ->
        "Casting to ${device.name}" + (state.detected?.let { " (${it.label})" } ?: "")
      } ?: if (state.devices.isEmpty()) "Looking for receivers…" else "Not connected",
    )
    Spacer(Modifier.weight(1f))
    if (state.device != null) {
      OutlinedButton(onClick = pipeline::disconnect) { Text("Disconnect") }
    }
    Column {
      Button(onClick = { open = true }, enabled = state.devices.isNotEmpty()) { Text("Receivers") }
      DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        state.devices.forEach { device ->
          DropdownMenuItem(
            text = { Text("${device.name} · ${device.model ?: "Cast"}") },
            onClick = {
              open = false
              pipeline.connect(device)
            },
          )
        }
      }
    }
  }
}

@Composable
private fun ProfilePicker(state: DesktopState, pipeline: DesktopPipeline) {
  var open by remember { mutableStateOf(false) }
  Column {
    TextButton(onClick = { open = true }) {
      Text("Receiver: " + (state.override?.label ?: "as detected"))
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
      DropdownMenuItem(
        text = { Text("As detected") },
        onClick = {
          open = false
          pipeline.setOverride(null)
        },
      )
      ReceiverCapabilities.choices.forEach { caps ->
        DropdownMenuItem(
          text = { Text(caps.label) },
          onClick = {
            open = false
            pipeline.setOverride(caps)
          },
        )
      }
    }
  }
}

/** What the plan does, in a line, and why. */
fun headline(plan: CastPlan, encoder: String?): String =
  when (plan) {
    is CastPlan.Direct -> "Plays as it is"
    is CastPlan.Stream -> if (plan.proxied) "Streams through this computer" else "Streams directly"
    is CastPlan.Relay -> if (plan.convertAudio) "Relays live, audio to AAC" else "Relays live"
    is CastPlan.Convert ->
      if (plan.isRemux) "Remuxes to MP4"
      else
        "Converts to " +
          listOfNotNull(
              plan.videoMime?.let(Negotiator::codecName),
              plan.shortSide?.let { "${it}p" },
              plan.audioMime?.let(Negotiator::codecName),
            )
            .joinToString(" ") +
          (encoder?.let { " with $it" } ?: "")
    is CastPlan.Unsupported -> "Can't cast this"
  }

@Composable
private fun PlanSummary(plan: CastPlan, encoder: String?) {
  Column {
    Text(headline(plan, encoder), style = MaterialTheme.typography.titleSmall)
    plan.reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
  }
}

@Composable
private fun Controls(state: DesktopState, pipeline: DesktopPipeline) {
  Column {
    if (state.durationMs > 0) {
      Slider(
        value = state.positionMs.toFloat().coerceIn(0f, state.durationMs.toFloat()),
        onValueChange = { pipeline.seekTo(it.toLong()) },
        valueRange = 0f..state.durationMs.toFloat(),
      )
      Text(
        "${time(state.positionMs)} / ${time(state.durationMs)}",
        style = MaterialTheme.typography.bodySmall,
      )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(onClick = pipeline::togglePlayPause) {
        Text(if (state.stage == Stage.PLAYING) "Pause" else "Play")
      }
      OutlinedButton(onClick = pipeline::stop) { Text("Stop") }
      OutlinedButton(onClick = pipeline::startCast) { Text("Restart") }
    }
  }
}

private fun time(ms: Long): String {
  val s = ms / 1000
  return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
  else "%d:%02d".format(s / 60, s % 60)
}
