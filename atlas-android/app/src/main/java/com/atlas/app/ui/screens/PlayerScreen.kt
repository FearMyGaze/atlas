package com.atlas.app.ui.screens

import com.atlas.app.tr

import android.net.Uri
import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.atlas.app.AtlasViewModel
import com.atlas.app.R
import com.atlas.app.data.AtlasDataSourceFactory
import com.atlas.app.data.AtlasProgressiveMediaExtractorFactory
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.PreparedPlayback
import com.atlas.app.data.formatBytes
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.PasswordField
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

private const val SEEK_SETTLE_TOLERANCE_MS = 4_000L

private fun formatClock(ms: Long): String {
  val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
  val hours = totalSeconds / 3600L
  val minutes = (totalSeconds % 3600L) / 60L
  val seconds = totalSeconds % 60L
  return if (hours > 0) {
    String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
  } else {
    String.format(Locale.US, "%d:%02d", minutes, seconds)
  }
}

@Composable
fun PlayerScreen(
  vm: AtlasViewModel,
  request: PlaybackRequest,
  onBack: () -> Unit,
) {
  val load by vm.playback.collectAsState()
  var passphrase by remember { mutableStateOf("") }

  LaunchedEffect(request) {
    vm.preparePlayback(request)
  }
  DisposableEffect(Unit) {
    onDispose { vm.clearPlayback() }
  }

  Scaffold(
    topBar = { AtlasTopBar(title = request.name, onBack = onBack) },
  ) { padding ->
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding),
    ) {
      val data = load.data
      val loadError = load.error
      when {
        load.loading || (data == null && loadError == null) -> {
          Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(
              tr(R.string.atlas_preparing_encrypted_media_dd0419f9),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
              tr(R.string.atlas_only_the_chunks_needed_for_playback_are_088b1ef0),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              textAlign = TextAlign.Center,
              modifier = Modifier.padding(horizontal = 24.dp),
            )
          }
        }
        loadError != null && data == null -> {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(16.dp),
          ) {
            ErrorBanner(loadError, onRetry = { vm.preparePlayback(request) })
            Spacer(Modifier.height(12.dp))
            Text(
              tr(R.string.atlas_if_this_file_is_encrypted_and_needs_a_pa_e579aac6),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            PasswordField(
              value = passphrase,
              onValueChange = { passphrase = it },
              label = tr(R.string.atlas_passphrase_optional_4f24ee68),
              modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Button(
              onClick = {
                vm.preparePlayback(request.copy(passphrase = passphrase.takeIf { it.isNotBlank() }))
              },
              modifier = Modifier.fillMaxWidth(),
            ) { Text(tr(R.string.atlas_retry_with_passphrase_0ee3a24b)) }
          }
        }
        data != null -> key(data.dataSource) {
          PlaybackContent(vm = vm, prepared = data)
        }
      }
    }
  }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlaybackContent(
  vm: AtlasViewModel,
  prepared: PreparedPlayback,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val dataSource = prepared.dataSource
  val request = prepared.request
  val playbackKey = prepared.playbackKey

  var isPrepared by remember { mutableStateOf(false) }
  var isPlaying by remember { mutableStateOf(false) }
  var durationMs by remember { mutableLongStateOf(0L) }
  var positionMs by remember { mutableLongStateOf(0L) }
  var dragMs by remember { mutableLongStateOf(0L) }
  var dragging by remember { mutableStateOf(false) }
  var buffering by remember { mutableStateOf(true) }
  var playbackError by remember { mutableStateOf<String?>(null) }
  var startHandled by remember { mutableStateOf(false) }
  var pendingResumeMs by remember { mutableStateOf<Long?>(null) }
  var lastSavedMs by remember { mutableLongStateOf(0L) }
  var pendingSeekMs by remember { mutableStateOf<Long?>(null) }

  val player = remember {
    ExoPlayer.Builder(context.applicationContext).build().apply {
      playWhenReady = false
    }
  }

  fun savePosition(force: Boolean = false) {
    if (!isPrepared) return
    val current = runCatching { player.currentPosition }.getOrNull() ?: return
    if (current <= 0L) return
    if (!force && current == lastSavedMs) return
    val total = durationMs
    if (total > 0L && current >= total - 1500L) {
      vm.clearPlaybackPosition(playbackKey)
      lastSavedMs = 0L
    } else {
      vm.savePlaybackPosition(playbackKey, current)
      lastSavedMs = current
    }
  }

  DisposableEffect(dataSource, player) {
    val mediaSource = ProgressiveMediaSource.Factory(
      AtlasDataSourceFactory(dataSource.file),
      AtlasProgressiveMediaExtractorFactory(dataSource.file),
    ).createMediaSource(MediaItem.fromUri(Uri.parse("atlas://${prepared.playbackKey}")))
    player.setMediaSource(mediaSource)
    val listener = object : Player.Listener {
      override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
          Player.STATE_BUFFERING -> buffering = true
          Player.STATE_READY -> {
            buffering = false
            isPrepared = true
            val reported = player.duration
            if (reported > 0L) durationMs = reported
            val pending = pendingSeekMs
            if (pending != null) {
              val current = runCatching { player.currentPosition }.getOrNull()
              if (current != null && abs(current - pending) <= SEEK_SETTLE_TOLERANCE_MS) {
                pendingSeekMs = null
                positionMs = current.coerceAtLeast(0L)
              }
            }
          }
          Player.STATE_ENDED -> {
            buffering = false
            isPlaying = false
            pendingSeekMs = null
            if (durationMs > 0L) positionMs = durationMs
            vm.clearPlaybackPosition(playbackKey)
            lastSavedMs = 0L
          }
          Player.STATE_IDLE -> Unit
        }
      }

      override fun onIsPlayingChanged(playing: Boolean) {
        isPlaying = playing
        if (!playing) savePosition(force = true)
      }

      override fun onPlayerError(error: PlaybackException) {
        buffering = false
        isPlaying = false
        pendingSeekMs = null
        playbackError = tr(R.string.atlas_playback_failed_0_this_format_may_not_be_6a992107, error.errorCodeName)
        savePosition(force = true)
      }
    }
    player.addListener(listener)
    player.prepare()

    onDispose {
      savePosition(force = true)
      player.removeListener(listener)
      player.release()
      runCatching { dataSource.close() }
    }
  }

  DisposableEffect(lifecycleOwner, player) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_STOP) {
        savePosition(force = true)
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  LaunchedEffect(player, isPrepared) {
    if (isPrepared && !startHandled) {
      startHandled = true
      val saved = prepared.resumePositionMs
      if (saved >= 3000L && (durationMs <= 0L || saved < durationMs - 1500L)) {
        pendingResumeMs = saved
      } else {
        player.playWhenReady = true
      }
    }
  }

  LaunchedEffect(player, isPrepared) {
    while (true) {
      if (isPrepared && playbackError == null) {
        val current = runCatching { player.currentPosition }.getOrNull()
        if (current != null && !dragging) {
          val pending = pendingSeekMs
          if (pending != null) {
            if (abs(current - pending) <= SEEK_SETTLE_TOLERANCE_MS) {
              pendingSeekMs = null
              positionMs = current.coerceAtLeast(0L)
            } else {
              positionMs = pending
            }
          } else {
            positionMs = current.coerceAtLeast(0L)
            if (isPlaying && current - lastSavedMs >= 2000L) {
              savePosition(force = true)
            }
          }
        }
        if (durationMs <= 0L) {
          val d = runCatching { player.duration }.getOrNull()
          if (d != null && d > 0L) durationMs = d
        }
      }
      delay(if (isPrepared) 250L else 100L)
    }
  }

  fun seekTo(targetMs: Long) {
    if (!isPrepared) return
    val safe = if (durationMs > 0L) targetMs.coerceIn(0L, durationMs) else targetMs.coerceAtLeast(0L)
    runCatching { player.seekTo(safe) }
    pendingSeekMs = safe
    positionMs = safe
    vm.savePlaybackPosition(playbackKey, safe)
    lastSavedMs = safe
  }

  fun togglePlayback() {
    if (!isPrepared) return
    if (isPlaying) {
      player.pause()
      savePosition(force = true)
    } else {
      if (durationMs > 0L && positionMs >= durationMs - 350L) {
        seekTo(0L)
      }
      player.playWhenReady = true
    }
  }

  Column(Modifier.fillMaxSize()) {
    if (prepared.isVideo) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .aspectRatio(16f / 9f)
          .background(Color.Black),
        contentAlignment = Alignment.Center,
      ) {
        AndroidView(
          factory = { ctx ->
            (LayoutInflater.from(ctx).inflate(R.layout.view_atlas_player, null) as PlayerView).apply {
              this.player = player
            }
          },
          update = { view ->
            if (view.player !== player) view.player = player
          },
          modifier = Modifier.fillMaxSize(),
        )
        if (!isPrepared || buffering) {
          CircularProgressIndicator(color = Color.White)
        }
      }
    } else {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f),
        contentAlignment = Alignment.Center,
      ) {
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          modifier = Modifier.padding(24.dp),
        ) {
          Box(
            modifier = Modifier
              .width(120.dp)
              .height(120.dp)
              .background(
                MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.extraLarge,
              ),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              tr(R.string.atlas_audio_1ab8ed4b),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
          }
          Spacer(Modifier.height(16.dp))
          Text(
            request.name,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            tr(R.string.atlas_0_1_5f4a1623, request.mimeType, formatBytes(prepared.size)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          if (!isPrepared || buffering) {
            Spacer(Modifier.height(16.dp))
            CircularProgressIndicator()
          }
        }
      }
    }

    if (prepared.isVideo) Spacer(Modifier.weight(1f))

    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
      playbackError?.let { error ->
        ErrorBanner(error)
        Spacer(Modifier.height(8.dp))
      }
      if (buffering && isPrepared && playbackError == null) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
      }
      val maxMs = durationMs.coerceAtLeast(1L)
      val shownPosition = (if (dragging) dragMs else positionMs).coerceIn(0L, durationMs.coerceAtLeast(0L))
      Slider(
        value = shownPosition.toFloat(),
        onValueChange = { value ->
          if (isPrepared && durationMs > 0L) {
            dragging = true
            dragMs = value.toLong().coerceIn(0L, durationMs)
          }
        },
        onValueChangeFinished = {
          if (dragging) {
            val target = dragMs.coerceIn(0L, durationMs)
            dragging = false
            seekTo(target)
          }
        },
        valueRange = 0f..maxMs.toFloat(),
        enabled = isPrepared && durationMs > 0L && playbackError == null,
        modifier = Modifier.fillMaxWidth(),
      )
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          formatClock(shownPosition),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          TextButton(
            onClick = {
              val base = if (dragging) dragMs else positionMs
              seekTo(base - 10_000L)
            },
            enabled = isPrepared && playbackError == null,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
          ) { Text("-10s") }
          Button(
            onClick = { togglePlayback() },
            enabled = isPrepared && playbackError == null && pendingResumeMs == null,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
          ) { Text(if (isPlaying) tr(R.string.atlas_pause_781961bc) else tr(R.string.atlas_play_5d12bd53)) }
          TextButton(
            onClick = {
              val base = if (dragging) dragMs else positionMs
              seekTo(base + 10_000L)
            },
            enabled = isPrepared && playbackError == null,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
          ) { Text("+10s") }
        }
        Text(
          if (durationMs > 0L) formatClock(durationMs) else "--:--",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Card(
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
      ) {
        Text(
          tr(R.string.atlas_plays_directly_from_the_server_each_1_mi_19c5ff34),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
      }
      Spacer(Modifier.height(12.dp))
    }
  }

  pendingResumeMs?.let { resumeMs ->
    AlertDialog(
      onDismissRequest = { /* require an explicit choice */ },
      title = { Text(tr(R.string.atlas_resume_playback_19869f4c)) },
      text = {
        Text(tr(R.string.atlas_you_stopped_at_0_would_you_like_to_resum_4dc6522c, formatClock(resumeMs)))
      },
      confirmButton = {
        TextButton(onClick = {
          pendingResumeMs = null
          seekTo(resumeMs)
          player.playWhenReady = true
        }) { Text(tr(R.string.atlas_resume_from_0_10cc04fb, formatClock(resumeMs))) }
      },
      dismissButton = {
        TextButton(onClick = {
          pendingResumeMs = null
          seekTo(0L)
          player.playWhenReady = true
        }) { Text(tr(R.string.atlas_start_over_51dd91dc)) }
      },
    )
  }
}
