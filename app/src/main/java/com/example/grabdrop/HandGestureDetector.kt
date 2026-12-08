package com.example.grabdrop

import android.content.Context
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import kotlin.math.hypot

enum class Gesture { GRAB, DROP }

/** Detects open-palm -> fist (GRAB) and fist -> open-palm (DROP), fully on-device. */
class HandGestureDetector(
    context: Context,
    private val onGesture: (Gesture) -> Unit,
    private val onHandState: (String) -> Unit
) {
    private enum class S { UNKNOWN, OPEN, CLOSED }

    private var stable = S.UNKNOWN
    private var candidate = S.UNKNOWN
    private var streak = 0
    private var lost = 0

    private val landmarker: HandLandmarker = HandLandmarker.createFromOptions(
        context,
        HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setResultListener { r: HandLandmarkerResult, _: MPImage -> onResult(r) }
            .build()
    )

    @Volatile var paused = false
    private var lastTs = 0L

    fun analyze(image: ImageProxy) {
        val now = SystemClock.uptimeMillis()
        if (paused || now - lastTs < 66) { image.close(); return }   // ~15 fps, off during transfers
        lastTs = now
        try {
            val mp = BitmapImageBuilder(image.toBitmap()).build()
            val opts = ImageProcessingOptions.builder()
                .setRotationDegrees(image.imageInfo.rotationDegrees).build()
            landmarker.detectAsync(mp, opts, SystemClock.uptimeMillis())
        } finally {
            image.close()
        }
    }

    private fun onResult(result: HandLandmarkerResult) {
        if (result.landmarks().isEmpty()) {
            if (++lost > 20) { stable = S.UNKNOWN; candidate = S.UNKNOWN; streak = 0; onHandState("no hand") }
            return
        }
        lost = 0
        val lm = result.landmarks()[0]
        fun d(a: Int, b: Int) = hypot(lm[a].x() - lm[b].x(), lm[a].y() - lm[b].y())
        // finger extended if tip is farther from wrist than its PIP joint
        val extended = listOf(8 to 6, 12 to 10, 16 to 14, 20 to 18)
            .count { d(it.first, 0) > d(it.second, 0) * 1.05f }
        val cls = when {
            extended >= 4 -> S.OPEN
            extended <= 1 -> S.CLOSED
            else -> return
        }
        if (cls == candidate) streak++ else { candidate = cls; streak = 1 }
        if (streak >= 3 && cls != stable) {
            val prev = stable
            stable = cls
            onHandState(cls.name.lowercase())
            if (prev == S.OPEN && cls == S.CLOSED) onGesture(Gesture.GRAB)
            if (prev == S.CLOSED && cls == S.OPEN) onGesture(Gesture.DROP)
        }
    }
}
