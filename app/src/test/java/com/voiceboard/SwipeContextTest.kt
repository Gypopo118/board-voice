package com.voiceboard

import android.graphics.PointF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Language context, personal words and duplicate spellings in the swipe decoder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SwipeContextTest {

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

    private fun path(vararg points: Pair<Float, Float>): SwipeGesture {
        val out = ArrayList<Float>()
        for (index in 0 until points.size - 1) {
            val (ax, ay) = points[index]
            val (bx, by) = points[index + 1]
            for (step in 0 until 10) {
                val t = step / 10f
                out.add(ax + (bx - ax) * t)
                out.add(ay + (by - ay) * t)
            }
        }
        out.add(points.last().first)
        out.add(points.last().second)
        return SwipeGesture(out.toFloatArray())
    }

    private fun keyPath(word: String): SwipeGesture =
        path(*word.map { layout.letters.getValue(it).let { p -> p.x to p.y } }.toTypedArray())

    private fun lexicon(vararg words: String): SwipeLexicon =
        SwipeLexicon.build(arrayOf(*words), IntArray(words.size) { 1000 }, true)

    @Test
    fun previousWordContextReordersCloseCandidates() {
        val lexicon = lexicon("пошла", "прошла")
        // п → between о and р → ш → л → а: either word could be meant.
        val p = layout.letters.getValue('п')
        val o = layout.letters.getValue('о')
        val r = layout.letters.getValue('р')
        val gesture = path(
            p.x to p.y, (o.x + r.x) / 2f to o.y,
            layout.letters.getValue('ш').let { it.x to it.y },
            layout.letters.getValue('л').let { it.x to it.y },
            layout.letters.getValue('а').let { it.x to it.y }
        )
        val decoder = SwipeEngine()
        val plain = decoder.decode(gesture, layout, lexicon, 2).map { it.word }
        assertEquals(2, plain.size)
        val second = plain[1]
        val boosted = decoder.decode(
            gesture, layout, lexicon, 2, SwipeEngine.Context(mapOf(second to 1.5f))
        ).map { it.word }
        assertEquals(second, boosted.first())
    }

    @Test
    fun personalWordsAreSwipeable() {
        val lexicon = lexicon("привет", "пакет")
        val decoder = SwipeEngine()
        val without = decoder.decode(keyPath("превед"), layout, lexicon, 3).map { it.word }
        assertTrue(without.none { it == "превед" })
        val with = decoder.decode(
            keyPath("превед"), layout, lexicon, 3, SwipeEngine.Context(extraWords = listOf("превед"))
        ).map { it.word }
        assertEquals("превед", with.first())
    }

    @Test
    fun yoSpellingsTakeOneSlot() {
        val lexicon = lexicon("отчет", "отчёт", "ответ")
        val results = SwipeEngine().decode(keyPath("отчет"), layout, lexicon, 3)
            .map { it.word.replace('ё', 'е') }
        assertEquals(results.toSet().size, results.size)
        assertTrue(results.contains("ответ"))
    }

    @Test
    fun abbreviationsWithoutVowelsLoseTies() {
        val lexicon = SwipeLexicon.build(arrayOf("зп", "зап"), intArrayOf(5000, 1000), true)
        val results = SwipeEngine().decode(keyPath("зап"), layout, lexicon, 2).map { it.word }
        assertEquals("зап", results.first())
    }
}
