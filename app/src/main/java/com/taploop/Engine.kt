package com.taploop

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import kotlin.math.abs

/** Runs a profile's steps in a loop on its own thread until interrupted. */
class Engine(private val svc: AutoService, private val p: Profile) : Thread("taploop-engine") {
    private val steps = p.steps.toList()
    private var cycle = 0
    private var ok = 0
    private var fail = 0
    private var skip = 0
    private var lastShot = 0L

    override fun run() {
        try {
            while (steps.isNotEmpty()) {
                cycle++
                for ((i, s) in steps.withIndex()) {
                    status(i, s)
                    runStep(i, s)
                }
                status(-1, null)
                sleep(p.loopDelayMs.coerceAtLeast(50).toLong())
            }
        } catch (_: InterruptedException) {
        } finally {
            svc.onEngineDone(this)
        }
    }

    private fun status(i: Int, s: Step?, extra: String = "") {
        val where = if (s == null) "pause" else "${i + 1}/${steps.size} ${s.name}$extra"
        svc.setStatus("#$cycle $where\n✓$ok ✗$fail ↷$skip")
    }

    private fun runStep(i: Int, s: Step) {
        var before: Int? = null
        if (s.cond != Step.ALWAYS) {
            val deadline = if (s.timeoutS > 0) SystemClock.uptimeMillis() + s.timeoutS * 1000L else Long.MAX_VALUE
            while (true) {
                val c = pixel(s.cx, s.cy)
                if (c != null && match(c, s.color, s.tol) == (s.cond == Step.MATCH)) {
                    before = c
                    break
                }
                if (s.onFail == Step.SKIP || SystemClock.uptimeMillis() > deadline) {
                    skip++
                    return
                }
                status(i, s, " ⏳")
                sleep(p.pollMs.coerceAtLeast(300).toLong())
            }
            status(i, s)
        }
        if (s.type == Step.WAIT) {
            sleep(s.delayMs.toLong().coerceAtLeast(0))
            return
        }
        var attempt = 0
        while (true) {
            if (s.verify && before == null) before = pixel(s.cx, s.cy)
            for (k in 0 until s.repeat.coerceAtLeast(1)) {
                if (k > 0) sleep(120)
                if (s.type == Step.SWIPE) svc.gesture(s.x, s.y, s.x2, s.y2, s.holdMs.coerceAtLeast(100))
                else svc.gesture(s.x, s.y, s.x, s.y, s.holdMs)
            }
            if (!s.verify) {
                sleep(s.delayMs.toLong().coerceAtLeast(0))
                ok++
                return
            }
            sleep(s.delayMs.toLong().coerceAtLeast(300))
            val after = pixel(s.cx, s.cy)
            // The check pixel changing means the game reacted to the action.
            if (before == null || after == null || !match(after, before, s.tol)) {
                ok++
                return
            }
            if (++attempt > s.retries) {
                fail++
                return
            }
            status(i, s, " retry $attempt")
        }
    }

    /** Colour at a screen point, or null if the screen could not be read. */
    private fun pixel(x: Int, y: Int): Int? {
        repeat(4) {
            // The system rate-limits accessibility screenshots.
            val wait = 400 - (SystemClock.uptimeMillis() - lastShot)
            if (wait > 0) sleep(wait)
            val bmp = svc.screenshotBlocking()
            lastShot = SystemClock.uptimeMillis()
            if (bmp != null) {
                val c = avg(bmp, x, y)
                bmp.recycle()
                return c
            }
            sleep(600)
        }
        return null
    }

    companion object {
        /** Mean colour of the 3x3 block around a point, so one noisy pixel doesn't matter. */
        fun avg(b: Bitmap, x: Int, y: Int): Int {
            var r = 0
            var g = 0
            var bl = 0
            var n = 0
            for (dx in -1..1) for (dy in -1..1) {
                val px = (x + dx).coerceIn(0, b.width - 1)
                val py = (y + dy).coerceIn(0, b.height - 1)
                val c = b.getPixel(px, py)
                r += Color.red(c); g += Color.green(c); bl += Color.blue(c); n++
            }
            return Color.rgb(r / n, g / n, bl / n)
        }

        fun match(a: Int, b: Int, tol: Int) =
            abs(Color.red(a) - Color.red(b)) <= tol &&
                abs(Color.green(a) - Color.green(b)) <= tol &&
                abs(Color.blue(a) - Color.blue(b)) <= tol
    }
}
