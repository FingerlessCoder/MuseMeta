package com.mymusicplayer.data.group

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GroupPlaybackLogicTest {

    private val json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ── Clock sync ──

    @Test
    fun `clock sample computes offset and rtt for symmetric latency`() {
        // Local clock is 5000 ms behind the host, 25 ms one-way latency, 5 ms host processing.
        val sample = GroupSyncMath.clockSample(
            t0 = 1_000L,
            t1 = 6_025L,
            t2 = 6_030L,
            t3 = 1_055L
        )
        assertNotNull(sample)
        assertEquals(50L, sample!!.rttMs)
        assertEquals(5_000.0, sample.offsetMs, 0.001)
    }

    @Test
    fun `clock sample handles host clock behind local clock`() {
        // Host clock is 2000 ms behind local, 10 ms one-way, no processing delay.
        val sample = GroupSyncMath.clockSample(t0 = 10_000L, t1 = 8_010L, t2 = 8_010L, t3 = 10_020L)
        assertNotNull(sample)
        assertEquals(20L, sample!!.rttMs)
        assertEquals(-2_000.0, sample.offsetMs, 0.001)
    }

    @Test
    fun `clock sample rejects invalid timestamps`() {
        assertNull(GroupSyncMath.clockSample(t0 = 100L, t1 = 100L, t2 = 90L, t3 = 110L))
        assertNull(GroupSyncMath.clockSample(t0 = 120L, t1 = 100L, t2 = 100L, t3 = 110L))
        assertNull(GroupSyncMath.clockSample(t0 = 100L, t1 = 100L, t2 = 100L, t3 = 5_200L))
    }

    @Test
    fun `host and local clock conversions round trip`() {
        val offset = 1_234.0
        val host = 50_000L
        val local = GroupSyncMath.hostToLocal(host, offset)
        assertEquals(host, GroupSyncMath.localToHost(local, offset))
    }

    @Test
    fun `scheduled start converts host instant to local instant`() {
        // Local clock is 750 ms ahead of host => offset = -750.
        val offset = -750.0
        assertEquals(10_000L, GroupSyncMath.hostToLocal(9_250L, offset))
    }

    // ── Drift math ──

    @Test
    fun `expected position advances with local playback time`() {
        val expected = GroupSyncMath.expectedPositionMs(
            anchorPositionMs = 10_000L,
            anchorHostEpochMs = 100_000L,
            isPlaying = true,
            nowLocalMs = 100_500L,
            offsetMs = 500.0
        )
        // anchor local time = 99_500; 1000 ms later => anchor + 1000
        assertEquals(11_000L, expected)
    }

    @Test
    fun `expected position stays fixed while paused`() {
        val expected = GroupSyncMath.expectedPositionMs(
            anchorPositionMs = 10_000L,
            anchorHostEpochMs = 100_000L,
            isPlaying = false,
            nowLocalMs = 250_000L,
            offsetMs = 500.0
        )
        assertEquals(10_000L, expected)
    }

    @Test
    fun `speed correction slows down when follower is ahead`() {
        assertEquals(0.97f, GroupSyncMath.speedForDrift(250L), 0.0001f)
        assertEquals(1.0f, GroupSyncMath.speedForDrift(0L), 0.0001f)
    }

    @Test
    fun `speed correction accelerates when follower is behind and clamps`() {
        assertEquals(1.02f, GroupSyncMath.speedForDrift(-100L), 0.0001f)
        assertEquals(1.03f, GroupSyncMath.speedForDrift(-5_000L), 0.0001f)
        assertEquals(0.97f, GroupSyncMath.speedForDrift(5_000L), 0.0001f)
    }

    @Test
    fun `drift decision thresholds`() {
        assertEquals(DriftActionKind.NONE, GroupSyncMath.decideDrift(0L, playing = true).kind)
        assertEquals(DriftActionKind.NONE, GroupSyncMath.decideDrift(29L, playing = true).kind)
        assertEquals(DriftActionKind.MICRO_SPEED, GroupSyncMath.decideDrift(30L, playing = true).kind)
        assertEquals(DriftActionKind.MICRO_SPEED, GroupSyncMath.decideDrift(-299L, playing = true).kind)
        assertEquals(DriftActionKind.HARD_SEEK, GroupSyncMath.decideDrift(300L, playing = true).kind)
        assertEquals(DriftActionKind.HARD_SEEK, GroupSyncMath.decideDrift(-450L, playing = true).kind)
        assertEquals(DriftActionKind.NONE, GroupSyncMath.decideDrift(2_000L, playing = false).kind)
    }

    @Test
    fun `micro speed decision carries computed speed`() {
        val decision = GroupSyncMath.decideDrift(100L, playing = true)
        assertEquals(DriftActionKind.MICRO_SPEED, decision.kind)
        assertEquals(0.98f, decision.speed, 0.0001f)
    }

    // ── Wire protocol ──

    private inline fun <reified T : GroupWireMessage> roundTrip(message: GroupWireMessage): T {
        val encoded = json.encodeToString<GroupWireMessage>(message)
        assertTrue(encoded.contains("\"type\""), "Expected type discriminator in $encoded")
        assertTrue(
            encoded.toByteArray(Charsets.UTF_8).size <= GroupProtocol.MAX_BYTES_PAYLOAD,
            "Payload should fit in a Nearby bytes payload"
        )
        return json.decodeFromString<GroupWireMessage>(encoded) as T
    }

    @Test
    fun `hello message round trips`() {
        val message = HelloMessage(deviceName = "Pixel 9")
        assertEquals(message, roundTrip<HelloMessage>(message))
    }

    @Test
    fun `track announce round trips`() {
        val message = TrackAnnounceMessage(
            transferId = "abc-123",
            title = "Song — 日本語",
            artist = "Artist",
            durationMs = 245_000L,
            fileName = "song.flac",
            fileSize = 35_000_000L
        )
        assertEquals(message, roundTrip<TrackAnnounceMessage>(message))
    }

    @Test
    fun `track announce carries album and art flag`() {
        val message = TrackAnnounceMessage(
            transferId = "abc-123",
            title = "Song",
            artist = "Artist",
            durationMs = 245_000L,
            fileName = "song.flac",
            fileSize = 35_000_000L,
            album = "Album",
            hasArt = true
        )
        val decoded = roundTrip<TrackAnnounceMessage>(message)
        assertEquals(message, decoded)
        assertEquals("Album", decoded.album)
        assertTrue(decoded.hasArt)
    }

    @Test
    fun `track art chunk round trips within payload limit`() {
        val message = TrackArtChunkMessage(
            transferId = "abc-123",
            chunkIndex = 0,
            totalChunks = 1,
            data = "A".repeat(16_000)
        )
        assertEquals(message, roundTrip<TrackArtChunkMessage>(message))
    }

    @Test
    fun `playback mode message round trips`() {
        val message = PlaybackModeMessage(mode = "SINGLE")
        assertEquals(message, roundTrip<PlaybackModeMessage>(message))
    }

    @Test
    fun `cycle playback mode control request round trips`() {
        val message = ControlRequestMessage(action = ControlAction.CYCLE_PLAYBACK_MODE)
        assertEquals(message, roundTrip<ControlRequestMessage>(message))
    }

    @Test
    fun `track ready round trips`() {
        val ok = TrackReadyMessage("abc-123", ok = true)
        assertEquals(ok, roundTrip<TrackReadyMessage>(ok))
        val failed = TrackReadyMessage("abc-123", ok = false, reason = "disk full")
        assertEquals(failed, roundTrip<TrackReadyMessage>(failed))
    }

    @Test
    fun `transport commands round trip`() {
        val message = TransportCommandMessage(
            action = TransportAction.PAUSE,
            positionMs = 42_000L,
            executeAtEpochMs = 1_700_000_000_250L,
            isPlayingAfter = false,
            trackToken = "abc-123"
        )
        assertEquals(message, roundTrip<TransportCommandMessage>(message))
    }

    @Test
    fun `control requests round trip`() {
        val message = ControlRequestMessage(action = ControlAction.SEEK, positionMs = 15_000L)
        assertEquals(message, roundTrip<ControlRequestMessage>(message))
    }

    @Test
    fun `sync beat round trips`() {
        val message = SyncBeatMessage(
            anchorPositionMs = 9_000L,
            anchorEpochMs = 1_700_000_000_000L,
            isPlaying = true,
            trackToken = "abc-123"
        )
        assertEquals(message, roundTrip<SyncBeatMessage>(message))
    }

    @Test
    fun `clock ping and pong round trip`() {
        val ping = ClockPingMessage(pingId = 7L, t0EpochMs = 1_000L)
        assertEquals(ping, roundTrip<ClockPingMessage>(ping))
        val pong = ClockPongMessage(pingId = 7L, t0EpochMs = 1_000L, t1EpochMs = 1_020L, t2EpochMs = 1_021L)
        assertEquals(pong, roundTrip<ClockPongMessage>(pong))
    }

    @Test
    fun `unknown fields are ignored for forward compatibility`() {
        val text = """{"type":"hello","deviceName":"Old Phone","protocolVersion":1,"futureField":true}"""
        val decoded = json.decodeFromString<GroupWireMessage>(text)
        assertTrue(decoded is HelloMessage)
        assertEquals("Old Phone", (decoded as HelloMessage).deviceName)
    }
}
