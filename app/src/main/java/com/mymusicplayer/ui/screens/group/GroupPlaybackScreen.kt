package com.mymusicplayer.ui.screens.group

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.mymusicplayer.data.group.DiscoveredHost
import com.mymusicplayer.data.group.GroupPermissions
import com.mymusicplayer.data.group.GroupPhase
import com.mymusicplayer.data.group.GroupPlaybackState
import com.mymusicplayer.data.group.GroupRole
import com.mymusicplayer.data.group.PendingConnection
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupPlaybackScreen(
    onBack: () -> Unit = {},
    viewModel: GroupPlaybackViewModel = koinViewModel()
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val playServicesAvailable = remember {
        GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }
    var pendingAction by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val action = pendingAction
        pendingAction = null
        if (result.values.all { it }) {
            when (action) {
                "host" -> viewModel.startHosting()
                "join" -> viewModel.startJoining()
            }
        } else {
            viewModel.reportPermissionDenied()
        }
    }

    fun runWithPermissions(action: String) {
        if (!playServicesAvailable) {
            viewModel.reportUnavailable("Group playback needs Google Play Services on this device.")
            return
        }
        if (GroupPermissions.hasAll(context)) {
            when (action) {
                "host" -> viewModel.startHosting()
                "join" -> viewModel.startJoining()
            }
        } else {
            pendingAction = action
            permissionLauncher.launch(GroupPermissions.requiredPermissions())
        }
    }

    val scheduledAt = state.scheduledAtLocalMs
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(scheduledAt) {
        if (scheduledAt == null) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(50L)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Group Playback", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
        // MainScreen's outer Scaffold already offsets the NavHost by the system bars.
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (!playServicesAvailable) {
                NoticeCard(
                    text = "Nearby Connections needs Google Play Services. Group playback is unavailable on this device."
                )
            }
            state.lastError?.let { error ->
                ErrorCard(message = error, onDismiss = { viewModel.clearError() })
            }
            when (state.role) {
                GroupRole.NONE -> IdleContent(
                    state = state,
                    canStart = playServicesAvailable,
                    onHost = { runWithPermissions("host") },
                    onJoin = { runWithPermissions("join") }
                )
                GroupRole.HOST -> HostContent(state = state, nowMs = nowMs, viewModel = viewModel)
                GroupRole.FOLLOWER -> FollowerContent(state = state, nowMs = nowMs, viewModel = viewModel)
            }
            DiagnosticsCard(diagnostics = state.diagnostics)
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun IdleContent(
    state: GroupPlaybackState,
    canStart: Boolean,
    onHost: () -> Unit,
    onJoin: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                Icons.Default.Groups,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(48.dp)
            )
            Text(
                "Listen together, offline",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                "One device hosts a session, nearby devices join over Wi-Fi/Bluetooth, and " +
                    "everyone plays their own local copy of the same track in sync. No internet connection is needed.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }

    Button(
        onClick = onHost,
        enabled = canStart,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(12.dp)
    ) {
        Icon(Icons.Default.Share, contentDescription = null)
        Spacer(Modifier.width(10.dp))
        Text("Host a Session")
    }

    OutlinedButton(
        onClick = onJoin,
        enabled = canStart,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(12.dp)
    ) {
        Icon(Icons.Default.Search, contentDescription = null)
        Spacer(Modifier.width(10.dp))
        Text("Join a Session")
    }

    NoticeCard(
        text = "This device will be shown as \"${state.localDeviceName}\". " +
            "Play, pause, resume, seek and stop controls stay in sync, playback starts from a shared " +
            "countdown, and small timing differences are corrected automatically."
    )
}

@Composable
private fun HostContent(
    state: GroupPlaybackState,
    nowMs: Long,
    viewModel: GroupPlaybackViewModel
) {
    StatusCard(
        icon = Icons.Default.Share,
        title = "Hosting as ${state.localDeviceName}",
        subtitle = phaseLabel(state)
    )

    PendingConnectionsCard(
        pending = state.pendingConnections,
        onAccept = viewModel::acceptConnection,
        onReject = viewModel::rejectConnection
    )

    SectionTitle("Connected devices (${state.peers.size})")
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        if (state.peers.isEmpty()) {
            Text(
                "No devices yet. Ask others to tap Join a Session while this screen is open.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        } else {
            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                state.peers.forEach { peer ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.MusicNote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(peer.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        Text(
                            "Joined",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }

    TrackStatusCard(state = state, nowMs = nowMs, isHost = true)

    Button(
        onClick = viewModel::shareCurrentTrack,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(12.dp)
    ) {
        Icon(Icons.Default.Refresh, contentDescription = null)
        Spacer(Modifier.width(10.dp))
        Text(if (state.currentTrack == null) "Share current track" else "Re-sync all devices")
    }

    OutlinedButton(
        onClick = viewModel::endSession,
        modifier = Modifier.fillMaxWidth().height(50.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
    ) {
        Text("End session")
    }

    NoticeCard(
        text = "Play a song from anywhere in MuseMeta, or tap Share current track. " +
            "Player controls (play/pause, seek, skip, stop) are mirrored to every connected device at a " +
            "shared instant. Ending the session leaves your local playback untouched."
    )
}

@Composable
private fun FollowerContent(
    state: GroupPlaybackState,
    nowMs: Long,
    viewModel: GroupPlaybackViewModel
) {
    val connected = state.connectedHostName != null

    if (!connected) {
        StatusCard(
            icon = Icons.Default.Search,
            title = "Join a group session",
            subtitle = phaseLabel(state)
        )

        if (state.phase == GroupPhase.DISCOVERING || state.phase == GroupPhase.CONNECTING) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
            }
        }

        PendingConnectionsCard(
            pending = state.pendingConnections,
            onAccept = viewModel::acceptConnection,
            onReject = viewModel::rejectConnection
        )

        SectionTitle("Nearby hosts")
        if (state.discoveredHosts.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Text(
                    "Searching… Make sure the host has tapped Host a Session and that both devices are close together.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.discoveredHosts.forEach { host ->
                    DiscoveredHostRow(host = host, onConnect = { viewModel.connectToHost(host.endpointId) })
                }
            }
        }

        OutlinedButton(
            onClick = viewModel::endSession,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text("Cancel")
        }
    } else {
        StatusCard(
            icon = Icons.Default.Check,
            title = "Connected to ${state.connectedHostName}",
            subtitle = phaseLabel(state)
        )

        PendingConnectionsCard(
            pending = state.pendingConnections,
            onAccept = viewModel::acceptConnection,
            onReject = viewModel::rejectConnection
        )

        TrackStatusCard(state = state, nowMs = nowMs, isHost = false)

        OutlinedButton(
            onClick = viewModel::endSession,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
        ) {
            Text("Leave session")
        }

        NoticeCard(
            text = "You are playing your own local copy of the host's track. " +
                "Use the normal player controls to pause, seek or skip — your request is sent to the host and " +
                "applied on every device together."
        )
    }
}

@Composable
private fun DiscoveredHostRow(host: DiscoveredHost, onConnect: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Groups,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Text(host.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Button(onClick = onConnect, shape = RoundedCornerShape(10.dp)) {
                Text("Connect")
            }
        }
    }
}

@Composable
private fun PendingConnectionsCard(
    pending: List<PendingConnection>,
    onAccept: (String) -> Unit,
    onReject: (String) -> Unit
) {
    if (pending.isEmpty()) return
    SectionTitle("Connection requests")
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        pending.forEach { request ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(request.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Confirm this code matches the other device:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        request.authenticationDigits.chunked(4).joinToString(" "),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { onAccept(request.endpointId) },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Accept")
                        }
                        OutlinedButton(
                            onClick = { onReject(request.endpointId) },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Decline")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackStatusCard(
    state: GroupPlaybackState,
    nowMs: Long,
    isHost: Boolean
) {
    val track = state.currentTrack
    if (track == null) {
        if (isHost) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("No group track yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Play a song in MuseMeta or tap Share current track to send it to everyone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        return
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(44.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        track.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Text(
                        track.artist.ifBlank { "Unknown artist" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }

            val progress = state.transferProgress
            if (progress != null) {
                Text(
                    (if (isHost) "Sending to devices… " else "Receiving track… ") +
                        "${(progress.coerceIn(0f, 1f) * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium
                )
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                if (isHost && state.readyPeerCount > 0) {
                    Text(
                        "${state.readyPeerCount} device(s) ready",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val scheduled = state.scheduledAtLocalMs
            if (scheduled != null) {
                val remainingMs = (scheduled - nowMs).coerceAtLeast(0L)
                Text(
                    state.scheduledActionLabel ?: "Synchronising",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    "%.1f s".format(remainingMs / 1000.0),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            } else if (progress == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (state.isPlaying) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (state.isPlaying) "Playing in sync" else "Paused in sync",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            if (!isHost) {
                Text(
                    if (state.clockSynced) {
                        "Clock synced · offset ${state.clockOffsetMs.roundToInt()} ms"
                    } else {
                        "Synchronising clocks with the host…"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.isPlaying) {
                    Text(
                        "Timing drift: ${state.driftMs} ms" +
                            if (abs(state.driftMs) >= 30L) " · correcting" else " · in sync",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (abs(state.driftMs) >= 300L) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp)
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DiagnosticsCard(diagnostics: List<String>) {
    if (diagnostics.isEmpty()) return
    val clipboard = LocalClipboardManager.current
    SectionTitle("Diagnostics")
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Nearby log (${diagnostics.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(diagnostics.joinToString("\n")))
                }) {
                    Text("Copy")
                }
            }
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    diagnostics.takeLast(30).forEach { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                lineHeight = 13.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun NoticeCard(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ErrorCard(message: String, onDismiss: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

private fun phaseLabel(state: GroupPlaybackState): String = when (state.phase) {
    GroupPhase.IDLE -> "Ready"
    GroupPhase.HOSTING -> if (state.peers.isEmpty()) "Waiting for nearby devices to join…"
    else "${state.peers.size} device(s) connected"
    GroupPhase.DISCOVERING -> "Scanning for nearby hosts…"
    GroupPhase.CONNECTING -> "Connecting…"
    GroupPhase.CONNECTED -> if (state.role == GroupRole.HOST) {
        if (state.peers.isEmpty()) "Waiting for nearby devices to join…"
        else "Ready — play a song or share the current track"
    } else {
        "Connected — waiting for the host to play something"
    }
    GroupPhase.TRANSFERRING -> if (state.role == GroupRole.HOST) "Sending track…" else "Receiving track…"
    GroupPhase.COUNTDOWN -> state.scheduledActionLabel ?: "Synchronising…"
    GroupPhase.ACTIVE -> "Playing in sync"
    GroupPhase.ERROR -> "Unavailable"
}
