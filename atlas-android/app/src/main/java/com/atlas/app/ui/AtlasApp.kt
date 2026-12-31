package com.atlas.app.ui

import com.atlas.app.tr

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.atlas.app.AtlasViewModel
import com.atlas.app.BiometricAuth
import com.atlas.app.R
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.formatBytes
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.BottomSelectionState
import com.atlas.app.ui.components.NewFolderDialog
import com.atlas.app.ui.components.SelectionBottomBar
import com.atlas.app.ui.components.UploadFilesSheet
import com.atlas.app.ui.components.UrlDownloadSheet
import com.atlas.app.ui.components.VaultUnlockDialog
import com.atlas.app.ui.screens.AccountScreen
import com.atlas.app.ui.screens.AuthScreen
import com.atlas.app.ui.screens.DeletedFilesScreen
import com.atlas.app.ui.screens.FilesScreen
import com.atlas.app.ui.screens.FolderScreen
import com.atlas.app.ui.screens.PendingScreen
import com.atlas.app.ui.screens.PlayerScreen
import com.atlas.app.ui.screens.PublicShareScreen
import com.atlas.app.ui.screens.SharedScreen
import com.atlas.app.ui.screens.SharesScreen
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
    val urlDownloadActive by vm.urlDownloadActive.collectAsState()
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
                unlockError = tr(R.string.atlas_unable_to_start_biometric_authentication_ceb1b300)
            }

            unlockInProgress -> Unit
            !BiometricAuth.isAvailable(act) -> {
                unlockError =
                    tr(R.string.atlas_biometrics_are_not_available_enroll_a_fi_56bea949)
            }

            else -> {
                val generation = unlockGeneration.incrementAndGet()
                unlockInProgress = true
                unlockError = null
                BiometricAuth.authenticate(
                    activity = act,
                    title = tr(R.string.atlas_unlock_atlas_e5a87e69),
                    subtitle = tr(R.string.atlas_authenticate_to_view_your_encrypted_file_a269f1e9),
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
                            unlockError =
                                if (message == tr(R.string.atlas_authentication_cancelled_644f2461)) null else message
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
            auth == null || state.serverUrl.isBlank() -> AuthScreen(vm)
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
                tr(R.string.atlas_saving_0_8d82d321, d.label) + if (d.done > 0) " • ${formatBytes(d.done)}" else ""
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            inProgressLabel,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (urlDownloadActive) {
                            TextButton(onClick = { vm.stopUrlDownloads() }) { Text(tr(R.string.atlas_stop_9e253470)) }
                        }
                    }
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
                        tr(R.string.atlas_atlas_is_locked_e4c6353b),
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        tr(R.string.atlas_authenticate_with_your_fingerprint_or_fa_c9b8e77f),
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
                        Text(tr(R.string.atlas_unlock_1526a17e))
                    }
                }
            }
        }
    }
}

@Composable
private fun MainNavigator(vm: AtlasViewModel) {
    val stack = remember { mutableStateListOf<AppRoute>(AppRoute.Tabs(0)) }
    val filesGridState = rememberLazyGridState()
    val folderListStates = remember { mutableMapOf<String, LazyGridState>() }
    BackHandler(enabled = stack.size > 1) {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }
    when (val current = stack.last()) {
        is AppRoute.Tabs, is AppRoute.Folder -> {
            val folderRoute = current as? AppRoute.Folder
            val tab = (stack.firstOrNull() as? AppRoute.Tabs)?.tab ?: 0
            MainShell(
                vm = vm,
                filesGridState = filesGridState,
                folderListStates = folderListStates,
                tab = tab,
                folderRoute = folderRoute,
                onSelectFiles = {
                    while (stack.size > 1 && stack.last() is AppRoute.Folder) stack.removeAt(stack.lastIndex)
                    stack[0] = AppRoute.Tabs(0)
                },
                onSelectAccount = {
                    while (stack.size > 1 && stack.last() is AppRoute.Folder) stack.removeAt(stack.lastIndex)
                    stack[0] = AppRoute.Tabs(1)
                },
                onOpenFolder = { folder, shared ->
                    stack.add(AppRoute.Folder(folder.id.orEmpty(), folder.displayName(), shared))
                },
                onBackFromFolder = { if (stack.size > 1) stack.removeAt(stack.lastIndex) },
                onOpenPublic = { token -> stack.add(AppRoute.PublicShare(token)) },
                onPlay = { request -> stack.add(AppRoute.Player(request)) },
            )
        }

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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainShell(
    vm: AtlasViewModel,
    filesGridState: LazyGridState,
    folderListStates: MutableMap<String, LazyGridState>,
    tab: Int,
    folderRoute: AppRoute.Folder?,
    onSelectFiles: () -> Unit,
    onSelectAccount: () -> Unit,
    onOpenFolder: (com.atlas.app.data.FolderDto, Boolean) -> Unit,
    onBackFromFolder: () -> Unit,
    onOpenPublic: (String) -> Unit,
    onPlay: (PlaybackRequest) -> Unit,
) {
    var showAddSheet by remember { mutableStateOf(false) }
    var showUploadSheet by remember { mutableStateOf(false) }
    var showUrlSheet by remember { mutableStateOf(false) }
    var showNewFolderSheet by remember { mutableStateOf(false) }
    var pendingUploadFolderId by remember { mutableStateOf<String?>(null) }
    var selectionBarState by remember { mutableStateOf<BottomSelectionState?>(null) }
    // Account sub-pages: 0 Account, 1 Shared with you, 2 Share links, 3 Notifications, 4 Recently deleted
    var accountPage by remember { mutableStateOf(0) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val foldersLoad by vm.folders.collectAsState()
    val folders = foldersLoad.data.orEmpty()
    val defaultFolderId = folderRoute?.folderId?.takeIf { !folderRoute.shared }
    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            val target = pendingUploadFolderId
            vm.uploadUris(uris, target) {
                vm.loadFolders()
                folderRoute?.let { vm.loadFolder(it.folderId) }
            }
        }
    }
    val uploadFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            val target = pendingUploadFolderId
            vm.uploadFolderTree(treeUri, target) {
                vm.loadFolders()
                folderRoute?.let { vm.loadFolder(it.folderId) }
            }
        }
    }

    LaunchedEffect(Unit) {
        vm.loadFolders()
    }

    val refreshCurrentFolder: () -> Unit = {
        folderRoute?.let { vm.loadFolder(it.folderId) }
        vm.loadFolders()
    }

    BackHandler(enabled = folderRoute == null && tab == 1) {
        if (accountPage != 0) {
            accountPage = 0
        } else {
            onSelectFiles()
        }
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
        ) { padding ->
            Box(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(padding),
            ) {
                if (folderRoute == null) {
                    MainTabsContent(
                        vm = vm,
                        filesGridState = filesGridState,
                        tab = tab,
                        accountPage = accountPage,
                        onAccountPageChange = { accountPage = it },
                        onOpenFolder = onOpenFolder,
                        onOpenPublic = onOpenPublic,
                        onPlay = onPlay,
                        onSelectionBarChange = { selectionBarState = it },
                    )
                } else {
                    FolderScreen(
                        vm = vm,
                        folderId = folderRoute.folderId,
                        folderName = folderRoute.name,
                        shared = folderRoute.shared,
                        listState = folderListStates.getOrPut(folderRoute.folderId) { LazyGridState() },
                        onBack = onBackFromFolder,
                        onOpenFolder = onOpenFolder,
                        onOpenPublic = onOpenPublic,
                        onPlay = onPlay,
                        onSelectionBarChange = { selectionBarState = it },
                    )
                }
            }
        }
        // Floating bar with its own rounded background; the margins around it stay transparent
        // so content remains visible underneath and around the bar.
        Box(
            modifier = Modifier
              .align(Alignment.BottomCenter)
              .fillMaxWidth()
              .navigationBarsPadding()
              .padding(horizontal = 18.dp, vertical = 10.dp)
              .height(52.dp),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(26.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                shadowElevation = 6.dp,
            ) {
                val selectionState = selectionBarState
                if (selectionState != null) {
                    SelectionBottomBar(
                        count = selectionState.count,
                        actions = selectionState.actions,
                        onClear = selectionState.onClear,
                    )
                } else {
                    Row(
                        modifier = Modifier
                          .fillMaxWidth()
                          .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FloatingNavItem(
                            label = tr(R.string.atlas_files_6ce6c512),
                            iconRes = R.drawable.ic_folder_open,
                            selected = folderRoute != null || tab == 0,
                            onClick = onSelectFiles,
                            modifier = Modifier.weight(1f),
                        )
                        FloatingNavItem(
                            label = tr(R.string.atlas_add_61cc55aa),
                            icon = Icons.Default.Add,
                            selected = false,
                            onClick = { showAddSheet = true },
                            modifier = Modifier.weight(1f),
                        )
                        FloatingNavItem(
                            label = tr(R.string.atlas_account_85dfa32c),
                            icon = Icons.Default.Person,
                            selected = folderRoute == null && tab == 1,
                            onClick = onSelectAccount,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    if (showAddSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAddSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
            ) {
                Text(
                    tr(R.string.atlas_add_61cc55aa),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
                Text(
                    tr(R.string.atlas_adding_to_0_3f8bff11, folderRoute?.name ?: tr(R.string.atlas_files_6ce6c512)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
                Spacer(Modifier.height(8.dp))
                AddSheetAction(
                    title = tr(R.string.atlas_upload_8bdf057f),
                    subtitle = tr(R.string.atlas_encrypt_and_upload_files_or_folders_from_7e19a3e3),
                    icon = Icons.Default.Add,
                    onClick = {
                        showAddSheet = false
                        showUploadSheet = true
                    },
                )
                AddSheetAction(
                    title = tr(R.string.atlas_from_url_82fa7172),
                    subtitle = tr(R.string.atlas_ask_the_server_to_download_and_encrypt_a_9a35f014),
                    icon = Icons.Default.Send,
                    onClick = {
                        showAddSheet = false
                        showUrlSheet = true
                    },
                )
                AddSheetAction(
                    title = tr(R.string.atlas_new_folder_a711999b),
                    subtitle = tr(R.string.atlas_create_a_folder_to_organize_your_files_ad35e136),
                    icon = Icons.Default.List,
                    onClick = {
                        showAddSheet = false
                        showNewFolderSheet = true
                    },
                )
            }
        }
    }

    if (showUploadSheet) {
        UploadFilesSheet(
            folders = folders,
            initialFolderId = defaultFolderId,
            onDismiss = { showUploadSheet = false },
            onPickFiles = { folderId ->
                showUploadSheet = false
                pendingUploadFolderId = folderId
                uploadLauncher.launch(arrayOf("*/*"))
            },
            onPickFolder = { folderId ->
                showUploadSheet = false
                pendingUploadFolderId = folderId
                uploadFolderLauncher.launch(null)
            },
        )
    }
    if (showUrlSheet) {
        UrlDownloadSheet(
            vm = vm,
            folders = folders,
            initialFolderId = defaultFolderId,
            onDismiss = { showUrlSheet = false },
            onFinished = refreshCurrentFolder,
        )
    }
    if (showNewFolderSheet) {
        NewFolderDialog(
            vm = vm,
            parentId = defaultFolderId,
            onDismiss = { showNewFolderSheet = false },
            onDone = refreshCurrentFolder,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTabsContent(
    vm: AtlasViewModel,
    filesGridState: LazyGridState,
    tab: Int,
    accountPage: Int,
    onAccountPageChange: (Int) -> Unit,
    onOpenFolder: (com.atlas.app.data.FolderDto, Boolean) -> Unit,
    onOpenPublic: (String) -> Unit,
    onPlay: (PlaybackRequest) -> Unit,
    onSelectionBarChange: (BottomSelectionState?) -> Unit,
) {
    val accountTitles =
        listOf(tr(R.string.atlas_account_85dfa32c), tr(R.string.atlas_shared_with_you_72f2b0df), tr(R.string.atlas_share_links_efb6d401), tr(R.string.atlas_notifications_753a22b2), tr(R.string.atlas_recently_deleted_c15ad198))
    val title = if (tab == 0) tr(R.string.atlas_files_6ce6c512) else accountTitles.getOrElse(accountPage) { tr(R.string.atlas_account_85dfa32c) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            AtlasTopBar(
                title = title,
                onBack = if (tab == 1 && accountPage != 0) ({ onAccountPageChange(0) }) else null,
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
              .fillMaxSize()
              .padding(padding),
        ) {
            when {
                tab == 0 -> FilesScreen(
                    vm = vm,
                    onOpenFolder = { folder -> onOpenFolder(folder, false) },
                    onOpenPublic = onOpenPublic,
                    onPlay = onPlay,
                    gridState = filesGridState,
                    onSelectionBarChange = onSelectionBarChange,
                )

                accountPage == 0 -> AccountScreen(
                    vm = vm,
                    onOpenShared = { onAccountPageChange(1) },
                    onOpenLinks = { onAccountPageChange(2) },
                    onOpenNotifications = { onAccountPageChange(3) },
                    onOpenDeleted = { onAccountPageChange(4) },
                )

                accountPage == 1 -> SharedScreen(
                    vm = vm,
                    onOpenFolder = { folder -> onOpenFolder(folder, true) },
                )

                accountPage == 2 -> SharesScreen(vm = vm, onOpenPublic = onOpenPublic)
                accountPage == 3 -> UrlRequestsScreen(vm = vm, onBack = null)
                else -> DeletedFilesScreen(vm = vm)
            }
        }
    }
}

@Composable
private fun FloatingNavItem(
    label: String,
    icon: ImageVector? = null,
    iconRes: Int? = null,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tint =
        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = modifier
          .fillMaxHeight()
          .clickable(onClick = onClick)
          .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
              .clip(RoundedCornerShape(14.dp))
              .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
              )
              .padding(horizontal = 14.dp, vertical = 1.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (iconRes != null) {
                Icon(
                    painterResource(iconRes),
                    contentDescription = label,
                    tint = tint,
                    modifier = Modifier.size(20.dp)
                )
            } else if (icon != null) {
                Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.height(1.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun AddSheetAction(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
          .fillMaxWidth()
          .clickable(onClick = onClick)
          .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            modifier = Modifier.size(44.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
