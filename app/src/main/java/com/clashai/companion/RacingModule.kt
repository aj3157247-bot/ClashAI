package com.aiplayer.companion

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Street Racing 3D (com.combineinc.streetracing.driftthreeD), manual control mode (arrow buttons).
 *
 * What the bot sees: the orange chevron walls that the game draws along the edges of the road. It keeps the car
 * away from them and centred between them. On straight stretches it fires nitro. It also:
 *  - recognises the race screen by its HUD (teal "pos/lap" boxes + pink "TIME" box), so it never taps while
 *    a menu, the countdown or an ad is showing;
 *  - taps the newest unlocked level on the level-select screen;
 *  - detects being stuck against a wall and backs out;
 *  - never touches the top-centre area where the ad banner is.
 *
 * Screenshots are limited to about 3 per second by Android, so steering is done by pulse width: the arrow
 * is held for a time that grows with how far the car is from the ideal line.
 */
class RacingModule : GameModule {

    override val id: String = "racing_street3d"
    override val realtime: Boolean = true
    override val idleFallbackMs: Long = 9_000L

    private var smooth = 0f
    private var lastNitroAt = 0L
    private var lastMenuTapAt = 0L
    private var lastLogAt = 0L
    private var lastRaceAt = 0L
    private var prevLuma: IntArray? = null
    private var stillCount = 0
    private var recoverUntil = 0L
    private var recoverSide = 1

    private class Grid(val px: IntArray, val w: Int, val h: Int)

    override fun matches(packageName: String?, frame: Bitmap): Boolean {
        if (packageName != null && packageName.contains(PKG, ignoreCase = true)) return true
        if (packageName != null && packageName.isNotEmpty()) return false
        val g = grid(frame) ?: return false
        return hudVisible(g)
    }

    override fun decide(frame: Bitmap): GameAction {
        val g = grid(frame) ?: return GameAction.Wait
        val now = System.currentTimeMillis()

        if (!hudVisible(g)) {
            prevLuma = null
            stillCount = 0
            smooth = 0f
            return decideMenu(g, now)
        }
        lastRaceAt = now

        // ---- stuck detection: the picture does not change although the race is running
        val luma = lumaSample(g)
        val prev = prevLuma
        prevLuma = luma
        if (prev != null && prev.size == luma.size) {
            var d = 0L
            for (i in luma.indices) d += abs(luma[i] - prev[i])
            val avg = d.toFloat() / luma.size
            if (avg < 1.6f) stillCount++ else stillCount = 0
        }
        if (now < recoverUntil) {
            // Back out: hold the lower button (brake / reverse) and steer away from the wall.
            val arrow = if (recoverSide > 0) RIGHT_ARROW else LEFT_ARROW
            return GameAction.Multi(
                listOf(
                    GameAction.Hold(BRAKE_LEFT[0], BRAKE_LEFT[1], 320L),
                    GameAction.Hold(arrow[0], arrow[1], 320L)
                )
            )
        }
        if (stillCount >= 4) {
            stillCount = 0
            recoverUntil = now + 1400L
            recoverSide = if (smooth >= 0f) -1 else 1
            AdviceLog.info("مسابقه: ماشین گیر کرده؛ دنده‌عقب و فرمان برعکس")
            return GameAction.Wait
        }

        // ---- steering from the orange walls
        val dists = ArrayList<FloatArray>(4)
        var wsum = 0f
        var raw = 0f
        var nearestAhead = 0.5f
        for (row in ROWS) {
            val e = edges(g, row[0])
            val pushRight = max(0f, (COMFORT - e[0]) / COMFORT)
            val pushLeft = max(0f, (COMFORT - e[1]) / COMFORT)
            raw += row[1] * (pushRight - pushLeft)
            wsum += row[1]
            nearestAhead = min(nearestAhead, min(e[0], e[1]))
            dists.add(e)
        }
        raw /= wsum
        // Smooth a little so one noisy frame does not jerk the wheel.
        smooth = smooth * 0.35f + raw * 0.65f
        val err = smooth.coerceIn(-1f, 1f)

        val steerAbs = abs(err)
        var steer: GameAction? = null
        if (steerAbs > DEAD_ZONE) {
            val ms = (90f + 190f * min(1f, steerAbs * 1.4f)).toLong()
            val arrow = if (err > 0f) RIGHT_ARROW else LEFT_ARROW
            steer = GameAction.Hold(arrow[0], arrow[1], ms)
        }

        // ---- nitro on a clear straight
        var nitro: GameAction? = null
        if (steerAbs < 0.12f && nearestAhead > COMFORT && now - lastNitroAt > NITRO_GAP_MS) {
            lastNitroAt = now
            val side = if (err >= 0f) NITRO_LEFT else NITRO_RIGHT
            nitro = GameAction.Tap(side[0], side[1])
        }

        if (now - lastLogAt > 1500L) {
            lastLogAt = now
            AdviceLog.info("مسابقه: خطای فرمان ${"%.2f".format(err)} · نزدیک‌ترین مانع ${"%.2f".format(nearestAhead)}")
        }

        val parts = ArrayList<GameAction>(2)
        if (steer != null) parts.add(steer)
        if (nitro != null) parts.add(nitro)
        return when (parts.size) {
            0 -> GameAction.Wait
            1 -> parts[0]
            else -> GameAction.Multi(parts)
        }
    }

    // ------------------------------------------------------------------ menus

    /** Level-select screen: the unlocked tiles are bright, the locked ones are dark. Tap the newest unlocked one. */
    private fun decideMenu(g: Grid, now: Long): GameAction {
        if (now - lastRaceAt < 6_000L) return GameAction.Wait // the race just ended; let the result screen settle
        if (now - lastMenuTapAt < 2_500L) return GameAction.Wait
        val xs = floatArrayOf(0.012f, 0.264f, 0.519f, 0.774f)
        val ys = floatArrayOf(0.243f, 0.551f)
        val lum = FloatArray(8)
        var dark = 0
        var maxL = 0f
        for (r in 0 until 2) {
            for (c in 0 until 4) {
                val v = meanLuma(g, xs[c], ys[r], xs[c] + 0.2f, ys[r] + 0.2f)
                lum[r * 4 + c] = v
                if (v < 40f) dark++
                if (v > maxL) maxL = v
            }
        }
        if (dark < 5 || maxL < 70f) return GameAction.Wait
        var pick = -1
        for (i in 0 until 8) if (lum[i] >= maxL * 0.6f && lum[i] > 70f) pick = i
        if (pick < 0) return GameAction.Wait
        val cx = xs[pick % 4] + 0.107f
        val cy = ys[pick / 4] + 0.13f
        lastMenuTapAt = now
        AdviceLog.info("منوی مراحل: مرحله‌ی بازشده انتخاب شد")
        return GameAction.Tap(cx, cy)
    }

    // ------------------------------------------------------------------ vision

    private fun grid(frame: Bitmap): Grid? {
        if (frame.isRecycled || frame.width < 64 || frame.height < 64) return null
        val sw = 320
        val sh = max(32, Math.round(sw * frame.height.toFloat() / frame.width))
        val small = try {
            Bitmap.createScaledBitmap(frame, sw, sh, true)
        } catch (e: Throwable) {
            return null
        }
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== frame) small.recycle()
        return Grid(px, sw, sh)
    }

    private fun isOrange(p: Int): Boolean {
        val r = (p shr 16) and 255
        val gg = (p shr 8) and 255
        val b = p and 255
        return r > 190 && gg > 90 && gg < 215 && b < 95 && r - b > 130
    }

    private fun isPink(p: Int): Boolean {
        val r = (p shr 16) and 255
        val gg = (p shr 8) and 255
        val b = p and 255
        return r > 190 && gg < 120 && b > 80 && b < 210 && r - gg > 100
    }

    private fun isTeal(p: Int): Boolean {
        val r = (p shr 16) and 255
        val gg = (p shr 8) and 255
        val b = p and 255
        return r < 140 && gg > 140 && b > 140 && abs(gg - b) < 50
    }

    private fun fraction(g: Grid, x0: Float, y0: Float, x1: Float, y1: Float, test: (Int) -> Boolean): Float {
        val ax = (x0 * g.w).toInt().coerceIn(0, g.w - 1)
        val bx = (x1 * g.w).toInt().coerceIn(ax, g.w - 1)
        val ay = (y0 * g.h).toInt().coerceIn(0, g.h - 1)
        val by = (y1 * g.h).toInt().coerceIn(ay, g.h - 1)
        var hit = 0
        var all = 0
        for (y in ay..by) for (x in ax..bx) {
            all++
            if (test(g.px[y * g.w + x])) hit++
        }
        return if (all == 0) 0f else hit.toFloat() / all
    }

    /** The race HUD: teal "pos / lap" boxes at the top left and the pink "TIME" box at the top right. */
    private fun hudVisible(g: Grid): Boolean {
        val pinkBox = fraction(g, 0.858f, 0.056f, 0.906f, 0.120f) { isPink(it) }
        if (pinkBox < 0.30f) return false
        val tealBox = fraction(g, 0.064f, 0.032f, 0.106f, 0.097f) { isTeal(it) }
        return tealBox >= 0.25f
    }

    /**
     * Free space to the left and right of the car's centre column on one image row (0..1 of the screen width,
     * capped at 0.5 when no orange wall is seen).
     */
    private fun edges(g: Grid, yFrac: Float): FloatArray {
        val y = (yFrac * g.h).toInt().coerceIn(0, g.h - 1)
        val c = g.w / 2
        var xl = -1
        var x = c
        while (x >= 0) {
            if (isOrange(g.px[y * g.w + x])) {
                xl = x
                break
            }
            x--
        }
        var xr = -1
        x = c
        while (x < g.w) {
            if (isOrange(g.px[y * g.w + x])) {
                xr = x
                break
            }
            x++
        }
        val dl = if (xl >= 0) (c - xl).toFloat() / g.w else 0.5f
        val dr = if (xr >= 0) (xr - c).toFloat() / g.w else 0.5f
        return floatArrayOf(dl, dr)
    }

    private fun meanLuma(g: Grid, x0: Float, y0: Float, x1: Float, y1: Float): Float {
        val ax = (x0 * g.w).toInt().coerceIn(0, g.w - 1)
        val bx = (x1 * g.w).toInt().coerceIn(ax, g.w - 1)
        val ay = (y0 * g.h).toInt().coerceIn(0, g.h - 1)
        val by = (y1 * g.h).toInt().coerceIn(ay, g.h - 1)
        var sum = 0L
        var n = 0
        for (y in ay..by) for (x in ax..bx) {
            val p = g.px[y * g.w + x]
            sum += (((p shr 16) and 255) * 30 + ((p shr 8) and 255) * 59 + (p and 255) * 11) / 100
            n++
        }
        return if (n == 0) 0f else sum.toFloat() / n
    }

    /** A coarse 20x10 brightness map of the road area, used to see whether the picture is moving. */
    private fun lumaSample(g: Grid): IntArray {
        val out = IntArray(200)
        var i = 0
        for (gy in 0 until 10) {
            for (gx in 0 until 20) {
                val x = ((0.1f + 0.8f * gx / 20f) * g.w).toInt().coerceIn(0, g.w - 1)
                val y = ((0.30f + 0.5f * gy / 10f) * g.h).toInt().coerceIn(0, g.h - 1)
                val p = g.px[y * g.w + x]
                out[i++] = (((p shr 16) and 255) * 30 + ((p shr 8) and 255) * 59 + (p and 255) * 11) / 100
            }
        }
        return out
    }

    companion object {
        private const val PKG = "com.combineinc.streetracing"

        /** Free space (as a share of screen width) the car likes to keep to an orange wall. */
        private const val COMFORT = 0.22f
        private const val DEAD_ZONE = 0.10f
        private const val NITRO_GAP_MS = 1800L

        /** Image rows to look at (share of height) and their weight: near rows matter most. */
        private val ROWS = arrayOf(
            floatArrayOf(0.55f, 1.0f),
            floatArrayOf(0.62f, 1.5f),
            floatArrayOf(0.70f, 2.0f),
            floatArrayOf(0.78f, 2.0f)
        )

        // Button positions (share of the screen), measured on a 2408x1080 landscape screenshot.
        private val LEFT_ARROW = floatArrayOf(0.112f, 0.583f)
        private val RIGHT_ARROW = floatArrayOf(0.887f, 0.583f)
        private val NITRO_LEFT = floatArrayOf(0.224f, 0.727f)
        private val NITRO_RIGHT = floatArrayOf(0.775f, 0.727f)
        private val BRAKE_LEFT = floatArrayOf(0.093f, 0.875f)
    }
}
