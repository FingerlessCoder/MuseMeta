package com.mymusicplayer.data.group

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import com.mymusicplayer.data.audio.MusicPlayerController
import com.mymusicplayer.data.audio.PlaybackCommand
import com.mymusicplayer.data.audio.PlaybackMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * Coordinates an ad-hoc offline group playback session over Nearby Connections.
 *
 * Host: advertises P2P_STAR, shares the current audio file with every follower,
 * schedules PLAY/PAUSE/SEEK/STOP at a shared host-clock instant, sends sync beats.
 * Follower: discovers/joins the host, receives the file into app-private storage,
 * plays its own local copy, aligns its clock via ping/pong, applies scheduled
 * commands at the same instant and corrects drift with micro speed adjustments.
 */
class GroupPlaybackManager(
    context: Context,
    private val controller: MusicPlayerController
) {
    companion object {
        private const val TAG = "GroupPlayback"

        private const val LEAD_PLAY_MS = 1_500L
        private const val LEAD_RESUME_MS = 800L
        private const val LEAD_SEEK_MS = 450L
        private const val LEAD_PAUSE_MS = 300L
        private const val LEAD_STOP_MS = 250L

        private const val CLOCK_BURST = 5
        private const val CLOCK_BURST_SPACING_MS = 60L
        private const val CLOCK_REFRESH_MS = 10_000L
        private const val CLOCK_STALE_MS = 60_000L

        private const val SYNC_BEAT_INTERVAL_MS = 1_000L
        private const val TRANSFER_TIMEOUT_MS = 30_000L
        private const val SEEK_END_GUARD_MS = 2_000L
        private const val PAUSED_SEEK_TOLERANCE_MS = 120L
        private const val TIGHT_ALIGN_THRESHOLD_MS = 45L

        /**
         * Synchronisation notes: the host waits until both its own player and
         * every follower have reported READY before choosing the shared start
         * instant, and [MusicPlayerController.applyTransport] skips redundant
         * seeks when the player is already at the target position. Followers
         * also hard-align during the first few seconds after a scheduled start.
         * Even so, different devices can have slightly different audio output
         * pipeline latency (roughly tens to ~200 ms); that residual offset is
         * device-dependent and cannot be removed purely in app code. It is
         * corrected by the startup sync burst and is an accepted minor limitation.
         */
        private const val ART_CHUNK_SIZE = 12_000
        private const val ART_WAIT_TIMEOUT_MS = 2_500L

        private const val TRANSPORT_UNAVAILABLE_MESSAGE =
            "Group playback is unavailable: neither Nearby Connections nor local Wi-Fi networking could start."
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val transport: GroupTransport = CompositeGroupTransport(appContext)
    private val json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val localName: String = (Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android device").take(40)

    private val _state = MutableStateFlow(GroupPlaybackState(localDeviceName = localName))
    val state: StateFlow<GroupPlaybackState> = _state.asStateFlow()

    private val diagnosticTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /**
     * Appends a timestamped line to the rolling diagnostics list shown in the
     * Group Playback screen. Useful for debugging Nearby discovery on devices
     * where adb logcat is not available.
     */
    private fun appendDiagnostic(message: String) {
        val line = "${diagnosticTimeFormat.format(Date())} $message"
        Log.d(TAG, message)
        _state.update { current ->
            current.copy(diagnostics = (current.diagnostics + line).takeLast(80))
        }
    }

    private fun resetDiagnostics(title: String) {
        _state.update { it.copy(diagnostics = emptyList()) }
        appendDiagnostic("=== $title ===")
        GroupPermissions.diagnosticSummary(appContext).forEach(::appendDiagnostic)
    }

    // ── Connection bookkeeping ──
    private val peerNames = linkedMapOf<String, String>()
    private val knownNames = mutableMapOf<String, String>()
    private val pendingAuth = linkedMapOf<String, PendingConnection>()
    private val discoveredNames = linkedMapOf<String, String>()
    private var hostEndpointId: String? = null

    // ── Clock sync (follower side) ──
    private var clockOffsetMs = 0.0
    private var clockBestRttMs = Long.MAX_VALUE
    private var clockHasSample = false
    private var lastClockAcceptMs = 0L
    private var pingCounter = 0L
    private val pendingPings = mutableMapOf<Long, Long>()

    // ── Jobs ──
    private var transportJob: Job? = null
    private var transferTimeoutJob: Job? = null
    private var syncBeatJob: Job? = null
    private var clockJob: Job? = null

    // ── Host transfer / sync state ──
    private data class ShareQueue(
        val paths: List<String>,
        val startIndex: Int,
        val trackIds: List<Long>?,
        val titles: List<String?>?,
        val artists: List<String?>?,
        val albumArtPaths: List<String?>?,
        val albums: List<String?>? = null
    )

    private data class ActiveTrack(
        val info: GroupTrackInfo,
        val file: File,
        val localPath: String,
        val awaiting: MutableSet<String>,
        val ready: MutableSet<String> = mutableSetOf(),
        var syncStarted: Boolean = false,
        val prepareHostQueue: ShareQueue? = null,
        val artBytes: ByteArray? = null
    )

    private var activeTrack: ActiveTrack? = null
    private var preparingShare: ActiveTrack? = null
    private var pendingHostCommand: TransportCommandMessage? = null
    private var activeLocalItemPath: String? = null
    private var tightAlignUntilMs = 0L
    private val uploadProgress = mutableMapOf<String, Pair<Long, Long>>()

    // ── Follower transfer state ──
    private var announcedTrack: GroupTrackInfo? = null
    private var followerLocalPath: String? = null
    private var preparedTransferId: String? = null
    private var incomingFileTemp: File? = null
    private var incomingFilePayloadEndpoint: String? = null
    private var incomingFileCompleted = false
    private var transferProcessingStarted = false

    // ── Follower album art state ──
    private var followerArtPath: String? = null
    private val incomingArtChunks = mutableMapOf<Int, ByteArray>()
    private var incomingArtTotalChunks = 0
    private var incomingArtCompleted = false

    // ── Public API ──────────────────────────────────────────────────────────

    fun startHosting() {
        if (_state.value.isInSession) return
        resetDiagnostics("Start hosting as $localName")
        if (!transport.isAvailable()) {
            appendDiagnostic("No group transport available")
            _state.update { it.copy(phase = GroupPhase.ERROR, lastError = TRANSPORT_UNAVAILABLE_MESSAGE) }
            return
        }
        GroupPermissions.radiosUnavailableMessage(appContext)?.let { message ->
            appendDiagnostic("Radio preflight failed: $message")
            _state.update { it.copy(phase = GroupPhase.ERROR, lastError = message) }
            return
        }
        _state.update {
            it.copy(
                role = GroupRole.HOST,
                phase = GroupPhase.HOSTING,
                localDeviceName = localName,
                lastError = null,
                statusMessage = "Waiting for nearby devices to join…"
            )
        }
        appendDiagnostic("Calling group transports startAdvertising (Nearby + LAN)")
        val started = runCatching { transport.startAdvertising(localName) }.getOrElse { error ->
            appendDiagnostic("startAdvertising threw: ${error.message}")
            resetToIdle("Could not start hosting: ${error.message ?: "transport error"}")
            return
        }
        started.addOnSuccessListener {
            Log.i(TAG, "startAdvertising succeeded")
            appendDiagnostic("Group transports startAdvertising started")
        }
        started.addOnFailureListener { error ->
            Log.w(TAG, "startAdvertising failed", error)
            appendDiagnostic("startAdvertising FAILED: ${error.message ?: error.javaClass.simpleName}")
            scope.launch {
                if (_state.value.role == GroupRole.HOST && peerNames.isEmpty()) {
                    transport.cleanup()
                    resetToIdle("Could not start hosting: ${error.message ?: "transport error"}")
                }
            }
        }
    }

    fun startJoining() {
        if (_state.value.isInSession) return
        resetDiagnostics("Start joining as $localName")
        if (!transport.isAvailable()) {
            appendDiagnostic("No group transport available")
            _state.update { it.copy(phase = GroupPhase.ERROR, lastError = TRANSPORT_UNAVAILABLE_MESSAGE) }
            return
        }
        GroupPermissions.radiosUnavailableMessage(appContext)?.let { message ->
            appendDiagnostic("Radio preflight failed: $message")
            _state.update { it.copy(phase = GroupPhase.ERROR, lastError = message) }
            return
        }
        _state.update {
            it.copy(
                role = GroupRole.FOLLOWER,
                phase = GroupPhase.DISCOVERING,
                localDeviceName = localName,
                discoveredHosts = emptyList(),
                pendingConnections = emptyList(),
                lastError = null,
                statusMessage = "Looking for nearby hosts…"
            )
        }
        appendDiagnostic("Calling group transports startDiscovery (Nearby + LAN, service=${GroupProtocol.SERVICE_ID})")
        val started = runCatching { transport.startDiscovery() }.getOrElse { error ->
            appendDiagnostic("startDiscovery threw: ${error.message}")
            resetToIdle("Could not start scanning: ${error.message ?: "transport error"}")
            return
        }
        started.addOnSuccessListener {
            Log.i(TAG, "startDiscovery succeeded")
            appendDiagnostic("Group transports startDiscovery started")
        }
        started.addOnFailureListener { error ->
            Log.w(TAG, "startDiscovery failed", error)
            appendDiagnostic("startDiscovery FAILED: ${error.message ?: error.javaClass.simpleName}")
            scope.launch {
                if (_state.value.role == GroupRole.FOLLOWER && hostEndpointId == null) {
                    transport.cleanup()
                    resetToIdle("Could not start scanning: ${error.message ?: "transport error"}")
                }
            }
        }
    }

    fun connectToHost(endpointId: String) {
        if (_state.value.role != GroupRole.FOLLOWER || hostEndpointId != null) return
        val name = discoveredNames[endpointId] ?: return
        knownNames[endpointId] = name
        _state.update {
            it.copy(
                phase = GroupPhase.CONNECTING,
                statusMessage = "Connecting to $name…",
                lastError = null
            )
        }
        val request = runCatching { transport.requestConnection(localName, endpointId) }.getOrElse { error ->
            _state.update {
                it.copy(phase = GroupPhase.DISCOVERING, lastError = "Could not connect: ${error.message}")
            }
            return
        }
        request.addOnFailureListener { error ->
            scope.launch {
                if (_state.value.role == GroupRole.FOLLOWER && hostEndpointId == null) {
                    _state.update {
                        it.copy(
                            phase = GroupPhase.DISCOVERING,
                            lastError = "Could not connect: ${error.message ?: "Nearby error"}"
                        )
                    }
                }
            }
        }
    }

    fun acceptConnection(endpointId: String) {
        val pending = pendingAuth.remove(endpointId) ?: return
        publishPending()
        val accepted = runCatching { transport.acceptConnection(endpointId) }.getOrElse { error ->
            _state.update { it.copy(lastError = "Could not accept connection: ${error.message}") }
            return
        }
        accepted.addOnFailureListener { error ->
            scope.launch {
                pendingAuth.remove(endpointId)
                publishPending()
                _state.update { it.copy(statusMessage = "Connection with ${pending.name} failed: ${error.message}") }
            }
        }
    }

    fun rejectConnection(endpointId: String) {
        val pending = pendingAuth.remove(endpointId) ?: return
        knownNames.remove(endpointId)
        runCatching { transport.rejectConnection(endpointId) }
        publishPending()
        if (_state.value.role == GroupRole.FOLLOWER) {
            _state.update {
                it.copy(
                    phase = if (hostEndpointId == null) GroupPhase.DISCOVERING else it.phase,
                    statusMessage = "Declined connection with ${pending.name}."
                )
            }
        }
    }

    fun endSession() {
        val current = _state.value
        if (!current.isInSession && current.phase != GroupPhase.ERROR) return
        val wasFollower = current.role == GroupRole.FOLLOWER
        transport.cleanup()
        if (wasFollower) {
            controller.runBypassingGate {
                controller.resetPlaybackSpeed()
                controller.clearQueue()
            }
        } else if (current.role == GroupRole.HOST) {
            controller.runBypassingGate { controller.resetPlaybackSpeed() }
        }
        resetToIdle()
    }

    /** Re-syncs existing followers, or starts sharing the currently loaded track. */
    fun shareCurrentTrack() {
        if (_state.value.role != GroupRole.HOST) return
        val share = activeTrack
        if (share != null) {
            if (!share.syncStarted) {
                _state.update { it.copy(statusMessage = "Still sending the track to connected devices…") }
                return
            }
            if (peerNames.isEmpty()) {
                _state.update { it.copy(statusMessage = "No devices connected yet.") }
                return
            }
            // Devices that connected mid-session get the file and then join on the next beat.
            peerNames.keys.filter { it !in share.ready && it !in share.awaiting }.forEach { endpointId ->
                share.awaiting.add(endpointId)
                announceAndSendFile(endpointId, share)
            }
            if (share.ready.isNotEmpty()) {
                val playing = controller.playbackState.value.isPlaying
                val position = controller.getCurrentPosition()
                val target = if (playing) position + LEAD_SEEK_MS else position
                hostSchedule(
                    action = TransportAction.SEEK,
                    positionMs = clampToItemEnd(target),
                    playingAfter = playing,
                    leadMs = LEAD_SEEK_MS,
                    label = "Re-syncing playback"
                )
            } else {
                _state.update { it.copy(statusMessage = "Waiting for devices to receive the track…") }
            }
            return
        }
        if (peerNames.isEmpty()) {
            _state.update {
                it.copy(statusMessage = "Connect a device first, then play a song or tap Share current track.")
            }
            return
        }
        val item = controller.getCurrentQueueItem()
        if (item == null) {
            _state.update { it.copy(statusMessage = "Play a song first, then share it with the group.") }
            return
        }
        hostBeginShare(
            localPath = item.filePath,
            title = item.title,
            artist = item.artist,
            durationMs = controller.getDuration(),
            queue = null
        )
    }

    fun reportPermissionDenied() {
        _state.update {
            it.copy(
                phase = if (it.isInSession) it.phase else GroupPhase.IDLE,
                lastError = "Nearby devices permission is required to host or join a group session."
            )
        }
    }

    fun reportUnavailable(reason: String) {
        _state.update { it.copy(lastError = reason) }
    }

    fun clearError() {
        _state.update {
            it.copy(
                lastError = null,
                phase = if (it.isInSession) it.phase else GroupPhase.IDLE
            )
        }
    }

    // ── Command gate ────────────────────────────────────────────────────────

    private fun handleCommand(command: PlaybackCommand): Boolean {
        return when (_state.value.role) {
            GroupRole.HOST -> handleHostCommand(command)
            GroupRole.FOLLOWER -> handleFollowerCommand(command)
            GroupRole.NONE -> false
        }
    }

    private fun handleHostCommand(command: PlaybackCommand): Boolean {
        if (peerNames.isEmpty()) return false
        when (command) {
            is PlaybackCommand.PlayQueue -> {
                if (command.trackPaths.isEmpty()) return false
                val startIndex = command.startIndex.coerceIn(0, command.trackPaths.lastIndex)
                val path = command.trackPaths[startIndex]
                hostBeginShare(
                    localPath = path,
                    title = command.titles?.getOrNull(startIndex),
                    artist = command.artists?.getOrNull(startIndex),
                    durationMs = 0L,
                    queue = ShareQueue(
                        paths = command.trackPaths,
                        startIndex = startIndex,
                        trackIds = command.trackIds,
                        titles = command.titles,
                        artists = command.artists,
                        albumArtPaths = command.albumArtPaths,
                        albums = command.albums
                    ),
                    album = command.albums?.getOrNull(startIndex),
                    albumArtPath = command.albumArtPaths?.getOrNull(startIndex)
                )
            }
            PlaybackCommand.TogglePlayPause -> {
                if (controller.playbackState.value.isPlaying) hostPause() else hostResume()
            }
            is PlaybackCommand.Seek -> hostSeek(command.positionMs)
            PlaybackCommand.SkipNext -> hostSkip(next = true)
            PlaybackCommand.SkipPrevious -> hostSkip(next = false)
            is PlaybackCommand.JumpToQueueIndex -> hostJump(command.index)
            PlaybackCommand.CyclePlaybackMode -> {
                controller.runBypassingGate { controller.cyclePlaybackModeLocally() }
                broadcastPlaybackMode()
            }
            PlaybackCommand.ClearQueue -> hostStop()
        }
        return true
    }

    private fun handleFollowerCommand(command: PlaybackCommand): Boolean {
        val host = hostEndpointId ?: return false
        when (command) {
            PlaybackCommand.TogglePlayPause ->
                send(host, ControlRequestMessage(ControlAction.TOGGLE))
            is PlaybackCommand.Seek ->
                send(host, ControlRequestMessage(ControlAction.SEEK, command.positionMs.coerceAtLeast(0L)))
            PlaybackCommand.SkipNext ->
                send(host, ControlRequestMessage(ControlAction.SKIP_NEXT))
            PlaybackCommand.SkipPrevious ->
                send(host, ControlRequestMessage(ControlAction.SKIP_PREVIOUS))
            PlaybackCommand.CyclePlaybackMode ->
                send(host, ControlRequestMessage(ControlAction.CYCLE_PLAYBACK_MODE))
            PlaybackCommand.ClearQueue ->
                send(host, ControlRequestMessage(ControlAction.STOP))
            is PlaybackCommand.PlayQueue -> _state.update {
                it.copy(statusMessage = "Leave the group session to play your own music.")
            }
            is PlaybackCommand.JumpToQueueIndex -> _state.update {
                it.copy(statusMessage = "The host controls the queue during a group session.")
            }
        }
        return true
    }

    private fun broadcastPlaybackMode() {
        val message = PlaybackModeMessage(controller.getCurrentPlaybackMode().name)
        peerNames.keys.forEach { endpointId -> send(endpointId, message) }
    }

    // ── Host sharing + transport scheduling ─────────────────────────────────

    private fun onControllerItemTransition(reason: Int) {
        if (_state.value.role != GroupRole.HOST) return
        if (peerNames.isEmpty()) return
        val item = controller.getCurrentQueueItem() ?: return
        if (item.filePath == activeLocalItemPath) return
        // Auto-advance or host skip/jump: share the newly selected item.
        hostBeginShare(
            localPath = item.filePath,
            title = item.title,
            artist = item.artist,
            durationMs = 0L,
            queue = null,
            album = item.album,
            albumArtPath = item.albumArtPath
        )
    }

    private fun hostBeginShare(
        localPath: String,
        title: String?,
        artist: String?,
        durationMs: Long,
        queue: ShareQueue?,
        album: String? = null,
        albumArtPath: String? = null
    ) {
        val file = File(localPath)
        if (!file.exists() || file.length() <= 0L) {
            _state.update {
                it.copy(lastError = "Cannot share track: the audio file is not available.")
            }
            return
        }
        transportJob?.cancel()
        transportJob = null
        transferTimeoutJob?.cancel()
        transferTimeoutJob = null
        pendingHostCommand = null
        stopSyncBeats()

        val previous = activeTrack
        if (previous != null && previous.syncStarted) {
            val stopAt = System.currentTimeMillis() + LEAD_STOP_MS
            val stop = TransportCommandMessage(
                action = TransportAction.STOP,
                positionMs = 0L,
                executeAtEpochMs = stopAt,
                isPlayingAfter = false,
                trackToken = previous.info.transferId
            )
            previous.ready.forEach { send(it, stop) }
        }
        uploadProgress.clear()
        controller.runBypassingGate { controller.pausePlayback() }

        val transferId = UUID.randomUUID().toString()
        val artBytes = albumArtPath
            ?.takeIf { it.isNotBlank() }
            ?.let { path ->
                runCatching {
                    File(path.removePrefix("file://")).readBytes()
                        .takeIf { it.isNotEmpty() && it.size <= 1_000_000 }
                }.getOrNull()
            }
        val info = GroupTrackInfo(
            transferId = transferId,
            title = title?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension,
            artist = artist?.takeIf { it.isNotBlank() } ?: "Unknown artist",
            durationMs = durationMs.coerceAtLeast(0L),
            fileName = file.name,
            fileSize = file.length(),
            album = album?.takeIf { it.isNotBlank() },
            hasArt = artBytes != null
        )
        val endpoints = peerNames.keys.toSet()
        val share = ActiveTrack(
            info = info,
            file = file,
            localPath = localPath,
            awaiting = endpoints.toMutableSet(),
            prepareHostQueue = queue,
            artBytes = artBytes
        )
        activeTrack = share
        preparingShare = null
        activeLocalItemPath = localPath

        if (queue != null) {
            // Load the host's queue immediately so the sender's player/mini player
            // updates as soon as the track is selected instead of waiting for the
            // transfer and countdown. Playback still starts at the shared instant.
            controller.runBypassingGate {
                controller.playFromQueue(
                    trackPaths = queue.paths,
                    startIndex = queue.startIndex,
                    trackIds = queue.trackIds,
                    titles = queue.titles,
                    artists = queue.artists,
                    albumArtPaths = queue.albumArtPaths,
                    albums = queue.albums,
                    autoPlay = false,
                    startPositionMs = 0L
                )
            }
        }

        _state.update {
            it.copy(
                currentTrack = info,
                phase = if (endpoints.isEmpty()) GroupPhase.CONNECTED else GroupPhase.TRANSFERRING,
                transferProgress = if (endpoints.isEmpty()) null else 0f,
                readyPeerCount = 0,
                isPlaying = false,
                scheduledAtLocalMs = null,
                scheduledActionLabel = null,
                driftMs = 0L,
                lastError = null,
                statusMessage = if (endpoints.isEmpty()) "No devices connected."
                else "Sending track to ${endpoints.size} device(s)…"
            )
        }
        if (endpoints.isEmpty()) {
            startInitialPlayback(share)
            return
        }
        endpoints.forEach { endpointId -> announceAndSendFile(endpointId, share) }
        transferTimeoutJob = scope.launch {
            delay(TRANSFER_TIMEOUT_MS)
            val current = activeTrack
            if (current === share && !current.syncStarted && current.awaiting.isNotEmpty()) {
                val timedOut = current.awaiting.size
                current.awaiting.clear()
                uploadProgress.clear()
                if (current.ready.isNotEmpty()) {
                    _state.update {
                        it.copy(statusMessage = "$timedOut device(s) did not confirm the track in time.")
                    }
                    startInitialPlayback(current)
                } else {
                    activeTrack = null
                    _state.update {
                        it.copy(
                            phase = GroupPhase.CONNECTED,
                            currentTrack = null,
                            transferProgress = null,
                            isPlaying = false,
                            readyPeerCount = 0,
                            statusMessage = "Track transfer timed out. Try sharing again."
                        )
                    }
                }
            }
        }
    }

    private fun announceAndSendFile(endpointId: String, share: ActiveTrack) {
        send(
            endpointId,
            TrackAnnounceMessage(
                transferId = share.info.transferId,
                title = share.info.title,
                artist = share.info.artist,
                durationMs = share.info.durationMs,
                fileName = share.info.fileName,
                fileSize = share.info.fileSize,
                album = share.info.album,
                hasArt = share.artBytes != null
            )
        )
        send(endpointId, PlaybackModeMessage(controller.getCurrentPlaybackMode().name))
        val art = share.artBytes
        if (art != null && art.isNotEmpty()) {
            val totalChunks = (art.size + ART_CHUNK_SIZE - 1) / ART_CHUNK_SIZE
            for (index in 0 until totalChunks) {
                val start = index * ART_CHUNK_SIZE
                val end = minOf(start + ART_CHUNK_SIZE, art.size)
                val encoded = Base64.encodeToString(art.copyOfRange(start, end), Base64.NO_WRAP)
                send(
                    endpointId,
                    TrackArtChunkMessage(
                        transferId = share.info.transferId,
                        chunkIndex = index,
                        totalChunks = totalChunks,
                        data = encoded
                    )
                )
            }
        }
        val task = transport.sendFile(endpointId, share.file)
        task.addOnFailureListener { error ->
            scope.launch { onPeerTransferFailed(endpointId, share, error.message ?: "Could not send file") }
        }
    }

    private fun onPeerTransferFailed(endpointId: String, share: ActiveTrack, reason: String) {
        if (activeTrack !== share) return
        share.awaiting.remove(endpointId)
        share.ready.remove(endpointId)
        uploadProgress.remove(endpointId)
        publishHostUploadProgress()
        _state.update {
            it.copy(
                statusMessage = "${peerNames[endpointId] ?: "A device"} could not receive the track: $reason",
                readyPeerCount = share.ready.size
            )
        }
        if (!share.syncStarted && share.awaiting.isEmpty()) {
            if (share.ready.isNotEmpty()) {
                startInitialPlayback(share)
            } else {
                activeTrack = null
                _state.update {
                    it.copy(
                        phase = GroupPhase.CONNECTED,
                        currentTrack = null,
                        transferProgress = null,
                        isPlaying = false,
                        readyPeerCount = 0
                    )
                }
            }
        }
    }

    private fun onTrackReady(endpointId: String, message: TrackReadyMessage) {
        val share = activeTrack ?: return
        if (message.transferId != share.info.transferId) return
        if (!message.ok) {
            onPeerTransferFailed(endpointId, share, message.reason ?: "Device could not save the track")
            return
        }
        if (endpointId !in share.awaiting && endpointId !in peerNames) return
        val wasReadyEmpty = share.ready.isEmpty()
        share.awaiting.remove(endpointId)
        share.ready.add(endpointId)
        uploadProgress.remove(endpointId)
        _state.update { it.copy(readyPeerCount = share.ready.size) }
        if (!share.syncStarted) {
            if (share.awaiting.isEmpty()) startInitialPlayback(share)
        } else {
            // While the host is still preparing this track for the first
            // broadcast, the upcoming PLAY command will include the new peer.
            if (preparingShare === share) return
            if (wasReadyEmpty) startSyncBeats()
            syncSinglePeerToCurrentState(endpointId, share)
        }
    }

    private fun startInitialPlayback(share: ActiveTrack) {
        if (activeTrack !== share || share.syncStarted) return
        share.syncStarted = true
        preparingShare = share
        transferTimeoutJob?.cancel()
        transferTimeoutJob = null

        scope.launch {
            // The host queue is already loaded (autoPlay=false) in hostBeginShare
            // so the sender UI updates immediately. Just wait for decoder readiness
            // BEFORE picking the shared start instant, so both sides start without
            // buffering once the countdown expires.
            val hostReady = controller.awaitPlayerReady(5_000L)
            if (preparingShare === share) preparingShare = null
            val role = _state.value.role
            if (role != GroupRole.HOST) return@launch
            // If every peer dropped while we were preparing, finish locally
            // instead of leaving the host paused. A newer share replaces us.
            if (activeTrack !== share && activeTrack != null) return@launch
            if (!hostReady) appendDiagnostic("Host player was not ready before scheduled start.")
            val executeAtHost = System.currentTimeMillis() + LEAD_PLAY_MS
            val command = TransportCommandMessage(
                action = TransportAction.PLAY,
                positionMs = 0L,
                executeAtEpochMs = executeAtHost,
                isPlayingAfter = true,
                trackToken = share.info.transferId
            )
            pendingHostCommand = command
            share.ready.forEach { send(it, command) }
            _state.update {
                it.copy(
                    phase = GroupPhase.COUNTDOWN,
                    currentTrack = share.info,
                    transferProgress = null,
                    readyPeerCount = share.ready.size,
                    scheduledAtLocalMs = executeAtHost,
                    scheduledActionLabel = "Starting on all devices",
                    isPlaying = false
                )
            }
            scheduleLocalExecution(executeAtHost) {
                if (pendingHostCommand === command) pendingHostCommand = null
                controller.runBypassingGate { controller.applyTransport(0L, true) }
                val hasPeers = peerNames.isNotEmpty()
                if (!hasPeers) {
                    activeTrack = null
                    activeLocalItemPath = null
                }
                _state.update {
                    it.copy(
                        phase = if (hasPeers) GroupPhase.ACTIVE else GroupPhase.CONNECTED,
                        currentTrack = if (hasPeers) share.info else null,
                        isPlaying = true,
                        readyPeerCount = if (hasPeers) share.ready.size else 0,
                        scheduledAtLocalMs = null,
                        scheduledActionLabel = null,
                        transferProgress = null,
                        driftMs = 0L
                    )
                }
                if (hasPeers) startSyncBeats()
            }
        }
    }

    private fun syncSinglePeerToCurrentState(endpointId: String, share: ActiveTrack) {
        val pending = pendingHostCommand
        if (pending != null) {
            // A scheduled command is still counting down: give the new device the same instant.
            send(endpointId, pending)
            return
        }
        val playing = controller.playbackState.value.isPlaying
        val lead = if (playing) LEAD_PLAY_MS else LEAD_PAUSE_MS
        val now = System.currentTimeMillis()
        val currentPos = controller.getCurrentPosition()
        val targetPos = if (playing) currentPos + lead else currentPos
        val command = TransportCommandMessage(
            action = if (playing) TransportAction.PLAY else TransportAction.PAUSE,
            positionMs = targetPos.coerceAtLeast(0L),
            executeAtEpochMs = now + lead,
            isPlayingAfter = playing,
            trackToken = share.info.transferId
        )
        send(endpointId, command)
        _state.update {
            it.copy(statusMessage = "Synced ${peerNames[endpointId] ?: "new device"} to the current track.")
        }
    }

    private fun hostPause() {
        val share = activeTrack
        if (share == null || !share.syncStarted) {
            controller.runBypassingGate { controller.pausePlayback() }
            _state.update { it.copy(isPlaying = false) }
            return
        }
        if (!controller.playbackState.value.isPlaying) return
        val position = clampToItemEnd(controller.getCurrentPosition() + LEAD_PAUSE_MS)
        hostSchedule(TransportAction.PAUSE, position, playingAfter = false, leadMs = LEAD_PAUSE_MS, label = "Pausing")
    }

    private fun hostResume() {
        val share = activeTrack
        if (share == null) {
            // No active shared track: resume the host's local queue directly.
            controller.runBypassingGate {
                controller.applyTransport(controller.getCurrentPosition(), true)
            }
            _state.update { it.copy(isPlaying = controller.playbackState.value.isPlaying) }
            return
        }
        if (!share.syncStarted) return
        if (controller.playbackState.value.isPlaying) return
        hostSchedule(
            action = TransportAction.PLAY,
            positionMs = controller.getCurrentPosition(),
            playingAfter = true,
            leadMs = LEAD_RESUME_MS,
            label = "Resuming"
        )
    }

    private fun hostSeek(positionMs: Long) {
        val share = activeTrack
        if (share == null || !share.syncStarted) {
            controller.runBypassingGate { controller.seekTo(positionMs) }
            return
        }
        val playing = controller.playbackState.value.isPlaying
        val lead = LEAD_SEEK_MS
        val target = clampToItemEnd(positionMs.coerceAtLeast(0L) + if (playing) lead else 0L)
        hostSchedule(TransportAction.SEEK, target, playingAfter = playing, leadMs = lead, label = "Seeking")
    }

    private fun hostStop() {
        val share = activeTrack
        transportJob?.cancel()
        transportJob = null
        transferTimeoutJob?.cancel()
        transferTimeoutJob = null
        pendingHostCommand = null
        stopSyncBeats()
        if (share == null) {
            controller.runBypassingGate { controller.clearQueue() }
            _state.update {
                it.copy(
                    phase = GroupPhase.CONNECTED,
                    currentTrack = null,
                    isPlaying = false,
                    scheduledAtLocalMs = null,
                    scheduledActionLabel = null,
                    transferProgress = null,
                    driftMs = 0L
                )
            }
            return
        }
        hostSchedule(TransportAction.STOP, 0L, playingAfter = false, leadMs = LEAD_STOP_MS, label = "Stopping")
    }

    private fun hostSkip(next: Boolean) {
        val share = activeTrack
        if (share == null || !share.syncStarted) {
            controller.runBypassingGate {
                if (next) controller.skipToNext() else controller.skipToPrevious()
            }
            return
        }
        // The resulting media-item transition is picked up by onControllerItemTransition
        // and shared as a fresh synchronised track.
        controller.runBypassingGate {
            if (next) controller.skipToNext() else controller.skipToPrevious()
        }
    }

    private fun hostJump(index: Int) {
        controller.runBypassingGate { controller.jumpToQueueIndex(index) }
    }

    private fun hostSchedule(
        action: TransportAction,
        positionMs: Long,
        playingAfter: Boolean,
        leadMs: Long,
        label: String
    ) {
        val share = activeTrack
        val executeAtHost = System.currentTimeMillis() + leadMs
        val command = TransportCommandMessage(
            action = action,
            positionMs = positionMs.coerceAtLeast(0L),
            executeAtEpochMs = executeAtHost,
            isPlayingAfter = playingAfter,
            trackToken = share?.info?.transferId
        )
        pendingHostCommand = command
        share?.ready?.forEach { send(it, command) }
        _state.update {
            it.copy(
                phase = GroupPhase.COUNTDOWN,
                scheduledAtLocalMs = executeAtHost,
                scheduledActionLabel = label
            )
        }
        scheduleLocalExecution(executeAtHost) {
            if (pendingHostCommand === command) pendingHostCommand = null
            controller.runBypassingGate {
                when (action) {
                    TransportAction.PLAY -> controller.applyTransport(positionMs, true)
                    TransportAction.PAUSE -> controller.applyTransport(positionMs, false)
                    TransportAction.SEEK -> controller.applyTransport(positionMs, playingAfter)
                    TransportAction.STOP -> controller.clearQueue()
                }
                controller.resetPlaybackSpeed()
            }
            val hasPeers = peerNames.isNotEmpty()
            if (action == TransportAction.STOP || !hasPeers) {
                activeTrack = null
                activeLocalItemPath = null
                stopSyncBeats()
            }
            _state.update {
                it.copy(
                    scheduledAtLocalMs = null,
                    scheduledActionLabel = null,
                    isPlaying = action != TransportAction.STOP && playingAfter,
                    phase = if (action == TransportAction.STOP || !playingAfter || !hasPeers) GroupPhase.CONNECTED else GroupPhase.ACTIVE,
                    driftMs = 0L,
                    currentTrack = if (action == TransportAction.STOP || !hasPeers) null else it.currentTrack
                )
            }
        }
    }

    private fun clampToItemEnd(positionMs: Long): Long {
        val duration = controller.getDuration()
        if (duration <= 0L) return positionMs.coerceAtLeast(0L)
        val maxPosition = if (duration > SEEK_END_GUARD_MS) duration - SEEK_END_GUARD_MS
        else (duration - 100L).coerceAtLeast(0L)
        return positionMs.coerceIn(0L, maxPosition)
    }

    private fun scheduleLocalExecution(executeAtLocalMs: Long, block: () -> Unit) {
        transportJob?.cancel()
        transportJob = scope.launch {
            val wait = executeAtLocalMs - System.currentTimeMillis()
            if (wait > 0L) delay(wait)
            block()
        }
    }

    // ── Follower: scheduled transport + sync beats ──────────────────────────

    private fun onFollowerTransport(message: TransportCommandMessage) {
        val info = announcedTrack
        if (message.trackToken != null && message.trackToken != info?.transferId) return
        if (message.action != TransportAction.STOP && info == null) return
        val localExecuteAt = GroupSyncMath.hostToLocal(message.executeAtEpochMs, clockOffsetMs)
        val now = System.currentTimeMillis()
        Log.d(
            TAG,
            "[follower] transport ${message.action} pos=${message.positionMs} playAfter=${message.isPlayingAfter} " +
                "in ${localExecuteAt - now}ms (offset=$clockOffsetMs)"
        )
        val label = when (message.action) {
            TransportAction.PLAY -> if (message.positionMs == 0L) "Starting playback" else "Resuming"
            TransportAction.PAUSE -> "Pausing"
            TransportAction.SEEK -> "Seeking"
            TransportAction.STOP -> "Stopping"
        }
        if (message.action == TransportAction.PLAY || message.action == TransportAction.SEEK) {
            ensureFollowerPrepared()
        }
        transportJob?.cancel()
        _state.update {
            it.copy(
                phase = GroupPhase.COUNTDOWN,
                scheduledAtLocalMs = localExecuteAt,
                scheduledActionLabel = label
            )
        }
        transportJob = scope.launch {
            val wait = localExecuteAt - System.currentTimeMillis()
            if (wait > 0L) delay(wait)
            applyFollowerTransport(message)
        }
    }

    private fun ensureFollowerPrepared() {
        val info = announcedTrack ?: return
        val path = followerLocalPath ?: return
        if (preparedTransferId == info.transferId && File(path).exists()) {
            Log.d(TAG, "[follower] prepare skipped (already ready) transfer=${info.transferId}")
            return
        }
        val syntheticId = GroupProtocol.SYNTHETIC_TRACK_ID_BASE +
            (info.transferId.hashCode().toLong() and 0x3FFF_FFFFL)
        controller.runBypassingGate {
            controller.playFromQueue(
                trackPaths = listOf(path),
                startIndex = 0,
                trackIds = listOf(syntheticId),
                titles = listOf(info.title),
                artists = listOf(info.artist),
                albumArtPaths = listOf(followerArtPath),
                albums = listOf(info.album),
                autoPlay = false,
                startPositionMs = 0L
            )
        }
        preparedTransferId = info.transferId
        activeLocalItemPath = path
        Log.d(
            TAG,
            "[follower] prepared transfer=${info.transferId} syntheticId=$syntheticId path=$path " +
                "cached=${controller.getCachedTrackInfo(syntheticId) != null} " +
                "playerState=${controller.playbackState.value.let { "${it.currentTrackId}/${it.duration}" }}"
        )
    }

    private fun applyFollowerTransport(message: TransportCommandMessage) {
        if (message.trackToken != null && message.trackToken != announcedTrack?.transferId) {
            // A newer track superseded this command while it was waiting for its instant.
            return
        }
        if (message.action != TransportAction.STOP && preparedTransferId != announcedTrack?.transferId) {
            ensureFollowerPrepared()
        }
        val beforePos = controller.getCurrentPosition()
        val beforePlaying = controller.playbackState.value.isPlaying
        when (message.action) {
            TransportAction.PLAY -> controller.runBypassingGate {
                controller.applyTransport(message.positionMs, true)
            }
            TransportAction.PAUSE -> controller.runBypassingGate {
                controller.applyTransport(message.positionMs, false)
            }
            TransportAction.SEEK -> controller.runBypassingGate {
                controller.applyTransport(message.positionMs, message.isPlayingAfter)
            }
            TransportAction.STOP -> controller.runBypassingGate { controller.clearQueue() }
        }
        controller.runBypassingGate { controller.resetPlaybackSpeed() }
        val stopped = message.action == TransportAction.STOP
        val playingAfter = !stopped && message.isPlayingAfter
        tightAlignUntilMs = if (playingAfter) System.currentTimeMillis() + 3_000L else 0L
        Log.d(
            TAG,
            "[follower] applied ${message.action} target=${message.positionMs} " +
                "posBefore=$beforePos playingBefore=$beforePlaying " +
                "-> posAfter=${controller.getCurrentPosition()} playing=${controller.playbackState.value.isPlaying} " +
                "trackId=${controller.playbackState.value.currentTrackId} tightUntil=${tightAlignUntilMs - System.currentTimeMillis()}ms"
        )
        if (stopped) {
            preparedTransferId = null
            followerLocalPath = null
            followerArtPath = null
            announcedTrack = null
            clearIncomingArt()
        }
        _state.update {
            it.copy(
                scheduledAtLocalMs = null,
                scheduledActionLabel = null,
                isPlaying = playingAfter,
                phase = if (stopped || !playingAfter) GroupPhase.CONNECTED else GroupPhase.ACTIVE,
                driftMs = 0L,
                transferProgress = null,
                currentTrack = if (stopped) null else it.currentTrack
            )
        }
    }

    private fun onTrackAnnounce(message: TrackAnnounceMessage) {
        val info = GroupTrackInfo(
            transferId = message.transferId,
            title = message.title,
            artist = message.artist,
            durationMs = message.durationMs,
            fileName = message.fileName,
            fileSize = message.fileSize,
            album = message.album,
            hasArt = message.hasArt
        )
        val previous = announcedTrack
        Log.d(
            TAG,
            "[follower] announce transfer=${info.transferId} title='${info.title}' " +
                "album='${info.album}' hasArt=${message.hasArt} prev=${previous?.transferId}"
        )
        if (previous != null && previous.transferId != info.transferId) {
            // Host moved to another track: silence the old local copy until the new one is scheduled.
            controller.runBypassingGate {
                controller.pausePlayback()
                controller.resetPlaybackSpeed()
            }
            transportJob?.cancel()
            transportJob = null
            preparedTransferId = null
            followerLocalPath = null
            followerArtPath = null
            tightAlignUntilMs = 0L
            clearIncomingTransfer()
            clearIncomingArt()
        }
        if (previous == null || previous.transferId != info.transferId) {
            followerArtPath = null
            clearIncomingArt()
        }
        announcedTrack = info
        _state.update {
            it.copy(
                currentTrack = info,
                phase = GroupPhase.TRANSFERRING,
                transferProgress = 0f,
                scheduledAtLocalMs = null,
                scheduledActionLabel = null,
                isPlaying = false,
                driftMs = 0L
            )
        }
        maybeStartIncomingCopy()
    }

    private fun clearIncomingTransfer() {
        incomingFileTemp?.let { temp -> runCatching { if (temp.exists()) temp.delete() } }
        incomingFileTemp = null
        incomingFilePayloadEndpoint = null
        incomingFileCompleted = false
        transferProcessingStarted = false
    }

    private fun clearIncomingArt() {
        incomingArtChunks.clear()
        incomingArtTotalChunks = 0
        incomingArtCompleted = false
    }

    private fun onTrackArtChunk(endpointId: String, message: TrackArtChunkMessage) {
        if (_state.value.role != GroupRole.FOLLOWER || endpointId != hostEndpointId) return
        val info = announcedTrack ?: return
        if (message.transferId != info.transferId) return
        if (message.totalChunks <= 0 || message.chunkIndex !in 0 until message.totalChunks) return
        if (incomingArtTotalChunks != 0 && incomingArtTotalChunks != message.totalChunks) return
        val bytes = runCatching { Base64.decode(message.data, Base64.DEFAULT) }.getOrNull() ?: return
        incomingArtTotalChunks = message.totalChunks
        incomingArtChunks[message.chunkIndex] = bytes
        if (incomingArtChunks.size < incomingArtTotalChunks) return
        val assembled = ByteArrayOutputStream()
        for (index in 0 until incomingArtTotalChunks) {
            val chunk = incomingArtChunks[index] ?: return
            assembled.write(chunk)
        }
        val artBytes = assembled.toByteArray()
        if (artBytes.isEmpty()) {
            incomingArtCompleted = true
            return
        }
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val directory = File(appContext.filesDir, "group_playback").apply { mkdirs() }
                    val outFile = File(directory, "art_${sanitizeTransferId(info.transferId)}.jpg")
                    outFile.writeBytes(artBytes)
                    outFile.absolutePath
                }.getOrNull()
            }
            if (hostEndpointId != endpointId || announcedTrack?.transferId != info.transferId) return@launch
            if (saved != null) {
                followerArtPath = saved
                incomingArtCompleted = true
                Log.d(TAG, "[follower] art saved transfer=${info.transferId} bytes=${artBytes.size}")
            } else {
                incomingArtCompleted = true
                Log.w(TAG, "[follower] failed to save art transfer=${info.transferId}")
            }
        }
    }

    private fun maybeStartIncomingCopy() {
        if (_state.value.role != GroupRole.FOLLOWER) return
        val info = announcedTrack ?: return
        val temp = incomingFileTemp ?: return
        if (!incomingFileCompleted || transferProcessingStarted) return
        if (incomingFilePayloadEndpoint != hostEndpointId) return
        transferProcessingStarted = true
        copyIncomingFile(temp, info)
    }

    private fun copyIncomingFile(temp: File, info: GroupTrackInfo) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val directory = File(appContext.filesDir, "group_playback").apply { mkdirs() }
                    val extension = info.fileName.substringAfterLast('.', "")
                        .filter { it.isLetterOrDigit() }
                        .take(5)
                        .ifBlank { "audio" }
                    val outFile = File(directory, "${sanitizeTransferId(info.transferId)}.$extension")
                    temp.inputStream().use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    runCatching { temp.delete() }
                    if (outFile.length() <= 0L) error("Received file is empty")
                    outFile
                }
            }
            val host = hostEndpointId
            if (result.isSuccess) {
                if (host == null || announcedTrack?.transferId != info.transferId) return@launch
                followerLocalPath = result.getOrThrow().absolutePath
                // Album art is sent as small chunks right before the file; give
                // it a short window to finish saving so the cover is ready when
                // the receiver shows the track, without blocking forever.
                if (info.hasArt && !incomingArtCompleted) {
                    val deadline = System.currentTimeMillis() + ART_WAIT_TIMEOUT_MS
                    while (!incomingArtCompleted && System.currentTimeMillis() < deadline) {
                        delay(50L)
                    }
                    if (hostEndpointId != host || announcedTrack?.transferId != info.transferId) return@launch
                }
                // Prepare the decoder BEFORE telling the host we are ready, so
                // the host only schedules the shared start instant once both
                // sides can actually begin playing without buffering delay.
                ensureFollowerPrepared()
                val playerReady = controller.awaitPlayerReady(6_000L)
                appendDiagnostic("Follower prepared '${info.title}': playerReady=$playerReady")
                if (hostEndpointId != host || announcedTrack?.transferId != info.transferId) return@launch
                send(host, TrackReadyMessage(info.transferId, ok = true))
                _state.update {
                    it.copy(
                        phase = GroupPhase.CONNECTED,
                        transferProgress = null,
                        statusMessage = if (playerReady) {
                            "Track ready, waiting for the host to start…"
                        } else {
                            "Track saved, but the player is still buffering…"
                        },
                        isPlaying = false
                    )
                }
            } else {
                val failure = result.exceptionOrNull()?.message ?: "File transfer failed"
                if (host != null && announcedTrack?.transferId == info.transferId) {
                    send(host, TrackReadyMessage(info.transferId, ok = false, reason = failure))
                }
                _state.update {
                    it.copy(
                        phase = GroupPhase.CONNECTED,
                        transferProgress = null,
                        lastError = "Could not receive track: $failure"
                    )
                }
            }
        }
    }

    private fun onSyncBeat(message: SyncBeatMessage) {
        if (_state.value.role != GroupRole.FOLLOWER) return
        val info = announcedTrack ?: return
        if (info.transferId != preparedTransferId) return
        if (message.trackToken != null && message.trackToken != info.transferId) return
        val scheduled = _state.value.scheduledAtLocalMs
        val now = System.currentTimeMillis()
        if (scheduled != null && scheduled > now + 40L) return

        val expected = GroupSyncMath.expectedPositionMs(
            anchorPositionMs = message.anchorPositionMs,
            anchorHostEpochMs = message.anchorEpochMs,
            isPlaying = message.isPlaying,
            nowLocalMs = now,
            offsetMs = clockOffsetMs
        )
        val localPosition = controller.getCurrentPosition()
        val localPlaying = controller.playbackState.value.isPlaying
        Log.d(
            TAG,
            "[follower] beat play=${message.isPlaying} expected=$expected local=$localPosition " +
                "error=${localPosition - expected} localPlaying=$localPlaying " +
                "tight=${now < tightAlignUntilMs} trackId=${controller.playbackState.value.currentTrackId}"
        )

        if (message.isPlaying) {
            if (!localPlaying) {
                controller.runBypassingGate { controller.applyTransport(expected, true) }
                tightAlignUntilMs = now + 3_000L
                _state.update { it.copy(isPlaying = true, phase = GroupPhase.ACTIVE, driftMs = 0L) }
                return
            }
            val error = localPosition - expected
            // Right after a scheduled start the two devices can differ by a
            // small device-dependent amount (~100-200 ms). Snap immediately
            // instead of waiting for the slow micro-speed convergence.
            if (now < tightAlignUntilMs && abs(error) >= TIGHT_ALIGN_THRESHOLD_MS) {
                controller.runBypassingGate { controller.applyTransport(expected, true) }
                _state.update { it.copy(driftMs = 0L, isPlaying = true, phase = GroupPhase.ACTIVE) }
                return
            }
            val decision = GroupSyncMath.decideDrift(error, playing = true)
            when (decision.kind) {
                DriftActionKind.HARD_SEEK -> {
                    controller.runBypassingGate { controller.applyTransport(expected, true) }
                    _state.update { it.copy(driftMs = 0L, isPlaying = true, phase = GroupPhase.ACTIVE) }
                }
                DriftActionKind.MICRO_SPEED -> {
                    controller.runBypassingGate { controller.setPlaybackSpeed(decision.speed) }
                    _state.update { it.copy(driftMs = error, isPlaying = true, phase = GroupPhase.ACTIVE) }
                }
                DriftActionKind.NONE -> {
                    controller.runBypassingGate { controller.resetPlaybackSpeed() }
                    _state.update { it.copy(driftMs = 0L, isPlaying = true, phase = GroupPhase.ACTIVE) }
                }
            }
        } else {
            val error = localPosition - expected
            if (localPlaying || abs(error) > PAUSED_SEEK_TOLERANCE_MS) {
                controller.runBypassingGate {
                    controller.applyTransport(expected, false)
                    controller.resetPlaybackSpeed()
                }
            } else {
                controller.runBypassingGate { controller.resetPlaybackSpeed() }
            }
            _state.update {
                it.copy(
                    isPlaying = false,
                    phase = GroupPhase.CONNECTED,
                    driftMs = if (localPlaying) 0L else error
                )
            }
        }
    }

    private fun startSyncBeats() {
        syncBeatJob?.cancel()
        syncBeatJob = scope.launch {
            // Quick startup burst catches any initial start offset within a
            // few hundred ms, then settles into the regular 1 s beat.
            delay(250)
            sendSyncBeat()
            delay(300)
            sendSyncBeat()
            while (isActive) {
                sendSyncBeat()
                delay(SYNC_BEAT_INTERVAL_MS)
            }
        }
    }

    private fun stopSyncBeats() {
        syncBeatJob?.cancel()
        syncBeatJob = null
    }

    private fun sendSyncBeat() {
        if (_state.value.role != GroupRole.HOST) return
        val share = activeTrack ?: return
        if (!share.syncStarted) return
        val targets = share.ready.toSet()
        if (targets.isEmpty()) return
        val message = SyncBeatMessage(
            anchorPositionMs = controller.getCurrentPosition(),
            anchorEpochMs = System.currentTimeMillis(),
            isPlaying = controller.playbackState.value.isPlaying,
            trackToken = share.info.transferId
        )
        targets.forEach { send(it, message) }
    }

    // ── Clock sync (follower) ───────────────────────────────────────────────

    private fun startClockSync() {
        clockJob?.cancel()
        clockBestRttMs = Long.MAX_VALUE
        clockHasSample = false
        lastClockAcceptMs = 0L
        clockOffsetMs = 0.0
        pendingPings.clear()
        _state.update { it.copy(clockSynced = false, clockOffsetMs = 0.0) }
        clockJob = scope.launch {
            repeat(CLOCK_BURST) {
                sendClockPing()
                delay(CLOCK_BURST_SPACING_MS)
            }
            while (isActive) {
                delay(CLOCK_REFRESH_MS)
                sendClockPing()
            }
        }
    }

    private fun sendClockPing() {
        val host = hostEndpointId ?: return
        val id = ++pingCounter
        val now = System.currentTimeMillis()
        pendingPings[id] = now
        if (pendingPings.size > 32) {
            val oldest = pendingPings.keys.firstOrNull()
            if (oldest != null) pendingPings.remove(oldest)
        }
        send(host, ClockPingMessage(id, now))
    }

    private fun onClockPong(message: ClockPongMessage) {
        val t0 = pendingPings.remove(message.pingId) ?: message.t0EpochMs
        val t3 = System.currentTimeMillis()
        val sample = GroupSyncMath.clockSample(t0, message.t1EpochMs, message.t2EpochMs, t3) ?: return
        val stale = clockHasSample && (t3 - lastClockAcceptMs) > CLOCK_STALE_MS
        if (!clockHasSample || stale || sample.rttMs <= clockBestRttMs) {
            if (stale) clockBestRttMs = Long.MAX_VALUE
            clockOffsetMs = sample.offsetMs
            clockBestRttMs = sample.rttMs
            clockHasSample = true
            lastClockAcceptMs = t3
            _state.update { it.copy(clockOffsetMs = clockOffsetMs, clockSynced = true) }
        }
    }

    // ── Transport callbacks ─────────────────────────────────────────────────

    private val transportListener = object : GroupTransport.Listener {
        override fun onEndpointFound(endpointId: String, endpointName: String) {
            scope.launch {
                appendDiagnostic("Endpoint found: \"$endpointName\" ($endpointId)")
                if (_state.value.role != GroupRole.FOLLOWER || hostEndpointId != null) return@launch
                discoveredNames[endpointId] = endpointName
                _state.update {
                    it.copy(discoveredHosts = discoveredNames.map { (id, name) -> DiscoveredHost(id, name) })
                }
            }
        }

        override fun onEndpointLost(endpointId: String) {
            scope.launch {
                val name = discoveredNames[endpointId] ?: knownNames[endpointId] ?: endpointId
                appendDiagnostic("Endpoint lost: \"$name\"")
                if (discoveredNames.remove(endpointId) != null) {
                    _state.update {
                        it.copy(discoveredHosts = discoveredNames.map { (id, name) -> DiscoveredHost(id, name) })
                    }
                }
            }
        }

        override fun onConnectionInitiated(
            endpointId: String,
            endpointName: String,
            authenticationDigits: String
        ) {
            scope.launch {
                val role = _state.value.role
                appendDiagnostic("Connection initiated with \"$endpointName\" (role=$role, code=$authenticationDigits)")
                if (role == GroupRole.NONE) return@launch
                knownNames[endpointId] = endpointName
                pendingAuth[endpointId] = PendingConnection(
                    endpointId = endpointId,
                    name = endpointName,
                    authenticationDigits = authenticationDigits,
                    incoming = role == GroupRole.HOST
                )
                publishPending()
            }
        }

        override fun onConnectionResult(endpointId: String, ok: Boolean) {
            scope.launch {
                val name = knownNames[endpointId] ?: endpointId
                appendDiagnostic("Connection result with \"$name\": ok=$ok")
                handleConnectionResult(endpointId, ok)
            }
        }

        override fun onDisconnected(endpointId: String) {
            scope.launch {
                val name = knownNames[endpointId] ?: peerNames[endpointId] ?: endpointId
                appendDiagnostic("Disconnected from \"$name\"")
                handleDisconnected(endpointId)
            }
        }

        override fun onBytesReceived(endpointId: String, bytes: ByteArray) {
            handleBytesReceived(endpointId, bytes)
        }

        override fun onIncomingFileProgress(
            endpointId: String,
            payloadId: Long,
            bytesTransferred: Long,
            totalBytes: Long
        ) {
            handleIncomingFileProgress(endpointId, bytesTransferred, totalBytes)
        }

        override fun onIncomingFileFinished(endpointId: String, payloadId: Long, file: File?, error: String?) {
            handleIncomingFileFinished(endpointId, file, error)
        }

        override fun onOutgoingFileProgress(
            endpointId: String,
            payloadId: Long,
            bytesTransferred: Long,
            totalBytes: Long
        ) {
            handleOutgoingFileProgress(endpointId, bytesTransferred, totalBytes)
        }

        override fun onOutgoingFileFinished(endpointId: String, payloadId: Long, error: String?) {
            handleOutgoingFileFinished(endpointId, error)
        }
    }

    private fun publishPending() {
        _state.update { it.copy(pendingConnections = pendingAuth.values.toList()) }
    }

    private fun updatePeersState() {
        _state.update {
            it.copy(peers = peerNames.map { (id, name) -> GroupPeer(id, name) })
        }
    }

    private fun handleConnectionResult(endpointId: String, ok: Boolean) {
        val role = _state.value.role
        val name = knownNames[endpointId] ?: "Device"
        if (!ok) {
            pendingAuth.remove(endpointId)
            knownNames.remove(endpointId)
            publishPending()
            when (role) {
                GroupRole.HOST -> _state.update {
                    it.copy(statusMessage = "Connection to $name failed.")
                }
                GroupRole.FOLLOWER -> if (hostEndpointId == null) {
                    _state.update {
                        it.copy(
                            phase = GroupPhase.DISCOVERING,
                            statusMessage = "Connection to $name failed."
                        )
                    }
                }
                GroupRole.NONE -> Unit
            }
            return
        }
        when (role) {
            GroupRole.HOST -> {
                pendingAuth.remove(endpointId)
                peerNames[endpointId] = name
                publishPending()
                updatePeersState()
                _state.update { it.copy(statusMessage = "$name joined the session.") }
                send(endpointId, PlaybackModeMessage(controller.getCurrentPlaybackMode().name))
                val share = activeTrack
                if (share != null) {
                    if (endpointId !in share.ready) {
                        share.awaiting.add(endpointId)
                        if (!share.syncStarted) {
                            _state.update { it.copy(phase = GroupPhase.TRANSFERRING) }
                        }
                        announceAndSendFile(endpointId, share)
                    }
                } else {
                    // No active share (e.g. the last peer left and the host
                    // changed track locally). Share whatever is loaded NOW so a
                    // reconnecting device never receives a stale track.
                    val item = controller.getCurrentQueueItem()
                    if (item != null) {
                        hostBeginShare(
                            localPath = item.filePath,
                            title = item.title,
                            artist = item.artist,
                            durationMs = controller.getDuration(),
                            queue = null,
                            album = item.album,
                            albumArtPath = item.albumArtPath
                        )
                    }
                }
            }
            GroupRole.FOLLOWER -> {
                pendingAuth.remove(endpointId)
                discoveredNames.clear()
                transport.stopDiscovery()
                hostEndpointId = endpointId
                transportJob?.cancel()
                transportJob = null
                transferTimeoutJob?.cancel()
                transferTimeoutJob = null
                preparedTransferId = null
                followerLocalPath = null
                followerArtPath = null
                announcedTrack = null
                tightAlignUntilMs = 0L
                clearIncomingTransfer()
                clearIncomingArt()
                controller.runBypassingGate {
                    controller.pausePlayback()
                    controller.resetPlaybackSpeed()
                }
                _state.update {
                    it.copy(
                        phase = GroupPhase.CONNECTED,
                        discoveredHosts = emptyList(),
                        pendingConnections = emptyList(),
                        connectedHostName = name,
                        currentTrack = null,
                        transferProgress = null,
                        readyPeerCount = 0,
                        isPlaying = false,
                        scheduledAtLocalMs = null,
                        scheduledActionLabel = null,
                        driftMs = 0L,
                        statusMessage = "Connected to $name",
                        lastError = null
                    )
                }
                send(endpointId, HelloMessage(localName))
                startClockSync()
            }
            GroupRole.NONE -> Unit
        }
    }

    private fun handleDisconnected(endpointId: String) {
        val role = _state.value.role
        if (role == GroupRole.FOLLOWER && endpointId == hostEndpointId) {
            val hostName = _state.value.connectedHostName ?: knownNames[endpointId] ?: "host"
            transport.cleanup()
            controller.runBypassingGate {
                controller.resetPlaybackSpeed()
                controller.clearQueue()
            }
            resetToIdle("Disconnected from $hostName. The group session ended.")
            return
        }
        if (role != GroupRole.HOST) return

        val share = activeTrack
        val removedName = peerNames.remove(endpointId) ?: knownNames.remove(endpointId)
        pendingAuth.remove(endpointId)
        knownNames.remove(endpointId)
        uploadProgress.remove(endpointId)
        publishPending()
        updatePeersState()

        if (share != null) {
            share.ready.remove(endpointId)
            share.awaiting.remove(endpointId)
            if (!share.syncStarted) {
                if (share.awaiting.isEmpty()) {
                    if (share.ready.isNotEmpty()) {
                        startInitialPlayback(share)
                    } else {
                        transferTimeoutJob?.cancel()
                        transferTimeoutJob = null
                        activeTrack = null
                        _state.update {
                            it.copy(
                                phase = GroupPhase.CONNECTED,
                                currentTrack = null,
                                transferProgress = null,
                                isPlaying = false,
                                readyPeerCount = 0
                            )
                        }
                    }
                } else {
                    publishHostUploadProgress()
                }
            } else {
                _state.update { it.copy(readyPeerCount = share.ready.size) }
                if (share.ready.isEmpty()) stopSyncBeats()
            }
        }
        if (removedName != null) {
            _state.update { it.copy(statusMessage = "$removedName left the session.") }
        }
        if (peerNames.isEmpty()) {
            // Drop the old share so reconnecting devices receive the track the
            // host is actually on when they come back. Any already-scheduled
            // local transport action is still allowed to complete.
            val scheduledPending = _state.value.scheduledAtLocalMs != null
            transferTimeoutJob?.cancel()
            transferTimeoutJob = null
            uploadProgress.clear()
            preparingShare = null
            pendingHostCommand = null
            stopSyncBeats()
            activeTrack = null
            activeLocalItemPath = null
            if (!scheduledPending) {
                transportJob?.cancel()
                transportJob = null
                _state.update {
                    it.copy(
                        phase = GroupPhase.CONNECTED,
                        currentTrack = null,
                        transferProgress = null,
                        readyPeerCount = 0,
                        scheduledAtLocalMs = null,
                        scheduledActionLabel = null,
                        driftMs = 0L,
                        isPlaying = controller.playbackState.value.isPlaying
                    )
                }
            } else {
                _state.update {
                    it.copy(
                        currentTrack = null,
                        transferProgress = null,
                        readyPeerCount = 0,
                        isPlaying = false
                    )
                }
            }
        }
    }

    private fun handleBytesReceived(endpointId: String, bytes: ByteArray) {
        val text = bytes.toString(Charsets.UTF_8)
        val message = runCatching {
            json.decodeFromString<GroupWireMessage>(text)
        }.getOrNull() ?: return
        handleMessage(endpointId, message)
    }

    private fun handleIncomingFileProgress(endpointId: String, bytesTransferred: Long, totalBytes: Long) {
        if (_state.value.role != GroupRole.FOLLOWER) return
        if (endpointId != hostEndpointId) return
        if (announcedTrack == null) return
        incomingFilePayloadEndpoint = endpointId
        val progress = if (totalBytes > 0L) {
            (bytesTransferred.toFloat() / totalBytes).coerceIn(0f, 1f)
        } else 0f
        _state.update { it.copy(transferProgress = progress) }
    }

    private fun handleIncomingFileFinished(endpointId: String, file: File?, error: String?) {
        if (_state.value.role != GroupRole.FOLLOWER || endpointId != hostEndpointId) {
            file?.let { runCatching { it.delete() } }
            return
        }
        if (file == null || error != null) {
            clearIncomingTransfer()
            val failure = error ?: "File transfer failed"
            announcedTrack?.let { info ->
                send(endpointId, TrackReadyMessage(info.transferId, ok = false, reason = failure))
            }
            _state.update {
                it.copy(
                    phase = GroupPhase.CONNECTED,
                    transferProgress = null,
                    lastError = "Could not receive track: $failure"
                )
            }
            return
        }
        appendDiagnostic("Incoming file transfer complete (${file.length()} bytes)")
        if (incomingFileTemp != null && incomingFileTemp != file) {
            runCatching { incomingFileTemp?.delete() }
        }
        incomingFileTemp = file
        incomingFilePayloadEndpoint = endpointId
        incomingFileCompleted = true
        transferProcessingStarted = false
        _state.update { it.copy(transferProgress = 1f) }
        maybeStartIncomingCopy()
    }

    private fun handleOutgoingFileProgress(endpointId: String, bytesTransferred: Long, totalBytes: Long) {
        if (_state.value.role != GroupRole.HOST) return
        uploadProgress[endpointId] = bytesTransferred to totalBytes
        publishHostUploadProgress()
    }

    private fun handleOutgoingFileFinished(endpointId: String, error: String?) {
        if (_state.value.role != GroupRole.HOST) return
        uploadProgress.remove(endpointId)
        publishHostUploadProgress()
        if (error != null) {
            val share = activeTrack ?: return
            if (endpointId in share.awaiting) {
                onPeerTransferFailed(endpointId, share, error)
            }
        }
    }

    private fun publishHostUploadProgress() {
        val total = uploadProgress.values.sumOf { it.second }
        val done = uploadProgress.values.sumOf { it.first }
        val progress = if (total > 0L) (done.toFloat() / total).coerceIn(0f, 1f) else null
        _state.update { it.copy(transferProgress = progress) }
    }

    private fun handleMessage(endpointId: String, message: GroupWireMessage) {
        if (message !is ClockPingMessage && message !is ClockPongMessage && message !is SyncBeatMessage) {
            appendDiagnostic("Received ${message::class.simpleName} from $endpointId")
        }
        when (message) {
            is ClockPingMessage -> {
                if (_state.value.role == GroupRole.HOST) {
                    val t1 = System.currentTimeMillis()
                    send(
                        endpointId,
                        ClockPongMessage(message.pingId, message.t0EpochMs, t1, System.currentTimeMillis())
                    )
                }
            }
            is ClockPongMessage -> {
                if (_state.value.role == GroupRole.FOLLOWER && endpointId == hostEndpointId) {
                    onClockPong(message)
                }
            }
            is HelloMessage -> {
                if (_state.value.role == GroupRole.HOST && endpointId in peerNames) {
                    peerNames[endpointId] = message.deviceName.take(40)
                    updatePeersState()
                }
            }
            is TrackAnnounceMessage -> {
                if (_state.value.role == GroupRole.FOLLOWER && endpointId == hostEndpointId) {
                    onTrackAnnounce(message)
                }
            }
            is TrackArtChunkMessage -> onTrackArtChunk(endpointId, message)
            is PlaybackModeMessage -> {
                if (_state.value.role == GroupRole.FOLLOWER && endpointId == hostEndpointId) {
                    val mode = PlaybackMode.entries.firstOrNull { it.name == message.mode } ?: return
                    controller.runBypassingGate { controller.applyPlaybackMode(mode) }
                }
            }
            is TrackReadyMessage -> {
                if (_state.value.role == GroupRole.HOST) onTrackReady(endpointId, message)
            }
            is TransportCommandMessage -> {
                if (_state.value.role == GroupRole.FOLLOWER && endpointId == hostEndpointId) {
                    onFollowerTransport(message)
                }
            }
            is ControlRequestMessage -> {
                if (_state.value.role == GroupRole.HOST) onControlRequest(endpointId, message)
            }
            is SyncBeatMessage -> {
                if (_state.value.role == GroupRole.FOLLOWER && endpointId == hostEndpointId) {
                    onSyncBeat(message)
                }
            }
        }
    }

    private fun onControlRequest(endpointId: String, message: ControlRequestMessage) {
        if (_state.value.role != GroupRole.HOST || endpointId !in peerNames) return
        val share = activeTrack
        val ready = share?.syncStarted == true
        when (message.action) {
            ControlAction.TOGGLE -> if (ready) {
                if (controller.playbackState.value.isPlaying) hostPause() else hostResume()
            }
            ControlAction.PAUSE -> if (ready) hostPause()
            ControlAction.RESUME -> if (ready) hostResume()
            ControlAction.SEEK -> if (ready) hostSeek(message.positionMs)
            ControlAction.STOP -> if (share != null) hostStop()
            ControlAction.SKIP_NEXT -> if (ready) hostSkip(next = true)
            ControlAction.SKIP_PREVIOUS -> if (ready) hostSkip(next = false)
            ControlAction.CYCLE_PLAYBACK_MODE -> {
                controller.runBypassingGate { controller.cyclePlaybackModeLocally() }
                broadcastPlaybackMode()
            }
        }
    }

    private fun send(endpointId: String, message: GroupWireMessage) {
        val text = runCatching { json.encodeToString<GroupWireMessage>(message) }.getOrElse { error ->
            Log.w(TAG, "Failed to encode ${message::class.simpleName}: ${error.message}")
            return
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > GroupProtocol.MAX_BYTES_PAYLOAD) {
            Log.w(TAG, "Dropping oversized ${message::class.simpleName}: ${bytes.size} bytes")
            return
        }
        val name = message::class.simpleName
        runCatching { transport.sendBytes(endpointId, bytes) }
            .onSuccess { task ->
                Log.d(TAG, "Queued $name -> $endpointId (${bytes.size} bytes)")
                task.addOnFailureListener { error ->
                    Log.w(TAG, "Failed to send $name -> $endpointId: ${error.message}")
                    scope.launch { appendDiagnostic("Failed to send $name: ${error.message ?: error.javaClass.simpleName}") }
                }
            }
            .onFailure { error ->
                Log.w(TAG, "Failed to send $name -> $endpointId: ${error.message}")
                appendDiagnostic("Failed to send $name: ${error.message ?: error.javaClass.simpleName}")
            }
    }

    private fun sanitizeTransferId(id: String): String =
        id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(64)
            .ifBlank { UUID.randomUUID().toString() }

    private fun resetToIdle(error: String? = null) {
        transportJob?.cancel()
        transportJob = null
        transferTimeoutJob?.cancel()
        transferTimeoutJob = null
        syncBeatJob?.cancel()
        syncBeatJob = null
        clockJob?.cancel()
        clockJob = null
        pendingPings.clear()
        pendingHostCommand = null
        uploadProgress.clear()
        activeTrack = null
        preparingShare = null
        activeLocalItemPath = null
        tightAlignUntilMs = 0L
        preparedTransferId = null
        followerLocalPath = null
        followerArtPath = null
        announcedTrack = null
        clearIncomingTransfer()
        clearIncomingArt()
        peerNames.clear()
        knownNames.clear()
        pendingAuth.clear()
        discoveredNames.clear()
        hostEndpointId = null
        clockOffsetMs = 0.0
        clockBestRttMs = Long.MAX_VALUE
        clockHasSample = false
        lastClockAcceptMs = 0L
        _state.value = GroupPlaybackState(
            localDeviceName = localName,
            lastError = error,
            diagnostics = _state.value.diagnostics
        )
    }

    init {
        // Declared at the end of the class so every property above is initialized first.
        transport.listener = transportListener
        controller.commandHandler = { command -> handleCommand(command) }
        controller.onCurrentItemTransition = { reason ->
            // Post to the main looper so we never re-enter ExoPlayer inside its own callback.
            scope.launch(Dispatchers.Main) { onControllerItemTransition(reason) }
        }
    }
}
