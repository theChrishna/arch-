package com.instanthotspot.app

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Isolated 3- and 4-finger radial spread/pinch detector for the remote trackpad.
 *
 * Design guarantees:
 * - Off by default (explicit preference toggle).
 * - Matches pointers by PointerId across frames so a 4th finger landing or lifting
 *   never teleports the centroid or radius.
 * - Strongly distinguishes parallel 3/4-finger swipes (slow or fast) from radial
 *   spread/pinch via both radial dominance and an early swipe veto.
 * - Fires at most once per touch sequence; caller latches multiFired so no click,
 *   cursor move, or swipe can follow.
 */
class MultiPinchGestureDetector(
    private val spreadThresholdPx: Float,
    private val swipeVetoPx: Float,
    private val radialDominanceRatio: Float = 1.4f,
    private val swipeVetoRatio: Float = 1.6f,
) {
    private var prevPositions: Map<PointerId, Offset> = emptyMap()
    private var radialAccumPx: Float = 0f
    private var transXAccumPx: Float = 0f
    private var transYAccumPx: Float = 0f
    private var swipeVetoed: Boolean = false
    private var fired: Boolean = false

    fun reset() {
        prevPositions = emptyMap()
        radialAccumPx = 0f
        transXAccumPx = 0f
        transYAccumPx = 0f
        swipeVetoed = false
        fired = false
    }

    /**
     * Feeds one multi-touch frame containing 3+ active pointers.
     *
     * @return [RemoteInputClient.MULTI_GESTURE_SPREAD], [RemoteInputClient.MULTI_GESTURE_PINCH],
     *         or `null` when no gesture fired on this frame.
     */
    fun onMultiPointerFrame(currPositions: Map<PointerId, Offset>): Int? {
        if (fired || currPositions.size < 3) {
            prevPositions = currPositions
            return null
        }

        if (prevPositions.size != currPositions.size) {
            // Finger count changed (e.g. 3 -> 4 or 4 -> 3); re-baseline without accumulating jump.
            prevPositions = currPositions
            return null
        }

        // Compute matched centroid and mean radial distance from centroid.
        val ids = currPositions.keys.filter { prevPositions.containsKey(it) }
        if (ids.size < 3) {
            prevPositions = currPositions
            return null
        }

        var prevCx = 0f
        var prevCy = 0f
        var currCx = 0f
        var currCy = 0f
        for (id in ids) {
            val p = prevPositions[id]!!
            val c = currPositions[id]!!
            prevCx += p.x
            prevCy += p.y
            currCx += c.x
            currCy += c.y
        }
        val n = ids.size.toFloat()
        prevCx /= n
        prevCy /= n
        currCx /= n
        currCy /= n

        var prevMeanR = 0f
        var currMeanR = 0f
        for (id in ids) {
            val p = prevPositions[id]!!
            val c = currPositions[id]!!
            prevMeanR += hypot(p.x - prevCx, p.y - prevCy)
            currMeanR += hypot(c.x - currCx, c.y - currCy)
        }
        prevMeanR /= n
        currMeanR /= n

        val deltaR = currMeanR - prevMeanR
        radialAccumPx += deltaR
        transXAccumPx += (currCx - prevCx)
        transYAccumPx += (currCy - prevCy)
        prevPositions = currPositions

        if (swipeVetoed) return null

        val absRadial = abs(radialAccumPx)
        val transDist = hypot(transXAccumPx, transYAccumPx)

        // Once the group clearly moves in parallel (slow OR fast swipe), veto pinch/spread
        // for the rest of this touch sequence so slight finger fanning never triggers it.
        if (transDist >= swipeVetoPx && transDist > absRadial * swipeVetoRatio) {
            swipeVetoed = true
            return null
        }

        // Fire once when radial expansion/contraction is deliberate AND clearly dominates translation.
        if (absRadial >= spreadThresholdPx && absRadial >= transDist * radialDominanceRatio) {
            fired = true
            return if (radialAccumPx > 0f) {
                RemoteInputClient.MULTI_GESTURE_SPREAD
            } else {
                RemoteInputClient.MULTI_GESTURE_PINCH
            }
        }
        return null
    }

    companion object {
        private const val PREFS_NAME = "ih_remote_input"
        private const val KEY_ENABLED = "multi_pinch_gestures_enabled_v1"

        fun loadEnabled(context: Context): Boolean {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)
        }

        fun saveEnabled(context: Context, enabled: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .apply()
        }
    }
}
