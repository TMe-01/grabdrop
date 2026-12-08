package com.example.grabdrop

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.io.FileInputStream

/**
 * Offline transfer over Nearby Connections (BLE discovery -> Wi-Fi upgrade).
 * Sender  = a device with a file "armed": advertises right away (pre-warm).
 * Receiver = device with nothing armed: discovers and connects right away (pre-warm).
 * Protocol: sender GRAB sets a time window; receiver DROP sends "DROP"; sender then streams the file.
 */
class ShareEngine(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val onSent: () -> Unit
) {
    private val client = Nearby.getConnectionsClient(ctx)
    private val serviceId = "com.example.grabdrop"
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private val windowMs = 15000L

    private var fileUri: Uri? = null
    private var fileName = ""
    private var grabAt = 0L
    private var pendingDropAt = 0L
    private var lastDropAt = 0L
    private var discovering = false
    private var sentId = -1L
    private var incomingName: String? = null
    private val incoming = mutableMapOf<Long, Payload>()
    private val connected = mutableSetOf<String>()
    private val requested = mutableSetOf<String>()

    val armed get() = fileUri != null

    fun arm(uri: Uri, name: String) {
        fileUri = uri; fileName = name
        client.stopDiscovery(); client.stopAdvertising(); client.stopAllEndpoints(); resetPeers()
        discovering = false
        client.startAdvertising(
            android.os.Build.MODEL, serviceId, lifecycle,
            AdvertisingOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener { log("advertise failed: ${it.message}") }
        log("armed: $name (advertising)")
    }

    fun startReceiving() {
        fileUri = null
        client.stopAdvertising()
        if (discovering) { log("receiving mode (already discovering)"); return }
        resetPeers()
        discovering = true
        client.startDiscovery(
            serviceId, discovery,
            DiscoveryOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener {
            // 8002 = already discovering: that's fine, we are in receive mode
            if (it.message?.contains("8002") == true) log("receiving mode (already discovering)")
            else { discovering = false; log("discovery failed: ${it.message}") }
        }
        log("receiving mode (discovering)")
    }

    fun stop() { client.stopAllEndpoints(); client.stopAdvertising(); client.stopDiscovery(); resetPeers(); discovering = false }

    fun onGesture(g: Gesture) {
        val now = System.currentTimeMillis()
        if (g == Gesture.GRAB && armed) { grabAt = now; log("GRAB - waiting for drop") }
        if (g == Gesture.DROP && !armed) {
            lastDropAt = now
            if (connected.isNotEmpty()) sendDrop() else { pendingDropAt = now; log("DROP - waiting for connection") }
        }
    }

    private fun sendDrop() {
        connected.forEach { client.sendPayload(it, Payload.fromBytes("DROP".toByteArray())) }
        log("DROP sent")
    }

    private fun resetPeers() { connected.clear(); requested.clear() }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (requested.add(id)) client.requestConnection("receiver", id, lifecycle)
        }
        override fun onEndpointLost(id: String) { requested.remove(id) }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            client.acceptConnection(id, payloads)  // MVP: auto-accept (see README: add auth check)
        }
        override fun onConnectionResult(id: String, r: ConnectionResolution) {
            if (r.status.isSuccess) {
                connected.add(id); log("connected (warm)")
                if (!armed && System.currentTimeMillis() - pendingDropAt < windowMs) sendDrop()
            }
        }
        override fun onDisconnected(id: String) { connected.remove(id); requested.remove(id) }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, p: Payload) {
            when (p.type) {
                Payload.Type.BYTES -> {
                    val m = String(p.asBytes()!!)
                    if (m == "DROP") handleDrop(id)
                    else if (m == "NOGRAB") log("sender has NOT grabbed yet: do GRAB on sender first, then DROP here")
                    else if (m.startsWith("NAME:")) incomingName = m.removePrefix("NAME:")
                }
                Payload.Type.FILE ->
                    if (System.currentTimeMillis() - lastDropAt <= windowMs) incoming[p.id] = p
                    else { client.cancelPayload(p.id); log("rejected unsolicited file") }
                else -> {}
            }
        }
        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
            if (u.status != PayloadTransferUpdate.Status.SUCCESS) return
            if (u.payloadId == sentId) { log("sent"); sentId = -1; onSent(); return }
            incoming.remove(u.payloadId)?.let { save(it) }
        }
    }

    private fun handleDrop(endpoint: String) {
        val uri = fileUri ?: return
        if (System.currentTimeMillis() - grabAt > windowMs) {
            log("drop ignored: no GRAB in last ${windowMs / 1000}s")
            client.sendPayload(endpoint, Payload.fromBytes("NOGRAB".toByteArray()))
            return
        }
        client.sendPayload(endpoint, Payload.fromBytes("NAME:$fileName".toByteArray()))
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: return
        val file = Payload.fromFile(pfd)
        sentId = file.id
        client.sendPayload(endpoint, file)
        log("sending $fileName")
    }

    private fun save(p: Payload) {
        val name = incomingName ?: "grabdrop_${System.currentTimeMillis()}"
        val pfd = p.asFile()?.asParcelFileDescriptor() ?: return
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/GrabDrop")
        }
        val out = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        FileInputStream(pfd.fileDescriptor).use { i ->
            ctx.contentResolver.openOutputStream(out)!!.use { o -> i.copyTo(o) }
        }
        log("received -> Download/GrabDrop/$name")
    }
}
