package com.atlas.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.atlas.app.AtlasViewModel
import com.atlas.app.BiometricAuth
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.formatBytes
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.VaultUnlockDialog
import com.atlas.app.ui.screens.AccountScreen
import com.atlas.app.ui.screens.AuthScreen
import com.atlas.app.ui.screens.FilesScreen
import com.atlas.app.ui.screens.FolderScreen
import com.atlas.app.ui.screens.PendingScreen
import com.atlas.app.ui.screens.PlayerScreen
import com.atlas.app.ui.screens.PublicShareScreen
import com.atlas.app.ui.screens.SharesScreen
import com.atlas.app.ui.screens.SharedScreen
import com.atlas.app.ui.screens.UrlRequestsScreen
import java.util.concurrent.atomic.AtomicInteger

sealed interface AppRoute {
  data class Tabs(val tab: Int = 0) : AppRoute
  data class Folder(val folderId: String, val name: String, val shared: Boolean) : AppRoute
  data class PublicShare(val token: String) : AppRoute
  data class Player(val request: PlaybackRequest) : AppRoute
}

@Composable
fun AtlasApp(vm: AtlasViewModel) {
  val state by vm.state.collectAsState()
  val vaultUnlocked by vm.vaultUnlocked.collectAsState()
  val snackbarHostState = remember { SnackbarHostState() }
  val operation by vm.operation.collectAsState()
  val download by vm.downloadProgress.collectAsState()
  val activity = LocalActivity.current as? FragmentActivity
  val lifecycleOwner = LocalLifecycleOwner.current

  var locked by remember { mutableStateOf(vm.isBiometricLockEnabled()) }
  var unlockError by remember { mutableStateOf<String?>(null) }
  var unlockInProgress by remember { mutableStateOf(false) }
  var pendingAutoUnlock by remember { mutableStateOf(locked) }
  var lifecycleResumed by remember {
    mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
  }
  val unlockGeneration = remember { AtomicInteger(0) }
  var vaultPromptedForUser by remember { mutableStateOf<String?>(null) }
  var showVaultPrompt by remember { mutableStateOf(false) }

  val startBiometricUnlock: () -> Unit = {
    val act = activity
    when {
      act == null -> {
        unlockError = "Unable to start biometric authentication."
      }
      unlockInProgress -> Unit
      !BiometricAuth.isAvailable(act) -> {
        unlockError = "Biometrics are not available. Enroll a fingerprint or face in system settings and try again."
      }
      else -> {
        val generation = unlockGeneration.incrementAndGet()
        unlockInProgress = true
        unlockError = null
        BiometricAuth.authenticate(
          activity = act,
          title = "Unlock Atlas",
          subtitle = "Authenticate to view your encrypted files",
          onSuccess = {
            if (unlockGeneration.get() == generation) {
              unlockInProgress = false
              locked = false
              unlockError = null
            }
          },
          onError = { message ->
            if (unlockGeneration.get() == generation) {
              unlockInProgress = false
              unlockError = if (message == "Authentication cancelled") null else message
            }
          },
        )
      }
    }
  }

  LaunchedEffect(vm) {
    vm.messages.collect { message ->
      snackbarHostState.showSnackbar(message)
    }
  }

  LaunchedEffect(state.auth?.user?.id, state.auth?.sessionApproved) {
    if (state.auth?.sessionApproved == true) {
      vm.loadRemoteFiles()
    }
  }

  LaunchedEffect(
    state.auth?.user?.id,
    state.auth?.sessionApproved,
    state.vault?.id,
    vaultUnlocked,
  ) {
    val userId = state.auth?.user?.id
    if (userId.isNullOrBlank()) {
      vaultPromptedForUser = null
      showVaultPrompt = false
      return@LaunchedEffect
    }
    if (state.auth?.sessionApproved != true) return@LaunchedEffect
    if (state.vault == null) return@LaunchedEffect
    if (vaultUnlocked) {
      vaultPromptedForUser = userId
      return@LaunchedEffect
    }
    if (vaultPromptedForUser != userId) {
      vaultPromptedForUser = userId
      showVaultPrompt = true
    }
  }

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_RESUME -> lifecycleResumed = true
        Lifecycle.Event.ON_PAUSE -> lifecycleResumed = false
        Lifecycle.Event.ON_STOP -> {
          if (vm.isBiometricLockEnabled()) {
            unlockGeneration.incrementAndGet()
            locked = true
            unlockError = null
            unlockInProgress = false
            pendingAutoUnlock = true
          }
        }
        else -> Unit
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  // Wait until the activity is actually resumed before showing the system
  // biometric prompt. Starting it while stopped (for example right after
  // ON_STOP locks the app) fails with "Called after onSaveInstanceState()"
  // and can leave the prompt state stuck.
  LaunchedEffect(locked, lifecycleResumed, pendingAutoUnlock) {
    if (locked && lifecycleResumed && pendingAutoUnlock) {
      pendingAutoUnlock = false
      startBiometricUnlock()
    }
  }

  DisposableEffect(lifecycleOwner, state.auth?.sessionApproved) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_START && vm.state.value.auth?.sessionApproved == true) {
        vm.loadRemoteFiles()
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background),
  ) {
    val auth = state.auth
    when {
      auth == null || state.serverUrl.isBlank() -> AuthScreen(vm, state)
      !auth.sessionApproved -> PendingScreen(vm, auth)
      else -> MainNavigator(vm)
    }

    if (showVaultPrompt && !locked && auth?.sessionApproved == true && !vaultUnlocked) {
      VaultUnlockDialog(
        vm = vm,
        onDismiss = { showVaultPrompt = false },
      )
    }

    val inProgressLabel = when {
      download != null -> {
        val d = download!!
        "Saving ${d.label}" + if (d.done > 0) " • ${formatBytes(d.done)}" else ""
      }
      operation != null -> operation
      else -> null
    }
    if (inProgressLabel != null) {
      Surface(
        modifier = Modifier
          .align(Alignment.TopCenter)
          .statusBarsPadding()
          .padding(top = 52.dp, start = 16.dp, end = 16.dp)
          .fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 4.dp,
      ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
          Text(
            inProgressLabel,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Spacer(Modifier.height(6.dp))
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
      }
    }

    SnackbarHost(
      hostState = snackbarHostState,
      modifier = Modifier
        .align(Alignment.BottomCenter)
        .navigationBarsPadding()
        .padding(start = 12.dp, end = 12.dp, bottom = 92.dp),
    )

    if (locked) {
      BackHandler(enabled = true) { }
      Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
      ) {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
          verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          Icon(
            Icons.Default.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 16.dp),
          )
          Text(
            "Atlas is locked",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
          )
          Spacer(Modifier.height(8.dp))
          Text(
            "Authenticate with your fingerprint or face to view your files.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
          )
          unlockError?.let { message ->
            Spacer(Modifier.height(12.dp))
            Text(
              message,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
              textAlign = TextAlign.Center,
            )
          }
          Spacer(Modifier.height(20.dp))
          Button(onClick = { startBiometricUnlock() }) {
            Text("Unlock")
          }
        }
      }
    }
  }
}

@Composable
private fun MainNavigator(vm: AtlasViewModel) {
  val stack = remember { mutableStateListOf<AppRoute>(AppRoute.Tabs(0)) }
  BackHandler(enabled = stack.size > 1) {
    if (stack.size > 1) stack.removeAt(stack.lastIndex)
  }
  val current = stack.last()
  when (current) {
    is AppRoute.Tabs -> MainTabs(
      vm = vm,
      tab = current.tab,
      onSelectTab = { tab -> stack[0] = current.copy(tab = tab) },
      onOpenFolder = { folder, shared ->
        stack.add(AppRoute.Folder(folder.id.orEmpty(), folder.displayName(), shared))
      },
      onOpenPublic = { token -> stack.add(AppRoute.PublicShare(token)) },
      onPlay = { request -> stack.add(AppRoute.Player(request)) },
    )
    is AppRoute.Folder -> FolderScreen(
      vm = vm,
      folderId = current.folderId,
      folderName = current.name,
      shared = current.shared,
      onBack = { if (stack.size > 1) stack.removeAt(stack.lastIndex) },
      onOpenFolder = { folder, shared ->
        stack.add(AppRoute.Folder(folder.id.orEmpty(), folder.displayName(), shared))
      },
      onOpenPublic = { token -> stack.add(AppRoute.PublicShare(token)) },
      onPlay = { request -> stack.add(AppRoute.Player(request)) },
    )
    is AppRoute.PublicShare -> PublicShareScreen(
      vm = vm,
      token = current.token,
      onBack = { if (stack.size > 1) stack.removeAt(stack.lastIndex) },
      onPlay = { request -> stack.add(AppRoute.Player(request)) },
    )
    is AppRoute.Player -> PlayerScreen(
      vm = vm,
      request = current.request,
      onBack = { if (stack.size > 1) stack.removeAt(stack.lastIndex) },
    )
  }
}

@Composable
private fun MainTabs(
  vm: AtlasViewModel,
  tab: Int,
  onSelectTab: (Int) -> Unit,
  onOpenFolder: (com.atlas.app.data.FolderDto, Boolean) -> Unit,
  onOpenPublic: (String) -> Unit,
  onPlay: (PlaybackRequest) -> Unit,
) {
  val titles = listOf("Files", "Shared", "Links", "Notifications", "Account")
  val icons: List<ImageVector> = listOf(
    Icons.Default.List,
    Icons.Default.Share,
    Icons.Default.Send,
    Icons.Default.Notifications,
    Icons.Default.Person,
  )
  Scaffold(
    topBar = { AtlasTopBar(title = titles.getOrElse(tab) { "Atlas" }) },
    bottomBar = {
      NavigationBar {
        titles.forEachIndexed { index, label ->
          NavigationBarItem(
            selected = tab == index,
            onClick = { onSelectTab(index) },
            icon = { Icon(icons[index], contentDescription = label) },
            label = { Text(label) },
          )
        }
      }
    },
  ) { padding ->
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding),
    ) {
      when (tab) {
        0 -> FilesScreen(
          vm = vm,
          onOpenFolder = { folder -> onOpenFolder(folder, false) },
          onOpenPublic = onOpenPublic,
          onPlay = onPlay,
        )
        1 -> SharedScreen(
          vm = vm,
          onOpenFolder = { folder -> onOpenFolder(folder, true) },
        )
        2 -> SharesScreen(vm = vm, onOpenPublic = onOpenPublic)
        3 -> UrlRequestsScreen(vm = vm, onBack = null)
        else -> AccountScreen(vm = vm)
      }
    }
  }
}
