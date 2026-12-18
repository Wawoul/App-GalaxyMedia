package com.galaxymedia.player

import android.os.SystemClock

/**
 * Multi-screen synchronisation. Screens never talk to each other: each one works out, from the
 * server's clock, where in the loop "everyone" should be right now, and steers itself there. So a
 * TV that reboots or joins late falls into step on its own, and losing the network only lets the
 * screens drift slowly rather than stopping them.
 */
object SyncMath {
    /** Which item should be on screen, how far into it, and which pass of the loop this is. */
    data class Slot(val index: Int, val offsetMs: Long, val cycle: Long)

    /** [loopMs] may be shorter than the items' total (trimmed to match other screens) or longer. */
    fun slotAt(serverNowMs: Long, durations: List<Long>, loopMs: Long): Slot {
        val loop = loopMs.coerceAtLeast(1)
        var t = Math.floorMod(serverNowMs, loop)
        val cycle = Math.floorDiv(serverNowMs, loop)
        for ((i, d) in durations.withIndex()) {
            if (t < d) return Slot(i, t, cycle)
            t -= d
        }
        // Past our last item: hold its end until everyone starts again.
        return Slot(durations.size - 1, durations.last(), cycle)
    }

    const val SEEK_BEYOND_MS = 500L
    private const val IGNORE_BELOW_MS = 40L
    private const val MAX_SPEED_CHANGE = 0.05f

    sealed interface Correction {
        object Seek : Correction
        data class Speed(val rate: Float) : Correction
    }

    /** Shortest way round a loop of [wrapMs]: "just before the end" is close to "just after the start". */
    fun wrap(driftMs: Long, wrapMs: Long): Long = when {
        wrapMs <= 0 -> driftMs
        driftMs > wrapMs / 2 -> driftMs - wrapMs
        driftMs < -wrapMs / 2 -> driftMs + wrapMs
        else -> driftMs
    }

    /**
     * How far ahead to aim the next jump, given how far behind the last one landed. A very large
     * error is not the box being slow (the clock moved, the content changed), so it teaches nothing.
     */
    fun nextLead(leadMs: Long, driftAfterJumpMs: Long): Long =
        if (Math.abs(driftAfterJumpMs) > MAX_LEAD_MS) leadMs
        else (leadMs + driftAfterJumpMs).coerceIn(0L, MAX_LEAD_MS)

    private const val MAX_LEAD_MS = 3_000L

    /**
     * [driftMs] = where we should be minus where we are (positive: we are behind). Small errors are
     * closed by playing very slightly fast or slow, which nobody can see; only a large one jumps.
     * [wrapMs] is the video's length, so "just before the end" and "just after the start" count as
     * close together.
     */
    fun correct(driftMs: Long, wrapMs: Long): Correction {
        val d = wrap(driftMs, wrapMs)
        return when {
            Math.abs(d) > SEEK_BEYOND_MS -> Correction.Seek
            Math.abs(d) < IGNORE_BELOW_MS -> Correction.Speed(1f)
            else -> Correction.Speed(1f + (d / 2000f).coerceIn(-MAX_SPEED_CHANGE, MAX_SPEED_CHANGE))
        }
    }
}

/**
 * Video wall: every screen plays the whole picture, scaled up so that only its own part lands on the
 * panel, the rest falling outside the view and being clipped.
 */
object WallMath {
    /** Scale from the top-left corner, then shift, in pixels of the (screen-sized) view. */
    data class Placement(val scaleX: Float, val scaleY: Float, val shiftX: Float, val shiftY: Float)

    fun place(wall: WallRect, viewW: Float, viewH: Float) = Placement(
        scaleX = (1.0 / wall.w).toFloat(),
        scaleY = (1.0 / wall.h).toFloat(),
        shiftX = (-wall.x / wall.w * viewW).toFloat(),
        shiftY = (-wall.y / wall.h * viewH).toFloat(),
    )
}

/**
 * The server's time, independent of the box's own clock (cheap boxes are often minutes out, and
 * two of them never agree). Measured like NTP: several requests, keep the fastest round trip.
 */
object ServerClock {
    @Volatile private var offsetMs: Long? = null // serverEpoch - elapsedRealtime

    fun now(): Long = offsetMs?.let { it + SystemClock.elapsedRealtime() } ?: System.currentTimeMillis()

    /**
     * [fetch] returns the server's epoch milliseconds. Blocking: call off the main thread.
     * False if the server could not be asked, so the caller tries again soon.
     */
    fun refresh(fetch: () -> Long?): Boolean {
        var best: Long? = null
        var bestRoundTrip = Long.MAX_VALUE
        repeat(5) {
            val sent = SystemClock.elapsedRealtime()
            val server = runCatching(fetch).getOrNull() ?: return@repeat
            val received = SystemClock.elapsedRealtime()
            if (received - sent < bestRoundTrip) {
                bestRoundTrip = received - sent
                best = server + (received - sent) / 2 - received
            }
        }
        if (best != null) offsetMs = best
        return best != null
    }
}
