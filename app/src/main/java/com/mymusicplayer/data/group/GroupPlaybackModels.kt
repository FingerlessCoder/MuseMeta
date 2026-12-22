package com.mymusicplayer.data.group

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * Pure data models, wire protocol and sync math for ad-hoc group playback.
 *
 * Nothing in this file touches Android APIs so the protocol and the clock/drift
 * math can be unit-tested on the JVM.
 */
object GroupProtocol {
    const val SERVICE_ID = "com.mymusicplayer.musemeta.GROUP_PLAYBACK"
    const val VERSION = 1

    /** Nearby Connections caps byte payloads at 32 KB; leave a little headroom. */
    const val MAX_BYTES_PAYLOAD = 32_000

    /** Synthetic positive track id base so group tracks never collide with Room ids. */
    const val SYNTHETIC_TRACK_ID_BASE = 2_000_000_000L
}

@Serializable
sealed interface GroupWireMessage

@Serializable
@SerialName("hello")
data class HelloMessage(
    val deviceName: String,
    val protocolVersion: Int = GroupProtocol.VERSION
) : GroupWireMessage

@Serializable
@SerialName("track_announce")
data class TrackAnnounceMessage(
    val transferId: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val fileName: String,
    val fileSize: Long,
    val album: String? = null,
    val hasArt: Boolean = false
) : GroupWireMessage

@Serializable
@SerialName("track_art_chunk")
data class TrackArtChunkMessage(
    val transferId: String,
    val chunkIndex: Int,
    val totalChunks: Int,
    /** Base64-encoded JPEG bytes for this chunk. */
    val data: String
) : GroupWireMessage

@Serializable
@SerialName("playback_mode")
data class PlaybackModeMessage(
    val mode: String
) : GroupWireMessage

@Serializable
@SerialName("track_ready")
data class TrackReadyMessage(
    val transferId: String,
    val ok: Boolean = true,
    val reason: String? = null
) : GroupWireMessage

@Serializable
enum class TransportAction { PLAY, PAUSE, SEEK, STOP }

@Serializable
@SerialName("transport")
data class TransportCommandMessage(
    val action: TransportAction,
    val positionMs: Long,
    /** Host wall-clock (epoch ms) at which every device should apply the command. */
    val executeAtEpochMs: Long,
    val isPlayingAfter: Boolean,
    val trackToken: String? = null
) : GroupWireMessage

@Serializable
enum class ControlAction { TOGGLE, PAUSE, RESUME, SEEK, STOP, SKIP_NEXT, SKIP_PREVIOUS, CYCLE_PLAYBACK_MODE }

@Serializable
@SerialName("control_request")
data class ControlRequestMessage(
    val action: ControlAction,
    val positionMs: Long = 0L
) : GroupWireMessage

@Serializable
@SerialName("sync_beat")
data class SyncBeatMessage(
    val anchorPositionMs: Long,
    /** Host wall-clock (epoch ms) at which [anchorPositionMs] was sampled. */
    val anchorEpochMs: Long,
    val isPlaying: Boolean,
    val trackToken: String? = null
) : GroupWireMessage

@Serializable
@SerialName("clock_ping")
data class ClockPingMessage(
    val pingId: Long,
    /** Follower wall-clock (epoch ms) when the ping was sent. */
    val t0EpochMs: Long
) : GroupWireMessage

@Serializable
@SerialName("clock_pong")
data class ClockPongMessage(
    val pingId: Long,
    val t0EpochMs: Long,
    /** Host wall-clock (epoch ms) when the ping arrived. */
    val t1EpochMs: Long,
    /** Host wall-clock (epoch ms) when the pong was sent. */
    val t2EpochMs: Long
) : GroupWireMessage

// ── Clock + drift math ──────────────────────────────────────────────────────

data class ClockSample(
    /** Add to a local timestamp to get the host clock: host = local + offset. */
    val offsetMs: Double,
    val rttMs: Long
)

enum class DriftActionKind { NONE, MICRO_SPEED, HARD_SEEK }

data class DriftDecision(
    val kind: DriftActionKind,
    val speed: Float = 1f
)

object GroupSyncMath {
    /** Beyond this error the follower hard-seeks instead of nudging speed. */
    const val HARD_SEEK_THRESHOLD_MS = 300L

    /** Below this error the follower plays at exactly 1.0x. */
    const val MICRO_SPEED_THRESHOLD_MS = 30L

    /** Error (ms) that is corrected over roughly this many ms of playback. */
    const val SPEED_CORRECTION_WINDOW_MS = 5_000.0

    /** Maximum temporary speed adjustment (3%). */
    const val MAX_SPEED_ADJUSTMENT = 0.03

    /**
     * NTP-style four-timestamp exchange.
     * t0/t3 are local timestamps, t1/t2 are host timestamps.
     */
    fun clockSample(t0: Long, t1: Long, t2: Long, t3: Long): ClockSample? {
        if (t3 < t0 || t2 < t1) return null
        val rtt = (t3 - t0) - (t2 - t1)
        if (rtt < 0L || rtt > 5_000L) return null
        val offset = ((t1 - t0).toDouble() + (t2 - t3).toDouble()) / 2.0
        return ClockSample(offsetMs = offset, rttMs = rtt)
    }

    fun hostToLocal(hostEpochMs: Long, offsetMs: Double): Long =
        hostEpochMs - Math.round(offsetMs)

    fun localToHost(localEpochMs: Long, offsetMs: Double): Long =
        localEpochMs + Math.round(offsetMs)

    /** Expected playback position (local/player ms) for a host sync beat. */
    fun expectedPositionMs(
        anchorPositionMs: Long,
        anchorHostEpochMs: Long,
        isPlaying: Boolean,
        nowLocalMs: Long,
        offsetMs: Double
    ): Long {
        if (!isPlaying) return anchorPositionMs.coerceAtLeast(0L)
        val anchorLocal = hostToLocal(anchorHostEpochMs, offsetMs)
        return (anchorPositionMs + (nowLocalMs - anchorLocal)).coerceAtLeast(0L)
    }

    /**
     * Positive error = follower is ahead of the host, so it should slow down a
     * little; negative error = follower is behind, so it speeds up a little.
     */
    fun speedForDrift(errorMs: Long): Float {
        val factor = 1.0 - (errorMs / SPEED_CORRECTION_WINDOW_MS)
        val clamped = factor.coerceIn(1.0 - MAX_SPEED_ADJUSTMENT, 1.0 + MAX_SPEED_ADJUSTMENT)
        return clamped.toFloat()
    }

    fun decideDrift(errorMs: Long, playing: Boolean): DriftDecision {
        if (!playing) return DriftDecision(DriftActionKind.NONE)
        val magnitude = abs(errorMs)
        return when {
            magnitude >= HARD_SEEK_THRESHOLD_MS -> DriftDecision(DriftActionKind.HARD_SEEK)
            magnitude >= MICRO_SPEED_THRESHOLD_MS ->
                DriftDecision(DriftActionKind.MICRO_SPEED, speedForDrift(errorMs))
            else -> DriftDecision(DriftActionKind.NONE, 1f)
        }
    }
}

// ── UI state ────────────────────────────────────────────────────────────────

enum class GroupRole { NONE, HOST, FOLLOWER }

enum class GroupPhase {
    IDLE,
    HOSTING,
    DISCOVERING,
    CONNECTING,
    CONNECTED,
    TRANSFERRING,
    COUNTDOWN,
    ACTIVE,
    ERROR
}

data class GroupPeer(
    val endpointId: String,
    val name: String
)

data class DiscoveredHost(
    val endpointId: String,
    val name: String
)

data class PendingConnection(
    val endpointId: String,
    val name: String,
    val authenticationDigits: String,
    /** True on the advertising (host) side, false on the discovering side. */
    val incoming: Boolean
)

data class GroupTrackInfo(
    val transferId: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val fileName: String,
    val fileSize: Long,
    val album: String? = null,
    val hasArt: Boolean = false
)

data class GroupPlaybackState(
    val role: GroupRole = GroupRole.NONE,
    val phase: GroupPhase = GroupPhase.IDLE,
    val localDeviceName: String = "",
    val peers: List<GroupPeer> = emptyList(),
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val pendingConnections: List<PendingConnection> = emptyList(),
    val connectedHostName: String? = null,
    val currentTrack: GroupTrackInfo? = null,
    /** 0..1 while a file is being sent/received, null otherwise. */
    val transferProgress: Float? = null,
    val readyPeerCount: Int = 0,
    val isPlaying: Boolean = false,
    val scheduledAtLocalMs: Long? = null,
    val scheduledActionLabel: String? = null,
    val driftMs: Long = 0L,
    val clockOffsetMs: Double = 0.0,
    val clockSynced: Boolean = false,
    val statusMessage: String? = null,
    val lastError: String? = null,
    /** Rolling in-app diagnostic log for debugging Nearby discovery on-device. */
    val diagnostics: List<String> = emptyList()
) {
    val isInSession: Boolean get() = role != GroupRole.NONE
}
