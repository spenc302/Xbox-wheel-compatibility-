package com.example.stackbot

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.abs
import com.example.stackbot.profiles.RingTimingProfile

class BotService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private lateinit var handler: Handler

    // frame geometry (scaled-down capture)
    private var w = 0
    private var h = 0
    private var fullW = 0
    private var fullH = 0

    // settings
    private var lead = 0.12
    private var targetX = 0.0

    // Stack detector state
    private var previousGray: IntArray? = null
    private var lastCx = Double.NaN
    private var lastT = 0.0
    private var lastVy = Double.NaN
    private var velocityX = 0.0
    private var cooldownUntil = 0.0
    private val ringProfile = RingTimingProfile()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        fullW = dm.widthPixels; fullH = dm.heightPixels
        w = 360
        h = (fullH * (w.toFloat() / fullW)).toInt()

        val p = getSharedPreferences("bot", MODE_PRIVATE)
        lead = p.getInt("lead", 120).coerceIn(0, 400) / 1000.0
        targetX = p.getInt("target", 50).coerceIn(5, 95) / 100.0 * w
        previousGray = null
        lastCx = Double.NaN
        lastT = 0.0
        lastVy = Double.NaN
        velocityX = 0.0
        cooldownUntil = 0.0
        ringProfile.reset()

        thread = HandlerThread("stackbot").also { it.start() }
        handler = Handler(thread!!.looper)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)

        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display = projection!!.createVirtualDisplay(
            "stackbot", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler
        )
        reader!!.setOnImageAvailableListener({ onFrame(it) }, handler)
        return START_NOT_STICKY
    }

    private fun onFrame(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            val tNanos = System.nanoTime()
            if (getSharedPreferences("bot", MODE_PRIVATE).getString("profile", "stack") == "ring") {
                processRingFrame(img, tNanos)
                return
            }
            processStackFrame(img, tNanos)
        } finally {
            img.close()
        }
    }

    /**
     * Finds the horizontally moving block from localized frame-to-frame motion.
     * The strongest coherent motion band is used instead of averaging every
     * changed pixel in a large rectangle (which included the tower and effects).
     */
    private fun processStackFrame(img: android.media.Image, tNanos: Long) {
        val t = tNanos / 1e9
        val plane = img.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val current = IntArray(w * h)
        val old = previousGray
        val yMin = (h * 0.38).toInt()
        val yMax = (h * 0.84).toInt()
        val rowMotion = IntArray(h)

        for (y in yMin until yMax) {
            var count = 0
            val rowOffset = y * rowStride
            val dstOffset = y * w
            for (x in 0 until w) {
                val offset = rowOffset + x * pixelStride
                val red = buffer.get(offset).toInt() and 0xff
                val green = buffer.get(offset + 1).toInt() and 0xff
                val blue = buffer.get(offset + 2).toInt() and 0xff
                val gray = (red * 77 + green * 150 + blue * 29) shr 8
                current[dstOffset + x] = gray
                if (old != null && abs(gray - old[dstOffset + x]) >= 24) count++
            }
            rowMotion[y] = count
        }

        // Save the complete sampled frame; rows outside the play area are ignored
        // by the detector but retained so the next frame has a consistent baseline.
        if (old == null) {
            previousGray = current
            return
        }
        previousGray = current
        if (t < cooldownUntil) {
            lastCx = Double.NaN
            return
        }

        // Score short vertical windows. A moving rectangular block produces
        // sustained horizontal motion over several adjacent rows.
        var bestY = -1
        var bestScore = 0
        for (y in (yMin + 4) until (yMax - 4)) {
            var score = 0
            for (dy in -4..4) score += rowMotion[y + dy]
            if (score > bestScore) {
                bestScore = score
                bestY = y
            }
        }
        if (bestY < 0 || bestScore < 45) {
            lastCx = Double.NaN
            return
        }

        val xMotion = IntArray(w)
        for (y in (bestY - 7).coerceAtLeast(yMin)..(bestY + 7).coerceAtMost(yMax - 1)) {
            val offset = y * w
            for (x in 0 until w) {
                if (abs(current[offset + x] - old[offset + x]) >= 24) xMotion[x]++
            }
        }

        // Remove isolated sparkle/noise pixels and calculate a weighted centre
        // from columns that changed across multiple rows.
        var totalWeight = 0
        var weightedX = 0L
        var minX = w
        var maxX = -1
        for (x in 0 until w) {
            val weight = (xMotion[x] - 1).coerceAtLeast(0)
            if (weight > 0) {
                totalWeight += weight
                weightedX += x.toLong() * weight
                minX = minOf(minX, x)
                maxX = maxOf(maxX, x)
            }
        }
        if (totalWeight < 12 || maxX - minX < 12 || maxX - minX > w * 0.72) {
            lastCx = Double.NaN
            return
        }

        val cx = weightedX.toDouble() / totalWeight
        if (!lastCx.isNaN()) {
            val dt = t - lastT
            if (dt in 0.015..0.25) {
                val rawVelocity = (cx - lastCx) / dt
                if (abs(rawVelocity) in 18.0..1800.0) {
                    velocityX = if (velocityX == 0.0 || velocityX * rawVelocity < 0) {
                        rawVelocity
                    } else {
                        velocityX * 0.65 + rawVelocity * 0.35
                    }
                    val eta = (targetX - cx) / velocityX
                    // Only schedule a tap when the tracked block is approaching
                    // the target; ignore detections behind it or implausibly far away.
                    if (eta in 0.025..0.42) {
                        val delayMs = ((eta - lead).coerceAtLeast(0.0) * 1000).toLong()
                        cooldownUntil = t + eta + 0.55
                        handler.postDelayed({
                            TapService.instance?.tap(fullW / 2f, fullH * 0.8f)
                        }, delayMs)
                        lastCx = Double.NaN
                        velocityX = 0.0
                        return
                    }
                }
            }
        }

        lastCx = cx
        lastT = t
        lastVy = bestY.toDouble()
    }

    private fun processRingFrame(img: android.media.Image, tNanos: Long) {
        val plane = img.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val offset = y * rowStride + x * pixelStride
                val r = buffer.get(offset).toInt() and 0xff
                val g = buffer.get(offset + 1).toInt() and 0xff
                val b = buffer.get(offset + 2).toInt() and 0xff
                val a = if (pixelStride >= 4) buffer.get(offset + 3).toInt() and 0xff else 255
                pixels[y * w + x] = Color.argb(a, r, g, b)
            }
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        try {
            val decision = ringProfile.onFrame(bitmap, tNanos) ?: return
            val tapX = decision.x.toFloat() * fullW / w
            val tapY = decision.y.toFloat() * fullH / h
            handler.postDelayed({
                TapService.instance?.tap(tapX, tapY)
            }, decision.delayMs)
        } finally {
            bitmap.recycle()
        }
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bot", "Stack Bot", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "bot")
            .setContentTitle("Stack Bot is running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    override fun onDestroy() {
        display?.release()
        reader?.close()
        projection?.stop()
        thread?.quitSafely()
        super.onDestroy()
    }
}
