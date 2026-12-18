package com.voiceboard

import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Probabilistic model of where a finger lands when it means a key, the way Gboard and the iOS
 * keyboard treat taps instead of a plain "which rectangle contains the point" test.
 *
 * Three mechanisms live here:
 *  - **Spatial likelihood.** A tap is a 2D Gaussian around the intended key centre, measured in
 *    key widths/heights. A tap on the border between «о» and «л» is almost equally likely for both
 *    keys, so the T9 decoder may correct it cheaply; a tap in the centre of «о» is not.
 *  - **Personal offset.** Most people hit slightly below and to one side of the key centre. The
 *    model learns the user's average offset per key row from words they finish, and corrects new
 *    taps by it before any key is chosen.
 *  - **Invisible key resizing.** When a tap lands near a border, the key that is far more likely as
 *    the next letter of the current word wins ([resolve]). Taps near a key centre are never moved:
 *    the language prior is clipped so it cannot beat a clear spatial signal.
 *
 * Coordinates are view pixels; every distance is normalised by the key width (x) and height (y)
 * of the [SwipeLayout] snapshot the tap belongs to.
 */
class TouchModel(private val file: File? = null) {

    /** One finger-down on a letter key: raw point and the letter that was typed. */
    data class Tap(val letter: Char, val x: Float, val y: Float)

    /** Taps of the word being typed, aligned one-to-one with its letters. */
    class TapContext(val layout: SwipeLayout, val points: FloatArray) {
        val size: Int get() = points.size / 2
        fun x(index: Int): Float = points[index * 2]
        fun y(index: Int): Float = points[index * 2 + 1]
    }

    private class RowOffset {
        var dx = 0f
        var dy = 0f
        var samples = 0
    }

    private val lock = Any()
    private val rows = HashMap<Int, RowOffset>()
    private var dirty = false

    init {
        load()
    }

    /** Learned offset for the row that contains [letter], in key widths/heights; zero until trained. */
    fun offset(layout: SwipeLayout, letter: Char): Pair<Float, Float> {
        val row = rowOf(layout, letter) ?: return 0f to 0f
        return synchronized(lock) {
            val offset = rows[row] ?: return@synchronized 0f to 0f
            if (offset.samples < MIN_SAMPLES) return@synchronized 0f to 0f
            // Ramp the correction in so the first sessions do not jump.
            val weight = min(1f, (offset.samples - MIN_SAMPLES + 1) / RAMP_SAMPLES.toFloat())
            offset.dx * weight to offset.dy * weight
        }
    }

    /**
     * Shifts a raw tap by the learned offset of the row it landed in, so the corrected point is
     * where the user actually meant to press.
     */
    fun correct(layout: SwipeLayout, x: Float, y: Float): Pair<Float, Float> {
        val nearest = layout.nearestLetters(x, y, 1).firstOrNull() ?: return x to y
        val (dx, dy) = offset(layout, nearest)
        return (x - dx * layout.keyWidth) to (y - dy * layout.keyHeight)
    }

    /** Log-likelihood (up to a constant) that a tap at (x, y) meant [letter]. */
    fun logLikelihood(layout: SwipeLayout, x: Float, y: Float, letter: Char): Float {
        val center = layout.letters[letter] ?: return FAR_LOG_LIKELIHOOD
        val dx = (x - center.x) / layout.keyWidth
        val dy = (y - center.y) / layout.keyHeight
        return -(dx * dx / (2f * SIGMA_X * SIGMA_X) + dy * dy / (2f * SIGMA_Y * SIGMA_Y))
    }

    /**
     * Picks the letter for a tap whose geometric target is [geometric]. [prior] gives the
     * probability of each letter as the next one of the current word, or null when nothing is
     * known (start of a password, unknown word): then only the personal offset is applied.
     */
    fun resolve(
        layout: SwipeLayout,
        x: Float,
        y: Float,
        geometric: Char,
        prior: Map<Char, Float>?
    ): Char {
        val (cx, cy) = correct(layout, x, y)
        val candidates = layout.nearestLetters(cx, cy, 3)
        if (candidates.isEmpty()) return geometric
        if (prior == null || prior.isEmpty()) return candidates.first()
        val floor = prior.values.maxOrNull()?.let { it * PRIOR_FLOOR } ?: return candidates.first()
        val nearestPrior = max(prior[candidates.first()] ?: 0f, floor)
        var best = candidates.first()
        var bestScore = Float.NEGATIVE_INFINITY
        for (letter in candidates) {
            val p = max(prior[letter] ?: 0f, floor)
            val ratio = (ln(p) - ln(nearestPrior)).coerceIn(-MAX_PRIOR_SWING, MAX_PRIOR_SWING)
            val score = logLikelihood(layout, cx, cy, letter) + PRIOR_WEIGHT * ratio
            if (score > bestScore) {
                bestScore = score
                best = letter
            }
        }
        return best
    }

    /**
     * Cost of reading the tap at [index] as [candidate] instead of the letter that was typed, in
     * the same units as the prediction score (log10-ish). Zero for the typed letter, about one
     * cheap typo for a tap in the centre of a neighbouring key, close to zero for a border tap.
     */
    fun substitutionPenalty(context: TapContext, index: Int, typed: Char, candidate: Char): Float {
        if (typed == candidate) return 0f
        val x = context.x(index)
        val y = context.y(index)
        val typedLikelihood = logLikelihood(context.layout, x, y, typed)
        val candidateLikelihood = logLikelihood(context.layout, x, y, candidate)
        val penalty = (typedLikelihood - candidateLikelihood) * PENALTY_SCALE
        return penalty.coerceIn(MIN_SUBSTITUTION_PENALTY, MAX_SUBSTITUTION_PENALTY)
    }

    /**
     * Letters a tap could plausibly have meant besides the typed one: keys whose likelihood is close
     * to the typed key's. Used to look up completions of the "other" reading of an ambiguous tap.
     */
    fun alternatives(context: TapContext, index: Int, typed: Char): List<Char> {
        val x = context.x(index)
        val y = context.y(index)
        val typedLikelihood = logLikelihood(context.layout, x, y, typed)
        val result = ArrayList<Char>(2)
        for (letter in context.layout.nearestLetters(x, y, 3)) {
            if (letter == typed) continue
            if (typedLikelihood - logLikelihood(context.layout, x, y, letter) <= AMBIGUOUS_GAP) {
                result.add(letter)
            }
        }
        return result
    }

    /**
     * Learns from a finished word: every tap is compared with the centre of the key the user meant
     * ([intended] letter by letter). Outliers (sloppy fast taps, a different key entirely) are
     * ignored.
     */
    fun learn(layout: SwipeLayout, taps: List<Tap>, intended: String) {
        if (taps.size != intended.length || taps.isEmpty()) return
        var changed = false
        synchronized(lock) {
            for (index in taps.indices) {
                val letter = intended[index]
                val center = layout.letters[letter] ?: continue
                val tap = taps[index]
                val dx = (tap.x - center.x) / layout.keyWidth
                val dy = (tap.y - center.y) / layout.keyHeight
                if (abs(dx) > OUTLIER || abs(dy) > OUTLIER) continue
                val row = rowOf(layout, letter) ?: continue
                val offset = rows.getOrPut(row) { RowOffset() }
                val alpha = max(LEARNING_RATE, 1f / (offset.samples + 1))
                offset.dx = (offset.dx + alpha * (dx - offset.dx)).coerceIn(-MAX_OFFSET, MAX_OFFSET)
                offset.dy = (offset.dy + alpha * (dy - offset.dy)).coerceIn(-MAX_OFFSET, MAX_OFFSET)
                offset.samples = min(offset.samples + 1, MAX_SAMPLE_COUNT)
                changed = true
            }
            if (changed) dirty = true
        }
    }

    /** Persists the learned offsets; cheap, called when a word is finished and on shutdown. */
    fun save() {
        val target = file ?: return
        val snapshot = synchronized(lock) {
            if (!dirty) return
            dirty = false
            rows.map { (row, offset) -> "$row\t${offset.dx}\t${offset.dy}\t${offset.samples}" }
        }
        try {
            target.parentFile?.mkdirs()
            target.writeText(snapshot.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        } catch (_: Exception) {
            synchronized(lock) { dirty = true }
        }
    }

    private fun load() {
        val source = file ?: return
        if (!source.exists()) return
        try {
            source.readLines(Charsets.UTF_8).forEach { line ->
                val parts = line.split('\t')
                if (parts.size < 4) return@forEach
                val row = parts[0].toIntOrNull() ?: return@forEach
                val offset = RowOffset()
                offset.dx = (parts[1].toFloatOrNull() ?: 0f).coerceIn(-MAX_OFFSET, MAX_OFFSET)
                offset.dy = (parts[2].toFloatOrNull() ?: 0f).coerceIn(-MAX_OFFSET, MAX_OFFSET)
                offset.samples = (parts[3].toIntOrNull() ?: 0).coerceIn(0, MAX_SAMPLE_COUNT)
                rows[row] = offset
            }
        } catch (_: Exception) {
            rows.clear()
        }
    }

    /** Index of the key row (0 = top letter row) that holds [letter] on [layout]. */
    private fun rowOf(layout: SwipeLayout, letter: Char): Int? {
        val center = layout.letters[letter] ?: return null
        var top = Float.MAX_VALUE
        for (point in layout.letters.values) if (point.y < top) top = point.y
        return ((center.y - top) / layout.keyHeight + 0.5f).toInt()
    }

    companion object {
        /** Spread of taps around the intended key centre, in key widths/heights. */
        const val SIGMA_X = 0.42f
        const val SIGMA_Y = 0.42f

        /** Converts a natural-log likelihood ratio to the prediction score scale. */
        const val PENALTY_SCALE = 0.4f
        const val MIN_SUBSTITUTION_PENALTY = 0.15f
        const val MAX_SUBSTITUTION_PENALTY = 3.0f

        /** A tap whose second reading is at most this much less likely is ambiguous. */
        const val AMBIGUOUS_GAP = 1.2f

        const val PRIOR_WEIGHT = 0.6f
        const val MAX_PRIOR_SWING = 3.5f
        const val PRIOR_FLOOR = 0.002f

        const val LEARNING_RATE = 0.03f
        const val MIN_SAMPLES = 30
        const val RAMP_SAMPLES = 70
        const val MAX_SAMPLE_COUNT = 100_000
        const val OUTLIER = 0.9f
        const val MAX_OFFSET = 0.3f

        private const val FAR_LOG_LIKELIHOOD = -50f
    }
}
