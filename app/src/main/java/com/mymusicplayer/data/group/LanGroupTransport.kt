package com.mymusicplayer.data.group

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Offline LAN transport: mDNS (NsdManager) + UDP broadcast discovery and a
 * TCP framed connection protocol. Works on a shared Wi-Fi network without
 * Google Play Services, which makes group playback resilient when Nearby
 * Connections discovery is unavailable.
 */
class LanGroupTransport(context: Context) : GroupTransport {

    private companion object {
        private const val TAG = "GroupLanTransport"
        private const val NSD_SERVICE_TYPE = "_musemeta._tcp."
        private const val UDP_DISCOVERY_PORT = 47823
        private const val BEACON_INTERVAL_MS = 800L
        private const val FILE_CHUNK_SIZE = 64 * 1024
        private const val MAX_FRAME_BYTES = 1_048_576
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val PROGRESS_REPORT_INTERVAL_MS = 100L

        private const val TYPE_BYTES: Byte = 1
        private const val TYPE_FILE_START: Byte = 2
        private const val TYPE_FILE_CHUNK: Byte = 3
        private const val TYPE_FILE_END: Byte = 4
        private const val TYPE_HELLO: Byte = 5
    }

    private data class DiscoveredHostEntry(
        val id: String,
        val name: String,
        val address: InetAddress,
        val port: Int
    )

    private class FileSend(
        val payloadId: Long,
        val file: File,
        val totalBytes: Long
    ) {
        var input: FileInputStream? = null
        var sentBytes: Long = 0L
        var lastReportMs: Long = 0L
    }

    private class LanConnection(
        val endpointId: String,
        val remoteName: String,
        val socket: Socket,
        val input: DataInputStream,
        val output: DataOutputStream,
        val hostSide: Boolean
    ) {
        val established = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val writeSignal = Channel<Unit>(Channel.CONFLATED)
        val queueLock = Any()
        val controlQueue = ArrayDeque<Pair<Byte, ByteArray>>()
        val fileQueue = ArrayDeque<FileSend>()
        var activeFile: FileSend? = null

        // Incoming file state (guarded by synchronized(this)).
        var incomingOut: FileOutputStream? = null
        var incomingFile: File? = null
        var incomingPayloadId: Long = 0L
        var incomingTotal: Long = 0L
        var incomingReceived: Long = 0L
        var incomingLastReportMs: Long = 0L

        fun isOpen(): Boolean = !closed.get() && !socket.isClosed
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdManager: NsdManager? by lazy {
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }
    private val wifiManager: WifiManager? by lazy {
        appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }
    private val transportId: String = UUID.randomUUID().toString().replace("-", "").take(8)
    private val payloadIdGenerator = AtomicLong(System.currentTimeMillis())

    override val label: String = "lan"

    @Volatile
    override var listener: GroupTransport.Listener? = null

    // ── Host (advertising) state ──
    @Volatile
    private var advertising = false
    @Volatile
    private var hostingName = "Android device"
    private var serverSocket: ServerSocket? = null
    private var beaconSocket: DatagramSocket? = null
    private var beaconJob: Job? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null
    private val broadcastTargets = mutableSetOf<InetAddress>()

    // ── Follower (discovery) state ──
    @Volatile
    private var discovering = false
    private var discoveryNsdListener: NsdManager.DiscoveryListener? = null
    private var discoverySocket: DatagramSocket? = null
    private var discoveryJob: Job? = null
    private val discovered = linkedMapOf<String, DiscoveredHostEntry>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    // ── Connections / shared ──
    private val connections = ConcurrentHashMap<String, LanConnection>()
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun isAvailable(): Boolean = true

    // ────────────────────────────────────────────────────────────────────────
    // Host: mDNS registration + UDP broadcast + TCP accept loop
    // ────────────────────────────────────────────────────────────────────────

    override fun startAdvertising(localName: String): Task<Void> {
        stopHostingState()
        hostingName = localName.take(40).ifBlank { "Android device" }
        val server = try {
            ServerSocket(0).apply { reuseAddress = true }
        } catch (error: Exception) {
            Log.w(TAG, "Could not open LAN server socket", error)
            return Tasks.forException(error)
        }
        serverSocket = server
        advertising = true
        acquireMulticastLock()
        computeBroadcastTargets()
        try {
            beaconSocket = DatagramSocket().apply { broadcast = true }
        } catch (error: Exception) {
            Log.w(TAG, "Could not open UDP beacon socket", error)
        }
        Log.d(TAG, "LAN startAdvertising id=$transportId name=$hostingName port=${server.localPort}")

        scope.launch { acceptLoop(server) }
        beaconJob?.cancel()
        beaconJob = scope.launch {
            while (isActive && advertising) {
                sendBeacon()
                delay(BEACON_INTERVAL_MS)
            }
        }
        registerNsdService(server.localPort)
        return Tasks.forResult(null)
    }

    private fun registerNsdService(port: Int) {
        val manager = nsdManager ?: return
        val safeName = hostingName.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(20)
            .ifBlank { "Android" }
        val info = NsdServiceInfo().apply {
            serviceName = "MMP-$transportId-$safeName"
            serviceType = NSD_SERVICE_TYPE
            this.port = port
            try {
                setAttribute("id", transportId)
                setAttribute("name", hostingName)
            } catch (error: Exception) {
                Log.w(TAG, "Could not attach NSD TXT attributes", error)
            }
        }
        val registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "NSD registered as ${serviceInfo.serviceName}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed code=$errorCode (UDP beacon will still advertise)")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "NSD unregistered ${serviceInfo.serviceName}")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed code=$errorCode")
            }
        }
        nsdRegistrationListener = registrationListener
        runCatching {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        }.onFailure { error ->
            Log.w(TAG, "NSD registerService threw", error)
        }
    }

    private fun computeBroadcastTargets() {
        broadcastTargets.clear()
        runCatching { broadcastTargets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                nif.interfaceAddresses.forEach { address ->
                    address.broadcast?.let { broadcastTargets.add(it) }
                }
            }
        }
    }

    private fun sendBeacon() {
        val socket = beaconSocket ?: return
        val port = serverSocket?.localPort ?: return
        if (!advertising || port <= 0) return
        val safeField = hostingName.replace('|', ' ').replace('\n', ' ').take(40)
        val payload = "MMP1|$transportId|$safeField|$port".toByteArray(Charsets.UTF_8)
        broadcastTargets.forEach { address ->
            runCatching {
                socket.send(DatagramPacket(payload, payload.size, address, UDP_DISCOVERY_PORT))
            }
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (advertising && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (error: Exception) {
                if (advertising && !server.isClosed) Log.w(TAG, "LAN accept failed: ${error.message}")
                break
            }
            scope.launch { handleIncomingSocket(socket) }
        }
    }

    private fun handleIncomingSocket(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val (type, payload) = readFrame(input)
            if (type != TYPE_HELLO) {
                Log.w(TAG, "Rejected LAN socket: expected hello, got type=$type")
                runCatching { socket.close() }
                return
            }
            val remoteName = String(payload, Charsets.UTF_8).take(40).ifBlank { "Android device" }
            val endpointId = "c-" + UUID.randomUUID().toString().replace("-", "").take(8)
            val connection = LanConnection(endpointId, remoteName, socket, input, output, hostSide = true)
            connection.established.set(true)
            connections[endpointId] = connection
            Log.d(TAG, "LAN accepted connection id=$endpointId name=$remoteName from ${socket.inetAddress?.hostAddress}")
            postToMain {
                listener?.onConnectionInitiated(endpointId, remoteName, "LAN")
                listener?.onConnectionResult(endpointId, true)
            }
            startWriter(connection)
            readLoop(connection)
        } catch (error: Exception) {
            Log.d(TAG, "LAN incoming connection ended: ${error.message}")
            runCatching { socket.close() }
        }
    }

    private fun stopHostingState() {
        advertising = false
        beaconJob?.cancel()
        beaconJob = null
        runCatching { beaconSocket?.close() }
        beaconSocket = null
        broadcastTargets.clear()
        nsdRegistrationListener?.let { listener ->
            runCatching { nsdManager?.unregisterService(listener) }
        }
        nsdRegistrationListener = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    // ────────────────────────────────────────────────────────────────────────
    // Follower: mDNS discovery + UDP broadcast listener
    // ────────────────────────────────────────────────────────────────────────

    override fun startDiscovery(): Task<Void> {
        stopDiscovery()
        discovering = true
        acquireMulticastLock()

        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                soTimeout = 1000
            }
        } catch (error: Exception) {
            Log.w(TAG, "UDP discovery bind failed: ${error.message} (mDNS still active)")
            null
        }
        discoverySocket = socket
        Log.d(TAG, "LAN startDiscovery id=$transportId udp=${socket != null}")
        if (socket != null) {
            discoveryJob = scope.launch { udpReceiveLoop(socket) }
        }
        startNsdDiscovery()
        return Tasks.forResult(null)
    }

    private fun startNsdDiscovery() {
        val manager = nsdManager ?: return
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "NSD discovery started $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.startsWith(NSD_SERVICE_TYPE) == true) {
                    enqueueResolve(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val id = parseIdFromServiceName(serviceInfo.serviceName) ?: return
                mainHandler.post { removeDiscovered(id) }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "NSD discovery stopped $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD discovery start failed code=$errorCode (UDP discovery still active)")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD discovery stop failed code=$errorCode")
            }
        }
        discoveryNsdListener = discoveryListener
        runCatching {
            manager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.onFailure { error ->
            Log.w(TAG, "NSD discoverServices threw", error)
        }
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        mainHandler.post {
            if (!discovering) return@post
            resolveQueue.addLast(serviceInfo)
            resolveNext()
        }
    }

    private fun resolveNext() {
        if (resolving || !discovering) return
        val manager = nsdManager ?: return
        val next = resolveQueue.pollFirst() ?: return
        resolving = true
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                mainHandler.post {
                    Log.w(TAG, "NSD resolve failed for ${serviceInfo.serviceName} code=$errorCode")
                    resolving = false
                    resolveNext()
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                mainHandler.post {
                    resolving = false
                    val attributes = serviceInfo.attributes
                    val id = attributes?.get("id")?.toString(Charsets.UTF_8)
                        ?: parseIdFromServiceName(serviceInfo.serviceName)
                    val name = attributes?.get("name")?.toString(Charsets.UTF_8)
                        ?: parseNameFromServiceName(serviceInfo.serviceName)
                    val address = serviceInfo.host
                    if (id != null && address != null && serviceInfo.port > 0) {
                        registerDiscovered(id, name, address, serviceInfo.port)
                    }
                    resolveNext()
                }
            }
        }
        runCatching {
            manager.resolveService(next, resolveListener)
        }.onFailure { error ->
            Log.w(TAG, "NSD resolveService threw", error)
            resolving = false
            resolveNext()
        }
    }

    private fun udpReceiveLoop(socket: DatagramSocket) {
        val buffer = ByteArray(1024)
        while (discovering && !socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (error: Exception) {
                if (discovering && !socket.isClosed) Log.w(TAG, "UDP receive failed: ${error.message}")
                break
            }
            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
            val parts = text.split("|")
            if (parts.size < 4 || parts[0] != "MMP1") continue
            val id = parts[1].takeIf { it.isNotBlank() } ?: continue
            val port = parts[3].toIntOrNull() ?: continue
            if (port !in 1..65535) continue
            val name = parts[2].ifBlank { "Android device" }
            val address = packet.address ?: continue
            postToMain { registerDiscovered(id, name, address, port) }
        }
    }

    private fun registerDiscovered(id: String, name: String, address: InetAddress, port: Int) {
        if (!discovering) return
        val existing = discovered[id]
        discovered[id] = DiscoveredHostEntry(id, name, address, port)
        if (existing == null) {
            Log.d(TAG, "LAN discovered host id=$id name=$name addr=${address.hostAddress}:$port")
            listener?.onEndpointFound(id, name)
        }
    }

    private fun removeDiscovered(id: String) {
        if (discovered.remove(id) != null) {
            listener?.onEndpointLost(id)
        }
    }

    override fun stopDiscovery() {
        val wasDiscovering = discovering
        discovering = false
        discoveryJob?.cancel()
        discoveryJob = null
        runCatching { discoverySocket?.close() }
        discoverySocket = null
        discoveryNsdListener?.let { listener ->
            runCatching { nsdManager?.stopServiceDiscovery(listener) }
        }
        discoveryNsdListener = null
        resolveQueue.clear()
        resolving = false
        val ids = discovered.keys.toList()
        discovered.clear()
        if (wasDiscovering && ids.isNotEmpty()) {
            postToMain { ids.forEach { listener?.onEndpointLost(it) } }
        }
        if (!advertising) releaseMulticastLock()
    }

    // ────────────────────────────────────────────────────────────────────────
    // Connection management
    // ────────────────────────────────────────────────────────────────────────

    override fun requestConnection(localName: String, endpointId: String): Task<Void> {
        val target = discovered[endpointId]
            ?: return Tasks.forException(IllegalStateException("Host is no longer available"))
        val name = localName.take(40).ifBlank { "Android device" }
        scope.launch {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(target.address, target.port), CONNECT_TIMEOUT_MS)
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                writeFrame(output, TYPE_HELLO, name.toByteArray(Charsets.UTF_8))
                val connection = LanConnection(endpointId, target.name, socket, input, output, hostSide = false)
                connection.established.set(true)
                connections[endpointId] = connection
                Log.d(TAG, "LAN connected to host id=$endpointId name=${target.name} addr=${target.address.hostAddress}:${target.port}")
                postToMain {
                    listener?.onConnectionInitiated(endpointId, target.name, "LAN")
                    listener?.onConnectionResult(endpointId, true)
                }
                startWriter(connection)
                readLoop(connection)
            } catch (error: Exception) {
                Log.w(TAG, "LAN connect to $endpointId failed: ${error.message}")
                runCatching { socket.close() }
                postToMain { listener?.onConnectionResult(endpointId, false) }
            }
        }
        return Tasks.forResult(null)
    }

    override fun acceptConnection(endpointId: String): Task<Void> = Tasks.forResult(null)

    override fun rejectConnection(endpointId: String): Task<Void> {
        connections[endpointId]?.let { closeConnection(it, notify = true) }
        return Tasks.forResult(null)
    }

    override fun disconnect(endpointId: String) {
        connections[endpointId]?.let { closeConnection(it, notify = true) }
    }

    override fun sendBytes(endpointId: String, bytes: ByteArray): Task<Void> {
        val connection = connections[endpointId]
            ?: return Tasks.forException(IllegalStateException("Not connected to $endpointId"))
        if (!connection.isOpen()) {
            return Tasks.forException(IllegalStateException("Connection to $endpointId is closed"))
        }
        synchronized(connection.queueLock) {
            connection.controlQueue.addLast(TYPE_BYTES to bytes)
        }
        connection.writeSignal.trySend(Unit)
        return Tasks.forResult(null)
    }

    override fun sendFile(endpointId: String, file: File): Task<Void> {
        val connection = connections[endpointId]
            ?: return Tasks.forException(IllegalStateException("Not connected to $endpointId"))
        if (!connection.isOpen()) {
            return Tasks.forException(IllegalStateException("Connection to $endpointId is closed"))
        }
        val payloadId = payloadIdGenerator.incrementAndGet()
        val totalBytes = file.length()
        val startPayload = ByteBuffer.allocate(16)
            .putLong(payloadId)
            .putLong(totalBytes)
            .array()
        synchronized(connection.queueLock) {
            connection.controlQueue.addLast(TYPE_FILE_START to startPayload)
            connection.fileQueue.addLast(FileSend(payloadId, file, totalBytes))
        }
        connection.writeSignal.trySend(Unit)
        return Tasks.forResult(null)
    }

    private fun closeConnection(connection: LanConnection, notify: Boolean) {
        if (!connection.closed.compareAndSet(false, true)) return
        runCatching { connection.socket.close() }
        connections.remove(connection.endpointId, connection)
        runCatching { connection.activeFile?.input?.close() }
        synchronized(connection) { discardIncomingLocked(connection) }
        if (notify && connection.established.get()) {
            postToMain { listener?.onDisconnected(connection.endpointId) }
        }
    }

    override fun cleanup() {
        Log.d(TAG, "LAN cleanup")
        stopHostingState()
        stopDiscovery()
        connections.values.toList().forEach { closeConnection(it, notify = false) }
        connections.clear()
        releaseMulticastLock()
    }

    // ────────────────────────────────────────────────────────────────────────
    // Writer loop (single ordered writer per connection)
    // ────────────────────────────────────────────────────────────────────────

    private fun startWriter(connection: LanConnection) {
        scope.launch {
            try {
                while (connection.isOpen()) {
                    var wrote = false
                    while (true) {
                        val frame = synchronized(connection.queueLock) {
                            connection.controlQueue.pollFirst()
                        } ?: break
                        writeFrame(connection.output, frame.first, frame.second)
                        wrote = true
                    }

                    var file = connection.activeFile
                    if (file == null) {
                        file = synchronized(connection.queueLock) {
                            connection.fileQueue.pollFirst()?.also { connection.activeFile = it }
                        }
                    }
                    if (file != null) {
                        wrote = true
                        if (!writeNextFileChunk(connection, file)) {
                            connection.activeFile = null
                        }
                        if (connection.activeFile == null) {
                            runCatching { file.input?.close() }
                        }
                    }

                    if (!wrote) {
                        withTimeoutOrNull(150L) { connection.writeSignal.receive() }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (connection.isOpen()) Log.w(TAG, "LAN writer failed: ${error.message}")
                closeConnection(connection, notify = true)
            }
        }
    }

    /** Returns false when the active file transfer has finished or failed. */
    private fun writeNextFileChunk(connection: LanConnection, file: FileSend): Boolean {
        if (file.input == null) {
            val stream = try {
                FileInputStream(file.file)
            } catch (error: Exception) {
                Log.w(TAG, "Could not open ${file.file.name}: ${error.message}")
                reportOutgoingFinished(connection, file.payloadId, "Could not open file to send")
                return false
            }
            file.input = stream
        }
        val remaining = file.totalBytes - file.sentBytes
        if (remaining <= 0L) {
            writeFrame(connection.output, TYPE_FILE_END, ByteArray(0))
            reportOutgoingFinished(connection, file.payloadId, null)
            return false
        }
        val want = minOf(FILE_CHUNK_SIZE.toLong(), remaining).toInt()
        val buffer = ByteArray(want)
        val read = try {
            file.input!!.read(buffer)
        } catch (error: Exception) {
            Log.w(TAG, "File read failed: ${error.message}")
            reportOutgoingFinished(connection, file.payloadId, "File read failed")
            return false
        }
        if (read <= 0) {
            reportOutgoingFinished(connection, file.payloadId, "File changed while sending")
            return false
        }
        writeFrame(connection.output, TYPE_FILE_CHUNK, if (read == want) buffer else buffer.copyOf(read))
        file.sentBytes += read
        val now = SystemClock.elapsedRealtime()
        if (file.sentBytes >= file.totalBytes || now - file.lastReportMs >= PROGRESS_REPORT_INTERVAL_MS) {
            file.lastReportMs = now
            reportOutgoingProgress(connection, file)
        }
        if (file.sentBytes >= file.totalBytes) {
            writeFrame(connection.output, TYPE_FILE_END, ByteArray(0))
            reportOutgoingFinished(connection, file.payloadId, null)
            return false
        }
        return true
    }

    private fun reportOutgoingProgress(connection: LanConnection, file: FileSend) {
        val sent = file.sentBytes
        val total = file.totalBytes
        val id = file.payloadId
        postToMain { listener?.onOutgoingFileProgress(connection.endpointId, id, sent, total) }
    }

    private fun reportOutgoingFinished(connection: LanConnection, payloadId: Long, error: String?) {
        postToMain { listener?.onOutgoingFileFinished(connection.endpointId, payloadId, error) }
    }

    // ────────────────────────────────────────────────────────────────────────
    // Reader loop
    // ────────────────────────────────────────────────────────────────────────

    private fun readLoop(connection: LanConnection) {
        try {
            while (connection.isOpen()) {
                val (type, payload) = readFrame(connection.input)
                when (type) {
                    TYPE_BYTES -> {
                        val bytes = payload
                        postToMain { listener?.onBytesReceived(connection.endpointId, bytes) }
                    }
                    TYPE_FILE_START -> handleIncomingFileStart(connection, payload)
                    TYPE_FILE_CHUNK -> handleIncomingFileChunk(connection, payload)
                    TYPE_FILE_END -> handleIncomingFileEnd(connection)
                    TYPE_HELLO -> Unit
                    else -> Log.w(TAG, "Ignoring unknown LAN frame type=$type")
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (connection.isOpen()) Log.d(TAG, "LAN read loop ended: ${error.message}")
            val failedIncoming = synchronized(connection) {
                val had = connection.incomingFile != null
                val id = connection.incomingPayloadId
                if (had) discardIncomingLocked(connection)
                if (had) id else null
            }
            if (failedIncoming != null) {
                postToMain {
                    listener?.onIncomingFileFinished(
                        connection.endpointId,
                        failedIncoming,
                        null,
                        "Connection closed during transfer"
                    )
                }
            }
            closeConnection(connection, notify = true)
        }
    }

    private fun handleIncomingFileStart(connection: LanConnection, payload: ByteArray) {
        if (payload.size < 16) {
            Log.w(TAG, "Malformed FILE_START from ${connection.endpointId}")
            return
        }
        val buffer = ByteBuffer.wrap(payload)
        val payloadId = buffer.long
        val totalBytes = buffer.long
        val directory = File(appContext.cacheDir, "group_lan_incoming").apply { mkdirs() }
        val temp = runCatching { File.createTempFile("incoming_", ".part", directory) }.getOrNull()
        if (temp == null) {
            postToMain {
                listener?.onIncomingFileFinished(connection.endpointId, payloadId, null, "Could not create temp file")
            }
            return
        }
        synchronized(connection) {
            discardIncomingLocked(connection)
            connection.incomingFile = temp
            connection.incomingOut = FileOutputStream(temp)
            connection.incomingPayloadId = payloadId
            connection.incomingTotal = totalBytes
            connection.incomingReceived = 0L
            connection.incomingLastReportMs = 0L
        }
        postToMain { listener?.onIncomingFileProgress(connection.endpointId, payloadId, 0L, totalBytes) }
    }

    private fun handleIncomingFileChunk(connection: LanConnection, payload: ByteArray) {
        val report: Triple<Long, Long, Long>?
        synchronized(connection) {
            val out = connection.incomingOut
            if (out == null) {
                Log.w(TAG, "FILE_CHUNK without FILE_START from ${connection.endpointId}")
                return
            }
            out.write(payload)
            connection.incomingReceived += payload.size
            val now = SystemClock.elapsedRealtime()
            if (connection.incomingLastReportMs == 0L ||
                now - connection.incomingLastReportMs >= PROGRESS_REPORT_INTERVAL_MS ||
                connection.incomingReceived >= connection.incomingTotal
            ) {
                connection.incomingLastReportMs = now
                report = Triple(
                    connection.incomingPayloadId,
                    connection.incomingReceived,
                    connection.incomingTotal
                )
            } else {
                report = null
            }
        }
        if (report != null) {
            val (id, received, total) = report
            postToMain { listener?.onIncomingFileProgress(connection.endpointId, id, received, total) }
        }
    }

    private fun handleIncomingFileEnd(connection: LanConnection) {
        val temp: File?
        val payloadId: Long
        val received: Long
        synchronized(connection) {
            temp = connection.incomingFile
            payloadId = connection.incomingPayloadId
            received = connection.incomingReceived
            runCatching { connection.incomingOut?.flush() }
            runCatching { connection.incomingOut?.close() }
            connection.incomingOut = null
            connection.incomingFile = null
            connection.incomingReceived = 0L
            connection.incomingTotal = 0L
            connection.incomingLastReportMs = 0L
        }
        if (temp == null) {
            postToMain {
                listener?.onIncomingFileFinished(connection.endpointId, payloadId, null, "File transfer failed")
            }
            return
        }
        Log.d(TAG, "Incoming LAN file complete: ${temp.name} ($received bytes)")
        postToMain {
            listener?.onIncomingFileProgress(connection.endpointId, payloadId, received, received)
            listener?.onIncomingFileFinished(connection.endpointId, payloadId, temp, null)
        }
    }

    private fun discardIncomingLocked(connection: LanConnection) {
        runCatching { connection.incomingOut?.close() }
        connection.incomingOut = null
        runCatching { connection.incomingFile?.delete() }
        connection.incomingFile = null
        connection.incomingPayloadId = 0L
        connection.incomingTotal = 0L
        connection.incomingReceived = 0L
        connection.incomingLastReportMs = 0L
    }

    // ────────────────────────────────────────────────────────────────────────
    // Framing + helpers
    // ────────────────────────────────────────────────────────────────────────

    private fun writeFrame(output: DataOutputStream, type: Byte, payload: ByteArray) {
        output.writeByte(type.toInt())
        output.writeInt(payload.size)
        if (payload.isNotEmpty()) output.write(payload)
        output.flush()
    }

    private fun readFrame(input: DataInputStream): Pair<Byte, ByteArray> {
        val type = input.readByte()
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME_BYTES) error("Invalid frame length $length")
        val payload = ByteArray(length)
        if (length > 0) input.readFully(payload)
        return type to payload
    }

    private fun parseIdFromServiceName(serviceName: String?): String? {
        if (serviceName == null || !serviceName.startsWith("MMP-")) return null
        return serviceName.split("-", limit = 3).getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun parseNameFromServiceName(serviceName: String?): String {
        if (serviceName == null) return "Android device"
        return serviceName.split("-", limit = 3).getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Android device"
    }

    private fun acquireMulticastLock() {
        val lock = multicastLock ?: runCatching {
            wifiManager?.createMulticastLock("MuseMetaGroup")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull() ?: return
        multicastLock = lock
        if (!lock.isHeld) runCatching { lock.acquire() }
    }

    private fun releaseMulticastLock() {
        if (advertising || discovering) return
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    private fun postToMain(block: () -> Unit) {
        mainHandler.post {
            try {
                block()
            } catch (error: Exception) {
                Log.e(TAG, "LAN listener callback failed", error)
            }
        }
    }
}
