package com.mymusicplayer.data.group

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Thin wrapper around the Google Play Services Nearby Connections client.
 * All calls are expected from the main thread (Nearby callbacks arrive there).
 */
class NearbyGroupTransport(context: Context) : GroupTransport {

    private companion object {
        private const val TAG = "GroupTransport"
    }

    private val appContext = context.applicationContext
    private val client: ConnectionsClient by lazy { Nearby.getConnectionsClient(appContext) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val strategy = Strategy.P2P_STAR

    override val label: String = "nearby"

    @Volatile
    override var listener: GroupTransport.Listener? = null

    // Incoming FILE payload currently being transferred (follower side).
    private var incomingPayloadId: Long = 0L
    private var incomingEndpointId: String? = null
    private var hasIncomingPayload = false

    // Remote endpoints we have sent a FILE payload to (host side).
    private val outgoingFileEndpoints = mutableSetOf<String>()

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            Log.d(TAG, "onConnectionInitiated endpoint=$endpointId name=${connectionInfo.endpointName}")
            listener?.onConnectionInitiated(
                endpointId,
                connectionInfo.endpointName,
                connectionInfo.authenticationDigits
            )
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            Log.d(TAG, "onConnectionResult endpoint=$endpointId status=${resolution.status.statusCode}")
            listener?.onConnectionResult(
                endpointId,
                resolution.status.statusCode == com.google.android.gms.nearby.connection.ConnectionsStatusCodes.STATUS_OK
            )
        }

        override fun onDisconnected(endpointId: String) {
            Log.d(TAG, "onDisconnected endpoint=$endpointId")
            outgoingFileEndpoints.remove(endpointId)
            if (incomingEndpointId == endpointId) clearIncomingPayload()
            listener?.onDisconnected(endpointId)
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            Log.d(TAG, "onPayloadReceived endpoint=$endpointId type=${payload.type} id=${payload.id}")
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val bytes = payload.asBytes() ?: return
                    listener?.onBytesReceived(endpointId, bytes)
                }
                Payload.Type.FILE -> {
                    val size = runCatching { payload.asFile()?.size ?: 0L }.getOrDefault(0L)
                    incomingPayloadId = payload.id
                    incomingEndpointId = endpointId
                    incomingFilePayload = payload
                    hasIncomingPayload = true
                    listener?.onIncomingFileProgress(endpointId, payload.id, 0L, size)
                }
                else -> Log.d(TAG, "Ignoring unsupported payload type ${payload.type}")
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            if (hasIncomingPayload && update.payloadId == incomingPayloadId) {
                handleIncomingUpdate(endpointId, update)
                return
            }
            if (endpointId in outgoingFileEndpoints) {
                handleOutgoingUpdate(endpointId, update)
            }
        }
    }

    private fun handleIncomingUpdate(endpointId: String, update: PayloadTransferUpdate) {
        when (update.status) {
            PayloadTransferUpdate.Status.IN_PROGRESS -> {
                listener?.onIncomingFileProgress(
                    endpointId,
                    update.payloadId,
                    update.bytesTransferred,
                    update.totalBytes
                )
            }
            PayloadTransferUpdate.Status.SUCCESS -> {
                val payload = incomingFilePayload
                if (payload == null) {
                    clearIncomingPayload()
                    listener?.onIncomingFileFinished(
                        endpointId,
                        update.payloadId,
                        null,
                        "Received file payload is unavailable"
                    )
                    return
                }
                val payloadId = update.payloadId
                clearIncomingPayload()
                ioScope.launch {
                    val result = runCatching {
                        val filePayload = payload.asFile() ?: error("Not a file payload")
                        val uri = filePayload.asUri() ?: error("Received file has no URI")
                        val directory = File(appContext.cacheDir, "group_nearby_incoming").apply { mkdirs() }
                        val temp = File.createTempFile("incoming_", ".part", directory)
                        appContext.contentResolver.openInputStream(uri).use { input ->
                            if (input == null) error("Cannot open received file")
                            temp.outputStream().use { output -> input.copyTo(output) }
                        }
                        runCatching { appContext.contentResolver.delete(uri, null, null) }
                        if (temp.length() <= 0L) error("Received file is empty")
                        temp
                    }
                    mainHandler.post {
                        val file = result.getOrNull()
                        if (file != null) {
                            listener?.onIncomingFileFinished(endpointId, payloadId, file, null)
                        } else {
                            listener?.onIncomingFileFinished(
                                endpointId,
                                payloadId,
                                null,
                                result.exceptionOrNull()?.message ?: "Could not save received file"
                            )
                        }
                    }
                }
            }
            else -> {
                clearIncomingPayload()
                listener?.onIncomingFileFinished(
                    endpointId,
                    update.payloadId,
                    null,
                    "File transfer failed"
                )
            }
        }
    }

    // Payload must be retained between onPayloadReceived and SUCCESS because a
    // transfer update alone does not expose the FilePayload instance.
    private var incomingFilePayload: Payload? = null

    private fun clearIncomingPayload() {
        hasIncomingPayload = false
        incomingPayloadId = 0L
        incomingEndpointId = null
        incomingFilePayload = null
    }

    private fun handleOutgoingUpdate(endpointId: String, update: PayloadTransferUpdate) {
        when (update.status) {
            PayloadTransferUpdate.Status.IN_PROGRESS -> {
                listener?.onOutgoingFileProgress(
                    endpointId,
                    update.payloadId,
                    update.bytesTransferred,
                    update.totalBytes
                )
            }
            PayloadTransferUpdate.Status.SUCCESS -> {
                outgoingFileEndpoints.remove(endpointId)
                listener?.onOutgoingFileFinished(endpointId, update.payloadId, null)
            }
            else -> {
                outgoingFileEndpoints.remove(endpointId)
                listener?.onOutgoingFileFinished(endpointId, update.payloadId, "File transfer failed")
            }
        }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            Log.d(TAG, "onEndpointFound endpoint=$endpointId name=${info.endpointName} service=${info.serviceId}")
            listener?.onEndpointFound(endpointId, info.endpointName)
        }

        override fun onEndpointLost(endpointId: String) {
            Log.d(TAG, "onEndpointLost endpoint=$endpointId")
            listener?.onEndpointLost(endpointId)
        }
    }

    override fun isAvailable(): Boolean {
        val status = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext)
        return status == ConnectionResult.SUCCESS
    }

    override fun startAdvertising(localName: String): Task<Void> {
        Log.d(TAG, "startAdvertising name=$localName service=${GroupProtocol.SERVICE_ID} strategy=$strategy")
        val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
        return client.startAdvertising(
            GroupProtocol.SERVICE_ID,
            localName,
            connectionLifecycleCallback,
            options
        )
    }

    override fun startDiscovery(): Task<Void> {
        Log.d(TAG, "startDiscovery service=${GroupProtocol.SERVICE_ID} strategy=$strategy")
        val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
        return client.startDiscovery(
            GroupProtocol.SERVICE_ID,
            endpointDiscoveryCallback,
            options
        )
    }

    override fun stopDiscovery() {
        Log.d(TAG, "stopDiscovery")
        runCatching { client.stopDiscovery() }
    }

    override fun requestConnection(localName: String, endpointId: String): Task<Void> =
        client.requestConnection(localName, endpointId, connectionLifecycleCallback)

    override fun acceptConnection(endpointId: String): Task<Void> =
        client.acceptConnection(endpointId, payloadCallback)

    override fun rejectConnection(endpointId: String): Task<Void> =
        client.rejectConnection(endpointId)

    override fun sendBytes(endpointId: String, bytes: ByteArray): Task<Void> =
        client.sendPayload(endpointId, Payload.fromBytes(bytes))

    /** Opens a fresh file payload per endpoint (a payload can only be sent once). */
    override fun sendFile(endpointId: String, file: File): Task<Void> {
        val payload = try {
            Payload.fromFile(file)
        } catch (error: Exception) {
            return Tasks.forException(error)
        }
        outgoingFileEndpoints.add(endpointId)
        val task = try {
            client.sendPayload(endpointId, payload)
        } catch (error: Exception) {
            outgoingFileEndpoints.remove(endpointId)
            return Tasks.forException(error)
        }
        task.addOnFailureListener { error ->
            outgoingFileEndpoints.remove(endpointId)
            mainHandler.post {
                listener?.onOutgoingFileFinished(endpointId, payload.id, error.message ?: "Could not send file")
            }
        }
        return task
    }

    override fun disconnect(endpointId: String) {
        runCatching { client.disconnectFromEndpoint(endpointId) }
    }

    override fun cleanup() {
        Log.d(TAG, "cleanup")
        clearIncomingPayload()
        outgoingFileEndpoints.clear()
        runCatching { client.stopAdvertising() }
        runCatching { client.stopDiscovery() }
        runCatching { client.stopAllEndpoints() }
    }
}
