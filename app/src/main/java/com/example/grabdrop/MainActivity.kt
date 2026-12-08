package com.example.grabdrop

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Size
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var hand: TextView
    private val lines = ArrayDeque<String>()
    private lateinit var preview: PreviewView
    private lateinit var engine: ShareEngine
    private lateinit var detector: HandGestureDetector
    private val camExecutor = Executors.newSingleThreadExecutor()

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) engine.arm(uri, nameOf(uri))
    }
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) start() else log("permissions denied")
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        status = TextView(this).apply { textSize = 14f; setPadding(24, 24, 24, 24) }
        hand = TextView(this).apply { textSize = 16f; text = "hand: -"; setPadding(24, 8, 24, 8) }
        preview = PreviewView(this)
        val pick = Button(this).apply { text = "Pick file to send (arm)"; setOnClickListener { picker.launch(arrayOf("*/*")) } }
        val recv = Button(this).apply { text = "Receive mode"; setOnClickListener { engine.startReceiving() } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(hand, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(pick); addView(recv)
        })
        engine = ShareEngine(this, ::log) { runOnUiThread { engine.startReceiving() } }
        val needed = mutableListOf(Manifest.permission.CAMERA)
        needed += listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) needed += listOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.NEARBY_WIFI_DEVICES
        perms.launch(needed.toTypedArray())
    }

    private fun start() {
        detector = try {
            HandGestureDetector(this, { g -> log("gesture: $g"); engine.onGesture(g) }, { st -> runOnUiThread { hand.text = "hand: $st" } })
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
                .build().also { it.setAnalyzer(camExecutor) { img -> detector.analyze(img) } }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, p, a)
        }, ContextCompat.getMainExecutor(this))
        engine.startReceiving()
    }

    private fun log(m: String) = runOnUiThread {
        lines.addLast(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + m)
        while (lines.size > 8) lines.removeFirst()
        status.text = lines.joinToString("\n")
    }

    private fun nameOf(uri: Uri): String =
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && i >= 0) c.getString(i) else null
        } ?: "file_${System.currentTimeMillis()}"

    override fun onDestroy() { super.onDestroy(); engine.stop(); camExecutor.shutdown() }
}
