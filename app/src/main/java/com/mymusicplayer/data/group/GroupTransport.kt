package com.mymusicplayer.data.group

import com.google.android.gms.tasks.Task
import java.io.File

/**
 * Transport abstraction used by [GroupPlaybackManager].
 *
 * Endpoint ids are opaque strings owned by the transport. Implementations must
 * deliver callbacks with consistent ids for the lifetime of a connection.
 */
interface GroupTransport {

    interface Listener {
        fun onEndpointFound(endpointId: String, endpointName: String)
        fun onEndpointLost(endpointId: String)
        fun onConnectionInitiated(endpointId: String, endpointName: String, authenticationDigits: String)
        fun onConnectionResult(endpointId: String, ok: Boolean)
        fun onDisconnected(endpointId: String)
        fun onBytesReceived(endpointId: String, bytes: ByteArray)
        fun onIncomingFileProgress(
            endpointId: String,
            payloadId: Long,
            bytesTransferred: Long,
            totalBytes: Long
        )
        fun onIncomingFileFinished(endpointId: String, payloadId: Long, file: File?, error: String?)
        fun onOutgoingFileProgress(
            endpointId: String,
            payloadId: Long,
            bytesTransferred: Long,
            totalBytes: Long
        )
        fun onOutgoingFileFinished(endpointId: String, payloadId: Long, error: String?)
    }

    val label: String
    var listener: Listener?

    fun isAvailable(): Boolean

    fun startAdvertising(localName: String): Task<Void>
    fun startDiscovery(): Task<Void>
    fun stopDiscovery()

    fun requestConnection(localName: String, endpointId: String): Task<Void>
    fun acceptConnection(endpointId: String): Task<Void>
    fun rejectConnection(endpointId: String): Task<Void>

    fun sendBytes(endpointId: String, bytes: ByteArray): Task<Void>
    fun sendFile(endpointId: String, file: File): Task<Void>

    fun disconnect(endpointId: String)
    fun cleanup()
}
