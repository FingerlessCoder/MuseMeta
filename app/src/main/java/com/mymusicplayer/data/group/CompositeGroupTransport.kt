package com.mymusicplayer.data.group

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.io.File

/**
 * Runs Nearby Connections and the LAN transport side by side and exposes a
 * single [GroupTransport] to [GroupPlaybackManager]. Endpoint ids are prefixed
 * (`nb:` / `lan:`) so every callback and command can be routed back to the
 * transport that produced it.
 */
class CompositeGroupTransport(context: Context) : GroupTransport {

    private companion object {
        private const val TAG = "GroupCompositeTransport"
        private const val NEARBY_PREFIX = "nb:"
        private const val LAN_PREFIX = "lan:"
    }

    private val nearby = NearbyGroupTransport(context)
    private val lan = LanGroupTransport(context)

    override val label: String = "composite"

    override var listener: GroupTransport.Listener? = null
        set(value) {
            field = value
            nearby.listener = value?.let { PrefixedListener(NEARBY_PREFIX, it) }
            lan.listener = value?.let { PrefixedListener(LAN_PREFIX, it) }
        }

    /** LAN is always available, even without Google Play Services. */
    override fun isAvailable(): Boolean = true

    override fun startAdvertising(localName: String): Task<Void> {
        val nearbyStarted = if (nearby.isAvailable()) {
            runCatching { nearby.startAdvertising(localName) }
                .onSuccess { task ->
                    task.addOnFailureListener { error ->
                        Log.w(TAG, "Nearby advertising failed (LAN continues): ${error.message}")
                    }
                }
                .onFailure { error ->
                    Log.w(TAG, "Nearby startAdvertising threw (LAN continues): ${error.message}")
                }
                .isSuccess
        } else {
            Log.d(TAG, "Google Play Services unavailable, skipping Nearby advertising")
            false
        }
        return runCatching { lan.startAdvertising(localName) }.getOrElse { error ->
            Log.w(TAG, "LAN advertising failed: ${error.message}")
            if (nearbyStarted) {
                // Nearby is already advertising; keep the session alive on it.
                Tasks.forResult(null)
            } else {
                val failure = error as? Exception ?: RuntimeException(error)
                Tasks.forException(failure)
            }
        }
    }

    override fun startDiscovery(): Task<Void> {
        if (nearby.isAvailable()) {
            runCatching { nearby.startDiscovery() }
                .onSuccess { task ->
                    task.addOnFailureListener { error ->
                        Log.w(TAG, "Nearby discovery failed (LAN continues): ${error.message}")
                    }
                }
                .onFailure { error ->
                    Log.w(TAG, "Nearby startDiscovery threw (LAN continues): ${error.message}")
                }
        } else {
            Log.d(TAG, "Google Play Services unavailable, skipping Nearby discovery")
        }
        return runCatching { lan.startDiscovery() }.getOrElse { error ->
            Log.w(TAG, "LAN discovery failed: ${error.message}")
            Tasks.forException(error as? Exception ?: RuntimeException(error))
        }
    }

    override fun stopDiscovery() {
        runCatching { nearby.stopDiscovery() }
        runCatching { lan.stopDiscovery() }
    }

    override fun requestConnection(localName: String, endpointId: String): Task<Void> =
        when {
            endpointId.startsWith(NEARBY_PREFIX) ->
                nearby.requestConnection(localName, endpointId.removePrefix(NEARBY_PREFIX))
            endpointId.startsWith(LAN_PREFIX) ->
                lan.requestConnection(localName, endpointId.removePrefix(LAN_PREFIX))
            else -> Tasks.forException(IllegalArgumentException("Unknown endpoint: $endpointId"))
        }

    override fun acceptConnection(endpointId: String): Task<Void> =
        when {
            endpointId.startsWith(NEARBY_PREFIX) ->
                nearby.acceptConnection(endpointId.removePrefix(NEARBY_PREFIX))
            endpointId.startsWith(LAN_PREFIX) -> lan.acceptConnection(endpointId.removePrefix(LAN_PREFIX))
            else -> Tasks.forException(IllegalArgumentException("Unknown endpoint: $endpointId"))
        }

    override fun rejectConnection(endpointId: String): Task<Void> =
        when {
            endpointId.startsWith(NEARBY_PREFIX) ->
                nearby.rejectConnection(endpointId.removePrefix(NEARBY_PREFIX))
            endpointId.startsWith(LAN_PREFIX) -> lan.rejectConnection(endpointId.removePrefix(LAN_PREFIX))
            else -> Tasks.forException(IllegalArgumentException("Unknown endpoint: $endpointId"))
        }

    override fun sendBytes(endpointId: String, bytes: ByteArray): Task<Void> =
        when {
            endpointId.startsWith(NEARBY_PREFIX) ->
                nearby.sendBytes(endpointId.removePrefix(NEARBY_PREFIX), bytes)
            endpointId.startsWith(LAN_PREFIX) -> lan.sendBytes(endpointId.removePrefix(LAN_PREFIX), bytes)
            else -> Tasks.forException(IllegalArgumentException("Unknown endpoint: $endpointId"))
        }

    override fun sendFile(endpointId: String, file: File): Task<Void> =
        when {
            endpointId.startsWith(NEARBY_PREFIX) ->
                nearby.sendFile(endpointId.removePrefix(NEARBY_PREFIX), file)
            endpointId.startsWith(LAN_PREFIX) -> lan.sendFile(endpointId.removePrefix(LAN_PREFIX), file)
            else -> Tasks.forException(IllegalArgumentException("Unknown endpoint: $endpointId"))
        }

    override fun disconnect(endpointId: String) {
        when {
            endpointId.startsWith(NEARBY_PREFIX) -> nearby.disconnect(endpointId.removePrefix(NEARBY_PREFIX))
            endpointId.startsWith(LAN_PREFIX) -> lan.disconnect(endpointId.removePrefix(LAN_PREFIX))
        }
    }

    override fun cleanup() {
        runCatching { nearby.cleanup() }
        runCatching { lan.cleanup() }
    }

    private class PrefixedListener(
        private val prefix: String,
        private val delegate: GroupTransport.Listener
    ) : GroupTransport.Listener {
        private fun id(endpointId: String): String = prefix + endpointId

        override fun onEndpointFound(endpointId: String, endpointName: String) {
            delegate.onEndpointFound(id(endpointId), endpointName)
        }

        override fun onEndpointLost(endpointId: String) {
            delegate.onEndpointLost(id(endpointId))
        }

        override fun onConnectionInitiated(
            endpointId: String,
            endpointName: String,
            authenticationDigits: String
        ) {
            delegate.onConnectionInitiated(id(endpointId), endpointName, authenticationDigits)
        }

        override fun onConnectionResult(endpointId: String, ok: Boolean) {
            delegate.onConnectionResult(id(endpointId), ok)
        }

        override fun onDisconnected(endpointId: String) {
            delegate.onDisconnected(id(endpointId))
        }

        override fun onBytesReceived(endpointId: String, bytes: ByteArray) {
            delegate.onBytesReceived(id(endpointId), bytes)
        }

        override fun onIncomingFileProgress(
            endpointId: String,
            payloadId: Long,
            bytesTransferred: Long,
            totalBytes: Long
        ) {
            delegate.onIncomingFileProgress(id(endpointId), payloadId, bytesTransferred, totalBytes)
        }

        override fun onIncomingFileFinished(endpointId: String, payloadId: Long, file: File?, error: String?) {
            delegate.onIncomingFileFinished(id(endpointId), payloadId, file, error)
        }

        override fun onOutgoingFileProgress(
            endpointId: String,
            payloadId: Long,
            bytesTransferred: Long,
            totalBytes: Long
        ) {
            delegate.onOutgoingFileProgress(id(endpointId), payloadId, bytesTransferred, totalBytes)
        }

        override fun onOutgoingFileFinished(endpointId: String, payloadId: Long, error: String?) {
            delegate.onOutgoingFileFinished(id(endpointId), payloadId, error)
        }
    }
}
