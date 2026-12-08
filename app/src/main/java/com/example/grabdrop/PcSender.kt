package com.example.grabdrop

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors

/** Sends a file to GrabDrop-PC over local Wi-Fi (UDP discovery + plain TCP stream). */
class PcSender(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val onProgress: (ShareEngine.Progress) -> Unit,
    private val onEnd: () -> Unit
) {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile var running = false
        private set
    @Volatile private var cancelled = false
    @Volatile private var socket: Socket? = null

    fun cancel() { cancelled = true; try { socket?.close() } catch (_: Exception) {} }

    fun send(uri: Uri, name: String, hostText: String) {
        if (running) return
        running = true; cancelled = false
        io.execute {
            var total = 0L
            var ok = false
            try {
                val (host, port) = resolve(hostText)
                    ?: throw IllegalStateException("PC not found. Open GrabDrop-PC (same Wi-Fi) or type its IP")
                log("PC at $host:$port")
                total = ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                if (total <= 0) throw IllegalStateException("cannot read file size")

                val s = Socket()
                socket = s
                s.tcpNoDelay = true
                s.sendBufferSize = 1 shl 20
                s.connect(InetSocketAddress(host, port), 5000)
                val out = s.getOutputStream()
                val inp = s.getInputStream()

                val header = JSONObject().put("v", 1).put("name", name).put("size", total).toString() + "\n"
                out.write(header.toByteArray(Charsets.UTF_8)); out.flush()
                log("waiting for PC to accept (DROP on PC)")
                s.soTimeout = 45000
                var line = readLine(inp)
                if (line == "WAIT") line = readLine(inp)
                if (line != "GO") throw IllegalStateException("PC declined or timed out")

                s.soTimeout = 30000
                onProgress(ShareEngine.Progress(ShareEngine.Phase.SENDING, 0, total, name))
                log("sending $name to PC")
                ctx.contentResolver.openInputStream(uri)!!.use { input ->
                    val buf = ByteArray(256 * 1024)
                    var sent = 0L
                    var lastUi = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        val t = System.currentTimeMillis()
                        if (t - lastUi > 150) {
                            lastUi = t
                            onProgress(ShareEngine.Progress(ShareEngine.Phase.SENDING, sent, total, name))
                        }
                    }
                }
                out.flush()
                ok = readLine(inp) == "OK"
                if (!ok) throw IllegalStateException("PC did not confirm")
                log("sent to PC")
                onProgress(ShareEngine.Progress(ShareEngine.Phase.DONE_SENT, total, total, name))
            } catch (e: Exception) {
                log(if (cancelled) "cancelled" else "PC send failed: ${e.message}")
                onProgress(ShareEngine.Progress(ShareEngine.Phase.FAILED, 0, total, name))
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                socket = null
                running = false
                onEnd()
            }
        }
    }

    private fun readLine(i: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) throw IOException("connection closed")
            if (c == '\n'.code) break
            sb.append(c.toChar())
        }
        return sb.toString().trim()
    }

    private fun resolve(text: String): Pair<String, Int>? {
        val t = text.trim()
        if (t.isNotEmpty()) {
            val parts = t.split(":")
            return parts[0] to (parts.getOrNull(1)?.toIntOrNull() ?: 40112)
        }
        return discover()
    }

    private fun broadcastTargets(): List<InetAddress> {
        val list = mutableListOf(InetAddress.getByName("255.255.255.255"))
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION") val d = wm.dhcpInfo
            if (d != null && d.ipAddress != 0 && d.netmask != 0) {
                val b = (d.ipAddress and d.netmask) or d.netmask.inv()
                list += InetAddress.getByAddress(byteArrayOf(
                    b.toByte(), (b shr 8).toByte(), (b shr 16).toByte(), (b shr 24).toByte()))
            }
        } catch (_: Exception) {}
        return list
    }

    private fun discover(): Pair<String, Int>? {
        log("searching for PC...")
        DatagramSocket().use { s ->
            s.broadcast = true
            s.soTimeout = 600
            val msg = "GRABDROP_DISCOVER".toByteArray()
            val targets = broadcastTargets()
            val buf = ByteArray(256)
            repeat(5) {
                for (a in targets) {
                    try { s.send(DatagramPacket(msg, msg.size, a, 40111)) } catch (_: Exception) {}
                }
                try {
                    val r = DatagramPacket(buf, buf.size)
                    s.receive(r)
                    val text = String(r.data, 0, r.length)
                    if (text.startsWith("GRABDROP_HERE:")) {
                        val port = text.split(":")[1].toInt()
                        return r.address.hostAddress!! to port
                    }
                } catch (_: SocketTimeoutException) {}
            }
        }
        return null
    }
}
