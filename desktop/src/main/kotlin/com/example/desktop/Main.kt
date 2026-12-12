package com.example.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.example.desktop.call.DesktopCallController
import com.example.desktop.call.DesktopTonePlayer
import com.example.desktop.call.DesktopWebRtcEngine
import com.example.desktop.data.local.DesktopLocalStore
import com.example.desktop.data.remote.DesktopFirebaseRepository
import com.example.desktop.model.CallPhase
import com.example.desktop.model.CallType
import com.example.desktop.model.PhoneNumberUtils
import com.example.desktop.network.DesktopNetworkMonitor
import com.example.desktop.ui.AloqaDesktopViewModel
import com.example.desktop.ui.screens.ActiveCallOverlay
import com.example.desktop.ui.screens.AddContactDialog
import com.example.desktop.ui.screens.AuthScreen
import com.example.desktop.ui.screens.DialerScreen
import com.example.desktop.ui.screens.HistoryScreen
import com.example.desktop.ui.screens.MessagesScreen
import com.example.desktop.ui.theme.AloqaTheme
import com.example.desktop.ui.theme.CallAcceptGreen
import com.example.desktop.ui.theme.JetBrainsMonoFamily
import com.example.desktop.ui.theme.WarningAmber
import kotlinx.coroutines.launch
import java.awt.Dimension

enum class MainTab(
    val titleUz: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    DIALER("Telefon qilish", Icons.Rounded.Call, Icons.Outlined.Call),
    HISTORY("Tarixlar", Icons.Rounded.History, Icons.Outlined.History),
    MESSAGES("Xabarlar", Icons.AutoMirrored.Rounded.Chat, Icons.AutoMirrored.Outlined.Chat)
}

fun main() = application {
    val localStore = remember { DesktopLocalStore() }
    val networkMonitor = remember { DesktopNetworkMonitor() }
    val firebaseRepository = remember { DesktopFirebaseRepository(localStore) }
    val webRtcEngine = remember { DesktopWebRtcEngine() }
    val tonePlayer = remember { DesktopTonePlayer() }
    val callController = remember {
        DesktopCallController(
            localStore = localStore,
            firebaseRepository = firebaseRepository,
            networkMonitor = networkMonitor,
            webRtcEngine = webRtcEngine,
            tonePlayer = tonePlayer
        )
    }
    val viewModel = remember {
        AloqaDesktopViewModel(
            localStore = localStore,
            firebaseRepository = firebaseRepository,
            networkMonitor = networkMonitor,
            callController = callController
        )
    }

    LaunchedEffect(Unit) {
        Runtime.getRuntime().addShutdownHook(Thread {
            viewModel.onAppClosing()
        })
    }

    val windowState = rememberWindowState(width = 1040.dp, height = 740.dp)
    var currentTab by remember { mutableStateOf(MainTab.DIALER) }
    val appIcon = remember {
        val bytes = Thread.currentThread().contextClassLoader
            ?.getResourceAsStream("aloqa.png")
            ?.use { it.readBytes() }
        bytes?.let {
            runCatching {
                BitmapPainter(org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap())
            }.getOrNull()
        }
    }

    Window(
        onCloseRequest = {
            viewModel.onAppClosing()
            exitApplication()
        },
        title = "Aloqa",
        icon = appIcon,
        state = windowState,
        onPreviewKeyEvent = { keyEvent ->
            val sess = viewModel.session.value
            val callPhase = viewModel.callState.value.phase
            if (sess.isLoggedIn &&
                callPhase == CallPhase.IDLE &&
                currentTab == MainTab.DIALER &&
                viewModel.pendingCallTarget.value == null &&
                keyEvent.type == KeyEventType.KeyDown
            ) {
                val cp = keyEvent.utf16CodePoint
                val ch = if (cp in 32..126) cp.toChar() else null
                when {
                    ch != null && (ch.isDigit() || ch == '+' || ch == '*' || ch == '#') -> {
                        viewModel.appendDialChar(ch.toString())
                        true
                    }
                    keyEvent.key == Key.Backspace -> {
                        viewModel.backspaceDialer()
                        true
                    }
                    keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter -> {
                        viewModel.requestCallModePicker(viewModel.dialerDigits.value)
                        true
                    }
                    else -> false
                }
            } else {
                false
            }
        }
    ) {
        LaunchedEffect(Unit) {
            window.minimumSize = Dimension(420, 620)
            callController.incomingAttention.collect {
                runCatching {
                    window.isVisible = true
                    window.toFront()
                    window.requestFocus()
                }
            }
        }

        AloqaTheme {
            AloqaDesktopRoot(
                viewModel = viewModel,
                currentTab = currentTab,
                onTabChange = { currentTab = it }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AloqaDesktopRoot(
    viewModel: AloqaDesktopViewModel,
    currentTab: MainTab,
    onTabChange: (MainTab) -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val session by viewModel.session.collectAsState()
    val authState by viewModel.authState.collectAsState()
    val isOnline by viewModel.isOnline.collectAsState()
    val callState by viewModel.callState.collectAsState()
    val dialedNumber by viewModel.dialerDigits.collectAsState()
    val registeredUsers by viewModel.registeredUsers.collectAsState()
    val callHistory by viewModel.callHistory.collectAsState()
    val savedContacts by viewModel.savedContacts.collectAsState()
    val chatThreads by viewModel.chatThreads.collectAsState()
    val pendingCallTarget by viewModel.pendingCallTarget.collectAsState()
    val activeChatPeer by viewModel.activeChatPeer.collectAsState()

    var saveContactPhone by remember { mutableStateOf<String?>(null) }
    var showAccountDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.callController.uiMessage.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    if (!session.isLoggedIn) {
        AuthScreen(
            state = authState,
            onSelectCountry = viewModel::selectAuthCountry,
            onDigitsChange = viewModel::updateAuthDigits,
            onPasswordChange = viewModel::updateAuthPassword,
            onConfirmPasswordChange = viewModel::updateAuthConfirmPassword,
            onDisplayNameChange = viewModel::updateAuthDisplayName,
            onBackToNumber = viewModel::backToNumberEntry,
            onCheckNumber = viewModel::checkNumberAndProceed,
            onSubmitPassword = viewModel::submitPasswordAndEnter
        )
        return
    }

    val totalUnread = remember(chatThreads) { chatThreads.sumOf { it.unreadCount } }

    Box(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useRail = maxWidth >= 600.dp

            Scaffold(
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                bottomBar = {
                    if (!useRail) {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            tonalElevation = 4.dp
                        ) {
                            MainTab.entries.forEach { tab ->
                                val selected = currentTab == tab
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { onTabChange(tab) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.titleUz
                                        )
                                    },
                                    label = {
                                        val labelText = if (tab == MainTab.MESSAGES && totalUnread > 0) {
                                            "${tab.titleUz} ($totalUnread)"
                                        } else {
                                            tab.titleUz
                                        }
                                        Text(labelText, maxLines = 1)
                                    }
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    if (useRail) {
                        NavigationRail(
                            modifier = Modifier.fillMaxHeight(),
                            containerColor = MaterialTheme.colorScheme.surface
                        ) {
                            Spacer(modifier = Modifier.height(16.dp))
                            MainTab.entries.forEach { tab ->
                                val selected = currentTab == tab
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { onTabChange(tab) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.titleUz
                                        )
                                    },
                                    label = {
                                        val labelText = if (tab == MainTab.MESSAGES && totalUnread > 0) {
                                            "${tab.titleUz} ($totalUnread)"
                                        } else {
                                            tab.titleUz
                                        }
                                        Text(labelText)
                                    }
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 1.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text(
                                        text = "Aloqa",
                                        style = MaterialTheme.typography.titleLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(if (isOnline) CallAcceptGreen else WarningAmber)
                                        )
                                        Text(
                                            text = PhoneNumberUtils.formatForDisplay(session.phoneNumber),
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                fontFamily = JetBrainsMonoFamily
                                            ),
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = if (isOnline) "• Onlayn" else "• Oflayn",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                IconButton(onClick = { showAccountDialog = true }) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Logout,
                                        contentDescription = "Hisobdan chiqish",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        AnimatedVisibility(visible = !isOnline) {
                            Surface(
                                color = WarningAmber.copy(alpha = 0.16f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CloudOff,
                                        contentDescription = null,
                                        tint = WarningAmber,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = "Oflayn rejim — qoʻngʻiroq qilish uchun internet kerak",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            when (currentTab) {
                                MainTab.DIALER -> DialerScreen(
                                    dialedNumber = dialedNumber,
                                    registeredUsers = registeredUsers,
                                    onAppendChar = viewModel::appendDialChar,
                                    onSetPrefix = viewModel::setDialerPrefix,
                                    onSelectSuggestion = viewModel::setDialerNumber,
                                    onBackspace = viewModel::backspaceDialer,
                                    onClear = viewModel::clearDialer,
                                    onCallClick = viewModel::requestCallModePicker,
                                    onMessageClick = { phone ->
                                        viewModel.openChat(phone)
                                        onTabChange(MainTab.MESSAGES)
                                    },
                                    onSaveContactClick = { phone ->
                                        saveContactPhone = phone
                                    }
                                )

                                MainTab.HISTORY -> HistoryScreen(
                                    callHistory = callHistory,
                                    savedContacts = savedContacts,
                                    registeredUsers = registeredUsers,
                                    onCallTarget = viewModel::requestCallModePicker,
                                    onMessageTarget = { phone ->
                                        viewModel.openChat(phone)
                                        onTabChange(MainTab.MESSAGES)
                                    },
                                    onSaveContact = viewModel::saveContact,
                                    onDeleteContact = viewModel::deleteContact,
                                    onDeleteHistory = viewModel::deleteCallHistory
                                )

                                MainTab.MESSAGES -> MessagesScreen(
                                    myPhone = session.phoneNumber,
                                    threads = chatThreads,
                                    registeredUsers = registeredUsers,
                                    activePeerPhone = activeChatPeer,
                                    observeMessages = viewModel::observeMessages,
                                    onOpenChat = viewModel::openChat,
                                    onCloseChat = viewModel::closeChat,
                                    onSendMessage = viewModel::sendMessage,
                                    onStartCall = { phone, type ->
                                        viewModel.startCall(phone, type)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        val targetForCall = pendingCallTarget
        if (targetForCall != null) {
            ModalBottomSheet(
                onDismissRequest = viewModel::dismissCallModePicker,
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        text = "Qoʻngʻiroq turini tanlang",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = PhoneNumberUtils.formatForDisplay(targetForCall),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = JetBrainsMonoFamily
                        ),
                        color = MaterialTheme.colorScheme.primary
                    )

                    CallModeOptionCard(
                        icon = Icons.Rounded.Call,
                        title = "Oddiy telefon",
                        subtitle = "Ovozli aloqa • Oddiy qoʻngʻiroq ovozi va diktafon rejimi",
                        accentColor = CallAcceptGreen,
                        onClick = { viewModel.startCall(targetForCall, CallType.AUDIO) }
                    )

                    CallModeOptionCard(
                        icon = Icons.Rounded.Videocam,
                        title = "Video telefon",
                        subtitle = "Real vaqtda bir-biringizni koʻrib gaplashish",
                        accentColor = MaterialTheme.colorScheme.primary,
                        onClick = { viewModel.startCall(targetForCall, CallType.VIDEO) }
                    )

                    Spacer(modifier = Modifier.height(10.dp))
                }
            }
        }

        if (saveContactPhone != null) {
            AddContactDialog(
                initialPhone = saveContactPhone.orEmpty(),
                onDismiss = { saveContactPhone = null },
                onSave = { phone, name ->
                    viewModel.saveContact(phone, name)
                    saveContactPhone = null
                    scope.launch {
                        snackbarHostState.showSnackbar("Raqam saqlandi")
                    }
                }
            )
        }

        if (showAccountDialog) {
            AlertDialog(
                onDismissRequest = { showAccountDialog = false },
                title = { Text("Sizning raqamingiz") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = PhoneNumberUtils.formatForDisplay(session.phoneNumber),
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontFamily = JetBrainsMonoFamily
                            ),
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (session.displayName.isNotBlank()) {
                            Text("Ism: ${session.displayName}")
                        }
                        Text(
                            text = "Boshqa raqamga kirish uchun hisobdan chiqishingiz mumkin.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showAccountDialog = false
                            viewModel.logout()
                        }
                    ) {
                        Text("Chiqish", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showAccountDialog = false }) {
                        Text("Yopish")
                    }
                }
            )
        }

        if (callState.phase != CallPhase.IDLE) {
            ActiveCallOverlay(
                state = callState,
                webRtcEngine = viewModel.callController.webRtcEngine,
                registeredUsers = registeredUsers,
                onAnswer = { viewModel.callController.answerIncomingCall() },
                onDecline = { viewModel.callController.declineIncomingCall() },
                onEndCall = { viewModel.callController.endCurrentCall() },
                onToggleMute = { viewModel.callController.toggleMute() },
                onToggleSpeaker = { viewModel.callController.toggleSpeakerphone() },
                onToggleCamera = { viewModel.callController.toggleCamera() },
                onSwitchCamera = { viewModel.callController.switchCamera() },
                onAddParticipant = { target -> viewModel.addParticipantToCall(target) }
            )
        }
    }
}

@Composable
private fun CallModeOptionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accentColor: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = accentColor,
                    modifier = Modifier.size(26.dp)
                )
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
