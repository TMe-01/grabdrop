package com.example.grabdrop

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.io.FileInputStream
import java.util.concurrent.Executors

/**
 * Offline transfer over Nearby Connections.
 * Sender  = file "armed": advertises right away (pre-warm).
 * Receiver = nothing armed: discovers and connects right away (pre-warm).
 * GRAB on sender opens a time window; DROP on receiver asks for the file.
 */
class ShareEngine(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val onProgress: (Progress) -> Unit
) {
    enum class Phase { SENDING, RECEIVING, SAVING, DONE_SENT, DONE_RECEIVED, FAILED }
    data class Progress(val phase: Phase, val done: Long, val total: Long, val name: String)

    private val client = Nearby.getConnectionsClient(ctx)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val serviceId = "com.example.grabdrop"
    private val strategy = Strategy.P2P_POINT_TO_POINT
    private val windowMs = 15000L

    private var fileUri: Uri? = null
    private var fileName = ""
    private var grabAt = 0L
    private var pendingDropAt = 0L
    private var lastDropAt = 0L
    private var discovering = false
    private var saving = false
    private var sentId = -1L
    private var incomingName: String? = null
    private val incoming = mutableMapOf<Long, Payload>()
    private val connected = mutableSetOf<String>()
    private val requested = mutableSetOf<String>()
    private val known = mutableSetOf<String>()

    // "Send to PC" mode (GrabDrop-PC over Wi-Fi)
    @Volatile var pcMode = false
    @Volatile var pcHost = ""
    private val pc = PcSender(ctx, log, onProgress) { main.post { finish() } }

    val armed get() = fileUri != null
    private val busy get() = sentId != -1L || incoming.isNotEmpty() || saving || pc.running

    // ---------- modes ----------
    fun arm(uri: Uri, name: String) {
        if (busy) { log("busy: wait for current transfer"); return }
        fileUri = uri; fileName = name
        client.stopDiscovery(); client.stopAdvertising(); client.stopAllEndpoints()
        resetPeers(); discovering = false
        if (pcMode) { log("armed for PC: $name  (GRAB to send)"); return }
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
            if (it.message?.contains("8002") == true) log("receiving mode (already discovering)")
            else { discovering = false; log("discovery failed: ${it.message}") }
        }
        log("receiving mode (discovering)")
    }

    fun cancel() {
        pc.cancel()
        if (sentId != -1L) client.cancelPayload(sentId)
        incoming.keys.toList().forEach { client.cancelPayload(it) }
        incoming.clear(); sentId = -1L
        log("cancelled")
        finish()
    }

    fun stop() {
        client.stopAllEndpoints(); client.stopAdvertising(); client.stopDiscovery()
        resetPeers(); discovering = false; io.shutdownNow()
    }

    /** Full reset after a transfer ends (success/fail/cancel) so the next one connects cleanly. */
    private fun finish() {
        client.stopAllEndpoints(); client.stopAdvertising(); client.stopDiscovery()
        resetPeers(); discovering = false; fileUri = null; saving = false
        main.postDelayed({ startReceiving() }, 600)
    }

    private fun resetPeers() { connected.clear(); requested.clear(); known.clear() }

    // ---------- gestures ----------
    fun onGesture(g: Gesture) {
        if (busy) return
        val now = System.currentTimeMillis()
        if (g == Gesture.GRAB && armed) {
            if (pcMode) {
                val u = fileUri ?: return
                log("GRAB - sending to PC")
                pc.send(u, fileName, pcHost)
                return
            }
            grabAt = now; log("GRAB - waiting for drop")
        }
        if (g == Gesture.DROP && !armed) {
            lastDropAt = now
            if (connected.isNotEmpty()) sendDrop() else { pendingDropAt = now; log("DROP - waiting for connection") }
        }
    }

    private fun sendDrop() {
        connected.forEach { client.sendPayload(it, Payload.fromBytes("DROP".toByteArray())) }
        log("DROP sent")
    }

    // ---------- discovery / connection (with retry) ----------
    private fun tryConnect(id: String) {
        if (armed || connected.contains(id) || !requested.add(id)) return
        client.requestConnection("receiver", id, lifecycle)
            .addOnFailureListener { requested.remove(id); retry(id) }
    }

    private fun retry(id: String) {
        main.postDelayed({
            if (!armed && known.contains(id) && !connected.contains(id)) tryConnect(id)
        }, 1500)
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            known.add(id); tryConnect(id)
        }
        override fun onEndpointLost(id: String) { known.remove(id); requested.remove(id) }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            client.acceptConnection(id, payloads)  // MVP: auto-accept
        }
        override fun onConnectionResult(id: String, r: ConnectionResolution) {
            if (r.status.isSuccess) {
                connected.add(id); log("connected (warm)")
                if (!armed && System.currentTimeMillis() - pendingDropAt < windowMs) sendDrop()
            } else {
                requested.remove(id); log("connect failed, retrying")
                retry(id)
            }
        }
        override fun onDisconnected(id: String) {
            connected.remove(id); requested.remove(id)
            if (!busy && !armed) retry(id)
        }
    }

    // ---------- payloads ----------
    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, p: Payload) {
            when (p.type) {
                Payload.Type.BYTES -> {
                    val m = String(p.asBytes()!!)
                    if (m == "DROP") handleDrop(id)
                    else if (m == "NOGRAB") log("sender has NOT grabbed yet: GRAB on sender first, then DROP here")
                    else if (m.startsWith("NAME:")) incomingName = m.removePrefix("NAME:")
                }
                Payload.Type.FILE ->
                    if (System.currentTimeMillis() - lastDropAt <= windowMs) {
                        incoming[p.id] = p
                        onProgress(Progress(Phase.RECEIVING, 0, p.asFile()?.size ?: 0L, incomingName ?: "file"))
                    } else { client.cancelPayload(p.id); log("rejected unsolicited file") }
                else -> {}
            }
        }

        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
            if (u.payloadId == sentId) {
                when (u.status) {
                    PayloadTransferUpdate.Status.IN_PROGRESS ->
                        onProgress(Progress(Phase.SENDING, u.bytesTransferred, u.totalBytes, fileName))
                    PayloadTransferUpdate.Status.SUCCESS -> {
                        sentId = -1L; log("sent")
                        onProgress(Progress(Phase.DONE_SENT, u.totalBytes, u.totalBytes, fileName))
                        finish()
                    }
                    PayloadTransferUpdate.Status.FAILURE, PayloadTransferUpdate.Status.CANCELED -> {
                        sentId = -1L; log("send failed")
                        onProgress(Progress(Phase.FAILED, u.bytesTransferred, u.totalBytes, fileName))
                        finish()
                    }
                }
            } else if (incoming.containsKey(u.payloadId)) {
                val name = incomingName ?: "file"
                when (u.status) {
                    PayloadTransferUpdate.Status.IN_PROGRESS ->
                        onProgress(Progress(Phase.RECEIVING, u.bytesTransferred, u.totalBytes, name))
                    PayloadTransferUpdate.Status.SUCCESS -> incoming.remove(u.payloadId)?.let { save(it) }
                    PayloadTransferUpdate.Status.FAILURE, PayloadTransferUpdate.Status.CANCELED -> {
                        incoming.remove(u.payloadId); log("receive failed")
                        onProgress(Progress(Phase.FAILED, u.bytesTransferred, u.totalBytes, name))
                        finish()
                    }
                }
            }
        }
    }

    private fun handleDrop(endpoint: String) {
        val uri = fileUri ?: return
        if (sentId != -1L) return
        if (System.currentTimeMillis() - grabAt > windowMs) {
            log("drop ignored: no GRAB in last ${windowMs / 1000}s")
            client.sendPayload(endpoint, Payload.fromBytes("NOGRAB".toByteArray()))
            return
        }
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
        if (pfd == null) { log("cannot open file"); return }
        client.sendPayload(endpoint, Payload.fromBytes("NAME:$fileName".toByteArray()))
        val file = Payload.fromFile(pfd)
        sentId = file.id
        client.sendPayload(endpoint, file)
        onProgress(Progress(Phase.SENDING, 0, pfd.statSize.coerceAtLeast(0L), fileName))
        log("sending $fileName")
    }

    /** Copy on a background thread so the UI never freezes on big files. */
    private fun save(p: Payload) {
        val name = incomingName ?: "grabdrop_${System.currentTimeMillis()}"
        val total = p.asFile()?.size ?: 0L
        saving = true
        onProgress(Progress(Phase.SAVING, 0, total, name))
        io.execute {
            try {
                val pfd = p.asFile()!!.asParcelFileDescriptor()
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/GrabDrop")
                }
                val out = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("cannot create file")
                var copied = 0L
                var lastUi = 0L
                FileInputStream(pfd.fileDescriptor).use { i ->
                    ctx.contentResolver.openOutputStream(out)!!.use { o ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            val n = i.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            copied += n
                            val t = System.currentTimeMillis()
                            if (t - lastUi > 300) {
                                lastUi = t
                                val c = copied
                                main.post { onProgress(Progress(Phase.SAVING, c, total, name)) }
                            }
                        }
                    }
                }
                main.post {
                    log("received -> Download/GrabDrop/$name")
                    onProgress(Progress(Phase.DONE_RECEIVED, total, total, name))
                    finish()
                }
            } catch (e: Exception) {
                main.post {
                    log("save failed: ${e.message}")
                    onProgress(Progress(Phase.FAILED, 0, total, name))
                    finish()
                }
            }
        }
    }
}
