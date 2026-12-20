package com.mymusicplayer.data.group

import android.content.Context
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
import java.io.File

/**
 * Thin wrapper around the Google Play Services Nearby Connections client.
 * All calls are expected from the main thread (Nearby callbacks arrive there).
 */
class NearbyGroupTransport(context: Context) {

    private companion object {
        private const val TAG = "GroupTransport"
    }

    interface Listener {
        fun onEndpointFound(endpointId: String, endpointName: String)
        fun onEndpointLost(endpointId: String)
        fun onConnectionInitiated(endpointId: String, endpointName: String, authenticationDigits: String)
        fun onConnectionResult(endpointId: String, statusCode: Int)
        fun onDisconnected(endpointId: String)
        fun onPayloadReceived(endpointId: String, payload: Payload)
        fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate)
    }

    private val appContext = context.applicationContext
    private val client: ConnectionsClient by lazy { Nearby.getConnectionsClient(appContext) }
    private val strategy = Strategy.P2P_STAR

    @Volatile
    var listener: Listener? = null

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
            listener?.onConnectionResult(endpointId, resolution.status.statusCode)
        }

        override fun onDisconnected(endpointId: String) {
            Log.d(TAG, "onDisconnected endpoint=$endpointId")
            listener?.onDisconnected(endpointId)
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            Log.d(TAG, "onPayloadReceived endpoint=$endpointId type=${payload.type}")
            listener?.onPayloadReceived(endpointId, payload)
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            listener?.onPayloadTransferUpdate(endpointId, update)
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

    fun isPlayServicesAvailable(): Boolean {
        val status = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext)
        return status == ConnectionResult.SUCCESS
    }

    fun startAdvertising(localName: String): Task<Void> {
        Log.d(TAG, "startAdvertising name=$localName service=${GroupProtocol.SERVICE_ID} strategy=$strategy")
        val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
        return client.startAdvertising(
            GroupProtocol.SERVICE_ID,
            localName,
            connectionLifecycleCallback,
            options
        )
    }

    fun startDiscovery(): Task<Void> {
        Log.d(TAG, "startDiscovery service=${GroupProtocol.SERVICE_ID} strategy=$strategy")
        val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
        return client.startDiscovery(
            GroupProtocol.SERVICE_ID,
            endpointDiscoveryCallback,
            options
        )
    }

    fun stopDiscovery() {
        Log.d(TAG, "stopDiscovery")
        runCatching { client.stopDiscovery() }
    }

    fun requestConnection(localName: String, endpointId: String): Task<Void> =
        client.requestConnection(localName, endpointId, connectionLifecycleCallback)

    fun acceptConnection(endpointId: String): Task<Void> =
        client.acceptConnection(endpointId, payloadCallback)

    fun rejectConnection(endpointId: String): Task<Void> =
        client.rejectConnection(endpointId)

    fun sendBytes(endpointId: String, bytes: ByteArray): Task<Void> =
        client.sendPayload(endpointId, Payload.fromBytes(bytes))

    /** Opens a fresh file payload per endpoint (a payload can only be sent once). */
    fun sendFile(endpointId: String, file: File): Task<Void>? = runCatching {
        client.sendPayload(endpointId, Payload.fromFile(file))
    }.getOrNull()

    fun disconnect(endpointId: String) {
        runCatching { client.disconnectFromEndpoint(endpointId) }
    }

    fun cleanup() {
        Log.d(TAG, "cleanup")
        runCatching { client.stopAdvertising() }
        runCatching { client.stopDiscovery() }
        runCatching { client.stopAllEndpoints() }
    }
}
