package com.voiceboard

import android.view.MotionEvent
import kotlin.math.sqrt

/**
 * Single entry point for every raw pointer stream the keyboard receives.
 *
 * Besides recording traces for the future, it detects a gesture-typing swipe: the touch must start
 * on a single-letter key, travel past the system touch slop, and reach at least one different letter
 * key. The latter keeps a tiny jitter inside one key from producing a word. A swipe keeps the
 * geometry snapshot it started on, so changing the layout with another finger cannot corrupt it.
 *
 * A swipe may also start just outside the letters: on the space bar or another key of the bottom
 * row, on Shift or Backspace beside the last letter row, or on the number row above. Such a touch
 * is only an edge candidate. It becomes a swipe once it has travelled past the touch slop and
 * entered a letter key, unless the host has claimed the pointer first (space-bar cursor, long
 * press) with [abortGesture]. Its start is re-anchored on the letters: see [SwipeGesture.fromEdge].
 *
 * The space-bar cursor gesture reads [totalDx] from the same traces; ordinary multi-touch taps are
 * untouched because each pointer has its own state.
 */
class InputRouter {

    interface SwipeSink {
        /**
         * @param gesture completed trace with per-point timestamps.
         * @param startKey the letter key where the touch began.
         * @param layout geometry snapshot captured on touch-down.
         * @return true when the swipe was consumed and tap handling must be skipped.
         */
        fun onSwipeCompleted(
            gesture: SwipeGesture,
            startKey: KeyboardCanvasView.Key,
            layout: SwipeLayout
        ): Boolean
    }

    var swipeSink: SwipeSink? = null

    private class Trace(val startX: Float, val startY: Float) {
        val points = ArrayList<Float>(64)
        val times = ArrayList<Long>(32)
        var lastX = startX
        var lastY = startY
        var totalDx = 0f
        var totalDy = 0f
        var travel = 0f

        var startKey: KeyboardCanvasView.Key? = null
        var layout: SwipeLayout? = null
        var startLetter: Char = '\u0000'
        var visitedOtherLetter = false
        var swipe = false
        var eligible = false

        /** Went down on a non-letter key of the keyboard; may still become a swipe. */
        var edgeCandidate = false
        var edgeLayout: SwipeLayout? = null

        /** Index of the first point inside a letter key, for an edge swipe. */
        var entryPoint = -1

        /** The host took this pointer over (cursor drag, long press): never a swipe. */
        var blocked = false

        /** Adds a point unless it is practically identical to the previous one. */
        fun addPoint(x: Float, y: Float, time: Long) {
            if (points.isNotEmpty()) {
                val dx = x - lastX
                val dy = y - lastY
                val distance = sqrt(dx * dx + dy * dy)
                if (distance < 1f) return
                totalDx += dx
                totalDy += dy
                travel += distance
            }
            points.add(x)
            points.add(y)
            times.add(time)
            lastX = x
            lastY = y
        }
    }

    private val traces = HashMap<Int, Trace>()

    /**
     * @param keyAt the view's own hit resolver. It also maps a near-miss in the small gap between
     *   keys (and a point just outside the top/bottom row) to the nearest key, exactly like tap
     *   handling. Without it a swipe that started one or two dp off the key was typed as a single
     *   letter but never became eligible for gesture decoding.
     * @return true when this event was the end of a swipe consumed by [swipeSink].
     */
    fun route(
        event: MotionEvent,
        keys: List<KeyboardCanvasView.Hit>,
        layout: SwipeLayout?,
        touchSlop: Float,
        keyAt: ((Float, Float) -> KeyboardCanvasView.Key?)? = null
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                val id = event.getPointerId(index)
                val x = event.getX(index)
                val y = event.getY(index)
                traces[id] = Trace(x, y).apply {
                    addPoint(x, y, event.eventTime)
                    if (layout != null) {
                        val key = keyAt?.invoke(x, y) ?: hitAt(keys, x, y)?.key
                        if (isLetterKey(key)) {
                            startKey = key
                            this.layout = layout
                            startLetter = key!!.label[0].lowercaseChar()
                            eligible = true
                        } else if (key != null && keys.any { it.key === key }) {
                            // A keyboard key next to the letters, not the toolbar or the strip.
                            edgeCandidate = true
                            edgeLayout = layout
                        }
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                for (index in 0 until event.pointerCount) {
                    val id = event.getPointerId(index)
                    val trace = traces[id] ?: continue

                    // MotionEvent batches several samples between frames. Historical points are
                    // much denser than the frame-rate stream and are essential for velocity and
                    // dwell estimates on a quick swipe.
                    for (history in 0 until event.historySize) {
                        val hx = event.getHistoricalX(index, history)
                        val hy = event.getHistoricalY(index, history)
                        trace.addPoint(hx, hy, event.getHistoricalEventTime(history))
                        updateSwipeState(trace, keys, touchSlop, hx, hy)
                    }

                    val x = event.getX(index)
                    val y = event.getY(index)
                    trace.addPoint(x, y, event.eventTime)
                    updateSwipeState(trace, keys, touchSlop, x, y)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val index = event.actionIndex
                val id = event.getPointerId(index)
                val trace = traces.remove(id) ?: return false
                val x = event.getX(index)
                val y = event.getY(index)
                trace.addPoint(x, y, event.eventTime)
                updateSwipeState(trace, keys, touchSlop, x, y)
                val startKey = trace.startKey
                val startLayout = trace.layout
                if (trace.swipe && trace.visitedOtherLetter &&
                    startKey != null && startLayout != null
                ) {
                    val gesture = if (trace.entryPoint >= 0) {
                        edgeGesture(trace, startLayout)
                    } else {
                        SwipeGesture(trace.points.toFloatArray(), trace.times.toLongArray())
                    }
                    return swipeSink?.onSwipeCompleted(gesture, startKey, startLayout) ?: false
                }
            }

            MotionEvent.ACTION_CANCEL -> traces.clear()
        }
        return false
    }

    private fun updateSwipeState(
        trace: Trace,
        keys: List<KeyboardCanvasView.Hit>,
        touchSlop: Float,
        x: Float,
        y: Float
    ) {
        if (!trace.eligible) {
            promoteEdge(trace, keys, touchSlop, x, y)
            return
        }
        if (!trace.visitedOtherLetter) {
            val key = hitAt(keys, x, y)?.key
            if (isLetterKey(key) && key!!.label[0].lowercaseChar() != trace.startLetter) {
                trace.visitedOtherLetter = true
            }
        }
        if (!trace.swipe && trace.travel > touchSlop.coerceAtLeast(1f)) {
            trace.swipe = true
        }
    }

    /**
     * An edge touch becomes a swipe at the first letter key it enters after the touch slop. That
     * letter is the anchor: it must differ from a later letter, exactly like a letter start.
     */
    private fun promoteEdge(
        trace: Trace,
        keys: List<KeyboardCanvasView.Hit>,
        touchSlop: Float,
        x: Float,
        y: Float
    ) {
        if (!trace.edgeCandidate || trace.blocked) return
        if (trace.travel <= touchSlop.coerceAtLeast(1f)) return
        val key = hitAt(keys, x, y)?.key
        if (!isLetterKey(key)) return
        trace.eligible = true
        trace.swipe = true
        trace.startKey = key
        trace.layout = trace.edgeLayout
        trace.startLetter = key!!.label[0].lowercaseChar()
        trace.entryPoint = (trace.points.size / 2 - 1).coerceAtLeast(0)
    }

    /**
     * Maps the part of an edge swipe before it entered the letters onto the letter area. From below
     * or above, the finger was aiming at the nearest letter row, so those points slide along that
     * row (keeping their x). From the side (Shift, Backspace), the first letter entered is the start
     * and the earlier points are dropped.
     */
    private fun edgeGesture(trace: Trace, layout: SwipeLayout): SwipeGesture {
        var top = Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (center in layout.letters.values) {
            if (center.y < top) top = center.y
            if (center.y > bottom) bottom = center.y
        }
        val half = layout.keyHeight / 2f
        val count = trace.points.size / 2
        val entry = trace.entryPoint.coerceIn(0, count - 1)
        val fromBelow = trace.startY > bottom + half
        val fromAbove = trace.startY < top - half
        if (!fromBelow && !fromAbove) {
            val path = FloatArray((count - entry) * 2)
            for (index in entry until count) {
                path[(index - entry) * 2] = trace.points[index * 2]
                path[(index - entry) * 2 + 1] = trace.points[index * 2 + 1]
            }
            val times = LongArray(count - entry) { trace.times[entry + it] }
            return SwipeGesture(path, times, fromEdge = true)
        }
        val path = trace.points.toFloatArray()
        for (index in 0 until entry) {
            val y = path[index * 2 + 1]
            path[index * 2 + 1] = if (fromBelow) minOf(y, bottom) else maxOf(y, top)
        }
        return SwipeGesture(path, trace.times.toLongArray(), fromEdge = true)
    }

    /** True for a pointer that started outside the letters and became a swipe. */
    fun isEdgeSwipe(pointerId: Int): Boolean = traces[pointerId]?.let { it.swipe && it.entryPoint >= 0 } == true

    fun isSwipeActive(pointerId: Int): Boolean = traces[pointerId]?.swipe == true

    fun startX(pointerId: Int): Float = traces[pointerId]?.startX ?: 0f

    fun startY(pointerId: Int): Float = traces[pointerId]?.startY ?: 0f

    fun totalDx(pointerId: Int): Float = traces[pointerId]?.totalDx ?: 0f

    fun totalDy(pointerId: Int): Float = traces[pointerId]?.totalDy ?: 0f

    /** Stops a swipe that turned into a long press, without disturbing the pointer's tap state. */
    fun abortGesture(pointerId: Int) {
        traces[pointerId]?.let {
            it.eligible = false
            it.swipe = false
            it.blocked = true
        }
    }

    fun reset() = traces.clear()

    private fun hitAt(keys: List<KeyboardCanvasView.Hit>, x: Float, y: Float): KeyboardCanvasView.Hit? {
        for (index in keys.indices) {
            val hit = keys[index]
            if (hit.rect.contains(x, y)) return hit
        }
        return null
    }

    private fun isLetterKey(key: KeyboardCanvasView.Key?): Boolean =
        key != null &&
            key.action == KeyboardCanvasView.Action.LETTER &&
            key.label.length == 1 &&
            key.label[0].isLetter()
}
