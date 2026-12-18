package com.voiceboard

import android.graphics.PointF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TouchModelTest {

    /** ЙЦУКЕН letter rows with 100 px keys; the third row is offset by one key. */
    private val layout: SwipeLayout = run {
        val rows = listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбю")
        val centers = LinkedHashMap<Char, PointF>()
        for ((row, letters) in rows.withIndex()) {
            val shift = if (row == 2) 100f else 0f
            for ((column, letter) in letters.withIndex()) {
                centers[letter] = PointF(50f + shift + column * 100f, 60f + row * 120f)
            }
        }
        SwipeLayout(centers, 100f, 110f, true)
    }

    private fun center(letter: Char) = layout.letters.getValue(letter)

    @Test
    fun centreTapsAreNeverMovedByTheLanguagePrior() {
        val model = TouchModel()
        val o = center('о')
        // Even an overwhelming prior for the neighbour «л» cannot move a tap in the centre of «о».
        val prior = mapOf('л' to 0.999f, 'о' to 0.0001f)
        assertEquals('о', model.resolve(layout, o.x, o.y, 'о', prior))
    }

    @Test
    fun borderTapsGoToTheLikelyNextLetter() {
        val model = TouchModel()
        val o = center('о')
        val l = center('л')
        val borderX = (o.x + l.x) / 2f - 5f // slightly inside «о»
        assertEquals('о', model.resolve(layout, borderX, o.y, 'о', null))
        val prior = mapOf('л' to 0.6f, 'о' to 0.02f)
        assertEquals('л', model.resolve(layout, borderX, o.y, 'о', prior))
    }

    @Test
    fun substitutionIsCheapOnlyForBorderTaps() {
        val model = TouchModel()
        val o = center('о')
        val l = center('л')
        val centre = TouchModel.TapContext(layout, floatArrayOf(o.x, o.y))
        val border = TouchModel.TapContext(layout, floatArrayOf((o.x + l.x) / 2f, o.y))
        val centrePenalty = model.substitutionPenalty(centre, 0, 'о', 'л')
        val borderPenalty = model.substitutionPenalty(border, 0, 'о', 'л')
        assertTrue("centre $centrePenalty", centrePenalty > 1.0f)
        assertTrue("border $borderPenalty", borderPenalty < 0.3f)
        assertEquals(listOf('л'), model.alternatives(border, 0, 'о'))
        assertTrue(model.alternatives(centre, 0, 'о').isEmpty())
    }

    @Test
    fun learnsAndPersistsTheFingerOffset() {
        val file = File.createTempFile("touch", ".tsv")
        file.delete()
        try {
            val model = TouchModel(file)
            // The user always hits 25% of a key to the right and 20% below the centre.
            repeat(60) {
                val word = "привет"
                val taps = word.map { letter ->
                    val c = center(letter)
                    TouchModel.Tap(letter, c.x + 25f, c.y + 22f)
                }
                model.learn(layout, taps, word)
            }
            val (dx, dy) = model.offset(layout, 'р')
            assertEquals(0.25f, dx, 0.05f)
            assertEquals(0.2f, dy, 0.05f)
            model.save()

            val reloaded = TouchModel(file)
            val (rx, ry) = reloaded.offset(layout, 'р')
            assertEquals(dx, rx, 0.001f)
            assertEquals(dy, ry, 0.001f)

            // Geometrically this tap is already on «д» (15 px past the border), but with this
            // user's learned offset removed it lands inside «л».
            val l = center('л')
            val tapX = l.x + 65f
            assertEquals('л', reloaded.resolve(layout, tapX, l.y + 22f, 'д', null))
        } finally {
            file.delete()
        }
    }

    @Test
    fun outliersDoNotTrainTheOffset() {
        val model = TouchModel()
        repeat(100) {
            val c = center('а')
            model.learn(layout, listOf(TouchModel.Tap('а', c.x + 95f, c.y)), "а")
        }
        assertEquals(0f, model.offset(layout, 'а').first, 0.0001f)
    }
}
