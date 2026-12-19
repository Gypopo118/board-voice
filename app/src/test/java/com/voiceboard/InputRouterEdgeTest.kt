package com.voiceboard

import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Swipes that start outside the letters: on the space bar, Shift or the number row. The router is
 * driven with synthetic touch streams on a fixed ЙЦУКЕН grid, then the real decoder reads the result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InputRouterEdgeTest {
    private val layout: SwipeLayout = run {
        val rows = listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбю")
        val centers = LinkedHashMap<Char, PointF>()
        for ((row, letters) in rows.withIndex()) {
            val shift = if (row == 2) 150f else 0f
            for ((column, letter) in letters.withIndex()) {
                centers[letter] = PointF(50f + shift + column * 100f, 70f + row * 140f)
            }
        }
        SwipeLayout(centers, 100f, 140f, true)
    }
    private val hits: List<KeyboardCanvasView.Hit> = run {
        val list = ArrayList<KeyboardCanvasView.Hit>()
        fun add(label: String, action: KeyboardCanvasView.Action, l: Float, t: Float, r: Float, b: Float) =
            list.add(KeyboardCanvasView.Hit(KeyboardCanvasView.Key(label, action = action), RectF(l, t, r, b), PointF((l + r) / 2, (t + b) / 2)))
        for (d in 0 until 10) add("${(d + 1) % 10}", KeyboardCanvasView.Action.LETTER, d * 110f, -140f, d * 110f + 110f, 0f)
        for ((c, p) in layout.letters) add(c.uppercase(), KeyboardCanvasView.Action.LETTER, p.x - 50, p.y - 70, p.x + 50, p.y + 70)
        add("⇧", KeyboardCanvasView.Action.SHIFT, 0f, 280f, 150f, 420f)
        add("⌫", KeyboardCanvasView.Action.BACKSPACE, 1050f, 280f, 1100f, 420f)
        add("#1?", KeyboardCanvasView.Action.SYMBOLS, 0f, 420f, 130f, 560f)
        add(",", KeyboardCanvasView.Action.COMMA, 130f, 420f, 230f, 560f)
        add("space", KeyboardCanvasView.Action.SPACE, 230f, 420f, 850f, 560f)
        add(".", KeyboardCanvasView.Action.PERIOD, 850f, 420f, 950f, 560f)
        list
    }

    private class Sink : InputRouter.SwipeSink {
        var gesture: SwipeGesture? = null
        var start: KeyboardCanvasView.Key? = null
        override fun onSwipeCompleted(gesture: SwipeGesture, startKey: KeyboardCanvasView.Key, layout: SwipeLayout): Boolean {
            this.gesture = gesture; start = startKey; return true
        }
    }

    private fun drive(router: InputRouter, points: List<Pair<Float, Float>>, beforeMoves: (() -> Unit)? = null): Boolean {
        var t = 0L
        val keyAt = { x: Float, y: Float -> hits.firstOrNull { it.rect.contains(x, y) }?.key }
        router.route(event(MotionEvent.ACTION_DOWN, points[0].first, points[0].second, t), hits, layout, 20f, keyAt)
        beforeMoves?.invoke()
        // dense interpolation between waypoints
        for (i in 1 until points.size) {
            val (ax, ay) = points[i - 1]; val (bx, by) = points[i]
            for (s in 1..10) { t += 8
                router.route(event(MotionEvent.ACTION_MOVE, ax + (bx - ax) * s / 10f, ay + (by - ay) * s / 10f, t), hits, layout, 20f, keyAt) }
        }
        val last = points.last()
        return router.route(event(MotionEvent.ACTION_UP, last.first, last.second, t + 8), hits, layout, 20f, keyAt)
    }

    private fun event(action: Int, x: Float, y: Float, time: Long): MotionEvent =
        MotionEvent.obtain(0L, time, action, x, y, 0)

    private fun c(ch: Char) = layout.letters.getValue(ch).let { it.x to it.y }

    private val engine by lazy {
        val f = File.createTempFile("edge", ".tsv"); f.delete()
        PredictionEngine(RuntimeEnvironment.getApplication(), CoroutineScope(SupervisorJob() + Dispatchers.Default), f).also { it.load(); while (!it.isReady) Thread.sleep(10) }
    }

    private fun decode(g: SwipeGesture) = SwipeEngine().decode(g, layout, engine.swipeLexicon(true)!!, 3).map { it.word }

    @Test
    fun swipeFromSpaceIntoTheLettersStartsAtTheLetterAbove() {
        val router = InputRouter(); val sink = Sink(); router.swipeSink = sink
        // finger lands on the space bar under «м» and draws «мама»
        assertTrue(drive(router, listOf(500f to 500f, c('м'), c('а'), c('м'), c('а'))))
        val g = sink.gesture!!
        assertTrue(g.fromEdge)
        assertEquals("М", sink.start!!.label)
        assertEquals(350f, g.path[1], 0.01f) // projected onto the bottom letter row
        val words = decode(g); println("space->мама: $words")
        assertEquals("мама", words.first())
    }

    @Test
    fun swipeFromSpaceSlightlyOffColumnStillFindsTheWord() {
        val router = InputRouter(); val sink = Sink(); router.swipeSink = sink
        // aimed at «т», landed lower and left on the space bar, then «то» → «тот»
        drive(router, listOf(660f to 470f, c('т'), c('о'), c('т')))
        val words = decode(sink.gesture!!); println("space->тот: $words")
        assertTrue(words.contains("тот"))
    }

    @Test
    fun aClaimedPointerNeverBecomesASwipe() {
        val router = InputRouter(); val sink = Sink(); router.swipeSink = sink
        assertFalse(drive(router, listOf(500f to 500f, c('м'), c('а'))) { router.abortGesture(0) })
        assertNull(sink.gesture)
    }

    @Test
    fun aSpaceTapOrSlideAlongTheBarIsNotASwipe() {
        val router = InputRouter(); val sink = Sink(); router.swipeSink = sink
        assertFalse(drive(router, listOf(500f to 500f, 505f to 500f)))
        assertFalse(drive(router, listOf(300f to 500f, 800f to 510f)))
        assertNull(sink.gesture)
    }

    @Test
    fun swipeFromShiftDropsThePartBeforeTheFirstLetter() {
        val router = InputRouter(); val sink = Sink(); router.swipeSink = sink
        drive(router, listOf(80f to 350f, c('я'), c('м'), c('а')))
        val g = sink.gesture!!
        assertTrue(g.fromEdge)
        assertTrue("first point must be inside «я»: ${g.path[0]}", g.path[0] >= 150f)
        val words = decode(g); println("shift->яма: $words")
        assertTrue(words.contains("яма"))
    }

    @Test
    fun swipeFromTheNumberRowSlidesAlongTheTopLetterRow() {
        val router = InputRouter(); val sink = Sink(); router.swipeSink = sink
        drive(router, listOf(560f to -60f, c('н'), c('е'), c('т')))
        val g = sink.gesture!!
        assertTrue(g.fromEdge)
        assertEquals(70f, g.path[1], 0.01f)
        val words = decode(g); println("digits->нет: $words")
        assertEquals("нет", words.first())
    }

    @Test
    fun letterStartsAreUnchanged() {
        val router = InputRouter(); val sink = Sink(); router.swipeSink = sink
        drive(router, listOf(c('м'), c('а'), c('м'), c('а')))
        assertFalse(sink.gesture!!.fromEdge)
        assertEquals("М", sink.start!!.label)
    }
}
