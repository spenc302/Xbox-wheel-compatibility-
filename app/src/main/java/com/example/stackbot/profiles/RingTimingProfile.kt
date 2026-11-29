package com.example.stackbot.profiles

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import kotlin.math.*

data class TapDecision(val x: Int, val y: Int, val delayMs: Long)

data class RingConfig(
    val cxFrac: Float = 0.5f,
    val cyFrac: Float = 0.4617f,
    val ringRFrac: Float = 0.34f,
    val ringHalfBandFrac: Float = 0.02f,
    val lineRFrac: Float = 0.24f,
    val bins: Int = 720,
    val colorThreshold: Float = 60f,
    val darkLuma: Int = 70,
    val minBlockDeg: Float = 3f,
    val maxBlockDeg: Float = 120f,
    val gapCloseBins: Int = 3,
    val ballMaskRad: Float = 0.10f,
    val latencyMs: Float = 60f,
    val lookaheadMs: Float = 350f,
    val minTapDelayMs: Float = 90f,
    val observationSeconds: Double = 2.0,
    val minTrackSpanSeconds: Double = 0.65,
    val minTrackSamples: Int = 8,
    val trackWindowSeconds: Double = 0.90,
    val cooldownMs: Long = 450L,
    val tapXFrac: Float = 0.5f,
    val tapYFrac: Float = 0.78f
)

/**
 * Ring Timing profile. Ring colours are learned per angular bin; block count is
 * detected dynamically. Pointer velocity is recalculated from recent frames,
 * so changing speed is not treated as constant.
 */
class RingTimingProfile(private val cfg: RingConfig = RingConfig()) {
    private val n = cfg.bins.coerceAtLeast(180)
    private val step = (2.0 * PI / n).toFloat()
    private val twoPi = (2.0 * PI).toFloat()
    private val cosT = FloatArray(n) { cos(it * step) }
    private val sinT = FloatArray(n) { sin(it * step) }
    private val sR = FloatArray(n); private val sG = FloatArray(n); private val sB = FloatArray(n)
    private val bR = FloatArray(n); private val bG = FloatArray(n); private val bB = FloatArray(n)
    private val dark = IntArray(n)
    private val flagged = BooleanArray(n)
    private val masked = BooleanArray(n)
    private var baselineReady = false
    private var skipFrames = 0
    private var t0 = -1L
    private var calibrationStartSec: Double? = null
    private var lastDecisionNanos = 0L
    private var frame = 0
    private val lineTrack = Track(0.65f)
    private val blockTrack = Track(0.65f)

    fun reset() {
        baselineReady = false
        skipFrames = 0
        t0 = -1L
        calibrationStartSec = null
        lastDecisionNanos = 0L
        lineTrack.clear()
        blockTrack.clear()
    }

    fun onFrame(bmp: Bitmap, tNanos: Long): TapDecision? {
        if (bmp.width < 2 || bmp.height < 2) return null
        if (t0 < 0) { t0 = tNanos; lastDecisionNanos = tNanos - 10_000_000_000L }
        val tSec = (tNanos - t0) / 1e9
        frame++
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val cx = w * cfg.cxFrac
        val cy = h * cfg.cyFrac
        val ringR = w * cfg.ringRFrac
        val band = w * cfg.ringHalfBandFrac
        val lineR = w * cfg.lineRFrac

        for (i in 0 until n) {
            var rr = 0f; var gg = 0f; var bb = 0f
            for (k in -1..1) {
                val rad = ringR + k * band
                val p = px(bmp, cx + cosT[i] * rad, cy + sinT[i] * rad)
                rr += Color.red(p); gg += Color.green(p); bb += Color.blue(p)
            }
            sR[i] = rr / 3f; sG[i] = gg / 3f; sB[i] = bb / 3f
            var d = 0
            for (k in -1..1) {
                val rad = lineR * (1f + 0.08f * k)
                val p = px(bmp, cx + cosT[i] * rad, cy + sinT[i] * rad)
                val lum = (299 * Color.red(p) + 587 * Color.green(p) + 114 * Color.blue(p)) / 1000
                if (lum < cfg.darkLuma) d++
            }
            dark[i] = d
        }

        var sx = 0f; var sy = 0f; var wsum = 0
        for (i in 0 until n) if (dark[i] >= 2) {
            sx += cosT[i] * dark[i]; sy += sinT[i] * dark[i]; wsum += dark[i]
        }
        if (wsum < 6) {
            lineTrack.clear()
            blockTrack.clear()
            calibrationStartSec = null
            return null
        }
        var lineAng = atan2(sy, sx)
        if (lineAng < 0) lineAng += twoPi
        if (calibrationStartSec == null) calibrationStartSec = tSec
        lineTrack.push(tSec, lineAng)
        if (!baselineReady) {
            initBaseline()
            baselineReady = true
            skipFrames = 5
        }
        if (skipFrames > 0) { skipFrames--; return null }
        // Never act on the first apparent target. Observe the game, establish a
        // real pointer track, and let the ring/block detector settle first.
        if ((calibrationStartSec?.let { tSec - it } ?: 0.0) < cfg.observationSeconds ||
            !lineTrack.isReady(cfg.minTrackSpanSeconds, cfg.minTrackSamples)) return null

        var count = 0
        for (i in 0 until n) {
            masked[i] = abs(wrapPi(i * step - lineAng)) < cfg.ballMaskRad
            flagged[i] = !masked[i] && dist(i) > cfg.colorThreshold
            if (flagged[i]) count++
        }
        if (count > n * 0.6f) {
            baselineReady = false
            skipFrames = 10
            calibrationStartSec = tSec
            blockTrack.clear()
            return null
        }
        // Slow per-angle adaptation; only unflagged samples update the ring baseline.
        for (i in 0 until n) if (!flagged[i] && !masked[i]) {
            bR[i] += 0.01f * (sR[i] - bR[i])
            bG[i] += 0.01f * (sG[i] - bG[i])
            bB[i] += 0.01f * (sB[i] - bB[i])
        }

        val closed = closeGaps()
        val anchor = closed.indexOfFirst { !it }
        if (anchor < 0) return null
        val minRad = Math.toRadians(cfg.minBlockDeg.toDouble()).toFloat()
        val maxRad = Math.toRadians(cfg.maxBlockDeg.toDouble()).toFloat()
        val centers = ArrayList<Float>()
        var i = 0
        while (i < n) {
            if (closed[(anchor + i) % n]) {
                var len = 0
                while (i + len < n && closed[(anchor + i + len) % n]) len++
                val width = len * step
                if (width in minRad..maxRad) centers.add(((anchor + i + (len - 1) / 2f) * step) % twoPi)
                i += len
            } else i++
        }
        if (centers.isEmpty()) { blockTrack.clear(); return null }

        val wL = lineTrack.slope() ?: return null
        if (abs(wL) < 0.3f) return null
        val dir = if (wL >= 0f) 1f else -1f
        var best = -1
        var bestGap = Float.MAX_VALUE
        for (j in centers.indices) {
            var gap = ((centers[j] - lineAng) * dir) % twoPi
            if (gap < 0) gap += twoPi
            if (gap < bestGap) { bestGap = gap; best = j }
        }
        blockTrack.push(tSec, centers[best])
        if (!blockTrack.isReady(cfg.minTrackSpanSeconds, cfg.minTrackSamples)) return null
        val wB = blockTrack.slope() ?: return null
        val relativeSpeed = abs(wL) - wB * dir
        if (relativeSpeed < 0.3f) return null
        val etaMs = bestGap / relativeSpeed * 1000f
        val delayMs = etaMs - cfg.latencyMs
        if ((tNanos - lastDecisionNanos) / 1_000_000 < cfg.cooldownMs) return null
        // If the prediction is already too close, skip this pass and wait for
        // the next rotation rather than issuing an immediate, late tap.
        if (delayMs < cfg.minTapDelayMs || delayMs > cfg.lookaheadMs) return null
        lastDecisionNanos = tNanos
        if (frame % 30 == 0) Log.d("RingTimingProfile", "pointerSpeed=$wL blockCount=${centers.size} etaMs=$etaMs")
        return TapDecision((w * cfg.tapXFrac).roundToInt(), (h * cfg.tapYFrac).roundToInt(), max(0f, delayMs).toLong())
    }

    private fun px(b: Bitmap, x: Float, y: Float) =
        b.getPixel(x.roundToInt().coerceIn(0, b.width - 1), y.roundToInt().coerceIn(0, b.height - 1))

    private fun dist(i: Int): Float {
        val dr = sR[i] - bR[i]; val dg = sG[i] - bG[i]; val db = sB[i] - bB[i]
        val rm = (sR[i] + bR[i]) / 2f
        return sqrt((2f + rm / 256f) * dr * dr + 4f * dg * dg + (2f + (255f - rm) / 256f) * db * db)
    }

    private fun initBaseline() {
        val half = n / 6
        val tmp = FloatArray(2 * half / 4 + 2)
        val src = arrayOf(sR, sG, sB); val dst = arrayOf(bR, bG, bB)
        for (c in 0..2) for (i in 0 until n) {
            var cnt = 0; var j = -half
            while (j <= half) { tmp[cnt++] = src[c][(i + j + n) % n]; j += 4 }
            java.util.Arrays.sort(tmp, 0, cnt)
            dst[c][i] = tmp[cnt / 2]
        }
    }

    private fun closeGaps(): BooleanArray {
        val k = cfg.gapCloseBins
        val dilated = BooleanArray(n); val result = BooleanArray(n)
        for (i in 0 until n) {
            var any = false
            for (j in -k..k) if (flagged[(i + j + n) % n]) { any = true; break }
            dilated[i] = any
        }
        for (i in 0 until n) {
            var all = true
            for (j in -k..k) if (!dilated[(i + j + n) % n]) { all = false; break }
            result[i] = all
        }
        return result
    }

    private fun wrapPi(x: Float): Float {
        var v = x % twoPi
        if (v > PI) v -= twoPi
        if (v < -PI) v += twoPi
        return v
    }

    private inner class Track(private val jumpLimit: Float) {
        private val times = ArrayList<Double>()
        private val angles = ArrayList<Float>()
        private var lastRaw = 0f
        fun clear() { times.clear(); angles.clear(); lastRaw = 0f }
        fun push(t: Double, raw: Float) {
            if (angles.isEmpty()) { angles.add(raw); times.add(t) }
            else {
                val d = wrapPi(raw - lastRaw)
                if (abs(d) > jumpLimit) { clear(); angles.add(raw); times.add(t) }
                else { angles.add(angles.last() + d); times.add(t) }
            }
            lastRaw = raw
            while (times.size > 1 && t - times.first() > cfg.trackWindowSeconds) { times.removeAt(0); angles.removeAt(0) }
        }
        fun isReady(minSpan: Double, minSamples: Int): Boolean =
            times.size >= minSamples && times.last() - times.first() >= minSpan

        fun slope(): Float? {
            if (times.size < 3) return null
            val tm = times.average(); val am = angles.average()
            var num = 0.0; var den = 0.0
            for (i in times.indices) { num += (times[i] - tm) * (angles[i] - am); den += (times[i] - tm).pow(2) }
            return if (den < 1e-9) null else (num / den).toFloat()
        }
    }
}
