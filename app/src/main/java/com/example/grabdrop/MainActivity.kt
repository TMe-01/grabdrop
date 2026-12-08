package com.example.grabdrop

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Size
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.example.grabdrop.ShareEngine.Phase
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var hand: TextView
    private lateinit var progressText: TextView
    private lateinit var bar: ProgressBar
    private lateinit var preview: PreviewView
    private lateinit var engine: ShareEngine
    private var detector: HandGestureDetector? = null
    private val lines = ArrayDeque<String>()
    private val camExecutor = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    // transfer UI state
    private var active = false
    private var tStart = 0L
    private var tEnd = 0L
    private var last: ShareEngine.Progress? = null
    private var sampleT = 0L
    private var sampleDone = 0L
    private var speed = 0.0 // bytes per second

    private val ticker = object : Runnable {
        override fun run() { render(); if (active) ui.postDelayed(this, 500) }
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) engine.arm(uri, nameOf(uri))
    }
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) start() else log("permissions denied")
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hand = TextView(this).apply { textSize = 16f; text = "hand: -"; setPadding(24, 8, 24, 8) }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        progressText = TextView(this).apply { textSize = 15f; setPadding(24, 8, 24, 8); text = "No transfer yet" }
        status = TextView(this).apply { textSize = 12f; setPadding(24, 8, 24, 8) }
        preview = PreviewView(this)
        val pick = Button(this).apply { text = "Pick file"; setOnClickListener { picker.launch(arrayOf("*/*")) } }
        val recv = Button(this).apply { text = "Receive"; setOnClickListener { engine.startReceiving() } }
        val cancel = Button(this).apply { text = "Cancel"; setOnClickListener { engine.cancel() } }
        val prefs = getSharedPreferences("gd", MODE_PRIVATE)
        val pcCheck = CheckBox(this).apply { text = "Send to PC (same Wi-Fi)"; isChecked = prefs.getBoolean("pc", false) }
        val pcIp = EditText(this).apply {
            hint = "PC IP (optional) e.g. 192.168.1.20"; setText(prefs.getString("ip", "")); setSingleLine()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pick, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(recv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(cancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(hand, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(progressText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(pcCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(pcIp, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        })
        engine = ShareEngine(this, ::log, ::onProgress)
        engine.pcMode = pcCheck.isChecked
        engine.pcHost = pcIp.text.toString().trim()
        pcCheck.setOnCheckedChangeListener { _, c ->
            engine.pcMode = c; prefs.edit().putBoolean("pc", c).apply()
        }
        pcIp.doAfterTextChanged {
            val v = (it?.toString() ?: "").trim()
            engine.pcHost = v; prefs.edit().putString("ip", v).apply()
        }
        val needed = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 31) needed += listOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.NEARBY_WIFI_DEVICES
        perms.launch(needed.toTypedArray())
    }

    private fun start() {
        detector = try {
            HandGestureDetector(this, { g -> log("gesture: $g"); engine.onGesture(g) },
                { st -> runOnUiThread { hand.text = "hand: $st" } })
        } catch (e: Exception) {
            log("Model missing/failed: ${e.message}"); return
        }
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val provider = f.get()
            val p = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val a = ImageAnalysis.Builder()
                .setTargetResolution(Size(640, 480))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build().also {
                    it.setAnalyzer(camExecutor) { img ->
                        val d = detector
                        if (d != null) d.analyze(img) else img.close()
                    }
                }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, p, a)
        }, ContextCompat.getMainExecutor(this))
        engine.startReceiving()
    }

    // ---------- progress UI ----------
    private fun onProgress(p: ShareEngine.Progress) = runOnUiThread {
        val running = p.phase == Phase.SENDING || p.phase == Phase.RECEIVING || p.phase == Phase.SAVING
        if (running && !active) {
            active = true
            tStart = SystemClock.elapsedRealtime(); tEnd = tStart
            sampleT = tStart; sampleDone = 0L; speed = 0.0
            detector?.paused = true          // free CPU while transferring
            ui.post(ticker)
        }
        if (!running) {
            if (active) { active = false; tEnd = SystemClock.elapsedRealtime() }
            detector?.paused = false
        }
        last = p
        render()
    }

    private fun render() {
        val p = last ?: return
        val now = SystemClock.elapsedRealtime()
        val elapsed = (if (active) now else tEnd) - tStart
        if (active && p.phase != Phase.SAVING && now - sampleT >= 1000) {
            speed = (p.done - sampleDone) * 1000.0 / (now - sampleT)
            sampleT = now; sampleDone = p.done
        }
        val pct = if (p.total > 0) (p.done * 100 / p.total).toInt().coerceIn(0, 100) else 0
        bar.progress = if (p.phase == Phase.DONE_SENT || p.phase == Phase.DONE_RECEIVED) 100 else pct
        val avg = if (elapsed > 0) p.total * 1000.0 / elapsed else 0.0
        progressText.text = when (p.phase) {
            Phase.SENDING, Phase.RECEIVING -> {
                val verb = if (p.phase == Phase.SENDING) "Sending" else "Receiving"
                val left = if (speed > 1 && p.total > p.done)
                    fmtTime(((p.total - p.done) / speed * 1000).toLong()) else "--:--"
                var t = "$verb ${p.name}\n$pct%  •  ${mb(p.done)} / ${mb(p.total)}\n" +
                    "${rate(speed)}  •  Elapsed ${fmtTime(elapsed)}  •  Left ~$left"
                if (elapsed > 6000 && speed < 500_000)
                    t += "\n⚠ Slow link: turn Wi-Fi ON on both phones"
                t
            }
            Phase.SAVING -> "Saving ${p.name} to Downloads/GrabDrop...  $pct%\nElapsed ${fmtTime(elapsed)}"
            Phase.DONE_SENT -> "Sent ✓ ${p.name}\n${mb(p.total)} in ${fmtTime(elapsed)} (avg ${rate(avg)})"
            Phase.DONE_RECEIVED -> "Received ✓ ${p.name}\n${mb(p.total)} in ${fmtTime(elapsed)} (avg ${rate(avg)})"
            Phase.FAILED -> "Transfer failed after ${fmtTime(elapsed)}"
        }
    }

    private fun mb(b: Long) = String.format(Locale.US, "%.1f MB", b / 1048576.0)
    private fun rate(bps: Double) = String.format(Locale.US, "%.2f MB/s", bps / 1048576.0)
    private fun fmtTime(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    private fun log(m: String) = runOnUiThread {
        lines.addLast(java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date()) + " " + m)
        while (lines.size > 6) lines.removeFirst()
        status.text = lines.joinToString("\n")
    }

    private fun nameOf(uri: Uri): String =
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && i >= 0) c.getString(i) else null
        } ?: "file_${System.currentTimeMillis()}"

    override fun onDestroy() {
        super.onDestroy(); ui.removeCallbacks(ticker); engine.stop(); camExecutor.shutdown()
    }
}
