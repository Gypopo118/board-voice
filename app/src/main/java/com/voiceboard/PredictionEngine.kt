package com.voiceboard

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.min

/**
 * On-device next-word completion over the compact frequency dictionaries in `assets/`.
 *
 * Pipeline:
 *  - a compact integer trie gives exact prefix completions in one walk;
 *  - a weighted Damerau-Levenshtein walk over the same trie recovers typos one or two keys away
 *    (substitutions use the physical key neighbourhood, and adjacent transpositions cost less);
 *  - `ё` is folded to `е` in lookup keys, so «елка» finds «ёлка» without an edit;
 *  - a small bigram table reranks case forms after prepositions («в москве», «из москвы»);
 *  - locally learned words and picked suggestions add a personal boost.
 *
 * The trie is built from integer arrays instead of one object per node: the Russian dictionary
 * produces roughly 280k prefix nodes, and object-per-node tries on that scale are a multi-megabyte
 * allocation storm on low-end phones. Every node keeps the three most frequent words of its whole
 * subtree, so an exact completion is a single walk plus three array reads.
 */
class PredictionEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val userFile: File = File(context.filesDir, USER_WORDS),
    private val userBigramFile: File = File(userFile.parentFile, userFile.nameWithoutExtension + "_pairs.tsv")
) {

    private val russian = CompactTrie()
    private val english = CompactTrie()
    private val russianCosts = LayoutCosts(RU_NEIGHBOURS, RU_SOUND_ALIKE)
    private val englishCosts = LayoutCosts(EN_NEIGHBOURS)

    @Volatile
    private var russianBigrams: BigramTable? = null

    @Volatile
    private var russianSwipe: SwipeLexicon? = null

    @Volatile
    private var englishSwipe: SwipeLexicon? = null

    /** Lowercase spelling -> proper display form for proper nouns such as city names. */
    @Volatile
    private var russianProper: Map<String, String> = emptyMap()

    @Volatile
    private var ready = false

    val isReady: Boolean get() = ready

    private class UserEntry(val word: String, val key: String) {
        var typed = 0
        var selected = 0
    }

    private val userLock = Any()
    /** Keyed by the ё-folded spelling, so «ёлка» and «елка» share one personal entry. */
    private val userEntries = HashMap<String, UserEntry>()

    /** Typed spellings whose automatic correction the user undid in this session. */
    private val rejectedCorrections = HashSet<String>()

    /** Personal word pairs: ё-folded previous word -> ё-folded next word -> count. */
    private val userBigrams = HashMap<String, HashMap<String, Int>>()
    @Volatile
    private var userBigramDirty = false
    @Volatile
    private var userDirty = false
    @Volatile
    private var userLoadStarted = false
    private var userSaveJob: Job? = null
    private val userWriteLock = Any()

    /** Returns the first/last-letter swipe index for the active layout, or null while loading. */
    fun swipeLexicon(russianLayout: Boolean): SwipeLexicon? =
        if (ready) (if (russianLayout) russianSwipe else englishSwipe) else null

    /**
     * Display form of a dictionary word. The frequency list is case-neutral, so city names and
     * other proper nouns are capitalised here, once, for both the T9 panel and gesture typing.
     */
    fun displayWord(word: String, russianLayout: Boolean): String {
        if (!russianLayout || word.isEmpty()) return word
        return russianProper[foldYo(word.lowercase(Locale.ROOT))] ?: word
    }

    /** Loads both dictionaries off the UI thread and reports back when suggestions become usable. */
    fun load(onReady: () -> Unit = {}) = scope.launch(Dispatchers.IO) {
        try {
            val started = System.nanoTime()
            readUserWords()
            loadAsset(RU_ASSET, russian, russianLayout = true)
            loadAsset(EN_ASSET, english, russianLayout = false)
            russianProper = loadProperNouns(RU_PROPER)
            russianBigrams = loadBigrams(RU_BIGRAMS)
            russianSwipe = russian.toSwipeLexicon(true)
            englishSwipe = english.toSwipeLexicon(false)
            ready = true
            Log.i(
                TAG,
                "dictionaries ready in " + (System.nanoTime() - started) / 1_000_000 + "ms: ru=" +
                    russian.size + ", en=" + english.size + ", bigrams=" +
                    (russianBigrams?.size ?: 0) + ", user=" + userWordCount() + ", swipe ru=" +
                    (russianSwipe?.size ?: 0) + ", en=" + (englishSwipe?.size ?: 0)
            )
        } catch (e: Exception) {
            Log.e(TAG, "dictionary load failed", e)
        }
        scope.launch { onReady() }
    }

    /** Personal dictionary entry; exposed for tests and diagnostics. */
    data class UserWord(val word: String, val key: String, val typed: Int, val selected: Int)

    fun userWords(): List<UserWord> = synchronized(userLock) {
        userEntries.values.map { UserWord(it.word, it.key, it.typed, it.selected) }
    }

    fun userWordCount(): Int = synchronized(userLock) { userEntries.size }

    /**
     * Remembers a word the user committed. Words unknown to the shipped dictionary become
     * completions on their own; known words only receive a small personal boost.
     */
    fun learnWord(word: String, russianLayout: Boolean) {
        val display = sanitize(word) ?: return
        if (!sameScript(display, russianLayout)) return
        // Known words do not need a personal copy: the shipped frequency list already ranks
        // them, and selecting them is what raises their weight (recordSelection).
        if (containsInDictionary(display, russianLayout)) return
        synchronized(userLock) {
            val entry = userEntryFor(display)
            entry.typed++
            userDirty = true
        }
        scheduleUserSave()
    }

    /** Raises the rank of a suggestion the user actually picked. */
    fun recordSelection(word: String, russianLayout: Boolean) {
        val display = sanitize(word) ?: return
        if (!sameScript(display, russianLayout)) return
        synchronized(userLock) {
            val entry = userEntryFor(display)
            entry.selected++
            userDirty = true
        }
        scheduleUserSave()
    }

    /**
     * Remembers that [word] followed [previousWord]. Personal pairs drive next-word prediction
     * and rerank completions, so phrases the user writes often surface after a few uses.
     */
    fun learnBigram(previousWord: String, word: String, russianLayout: Boolean) {
        val previous = sanitize(previousWord) ?: return
        val next = sanitize(word) ?: return
        if (!sameScript(previous, russianLayout) || !sameScript(next, russianLayout)) return
        val previousKey = foldYo(previous)
        val nextKey = foldYo(next)
        synchronized(userLock) {
            val followers = userBigrams.getOrPut(previousKey) { HashMap(4) }
            followers[nextKey] = (followers[nextKey] ?: 0) + 1
            userBigramDirty = true
        }
        scheduleUserSave()
    }

    /**
     * Language context for gesture typing: how strongly each likely word follows [previousWord]
     * (shipped pairs and the user's own pairs), how often the user picked a word, and the user's
     * own words that the shipped dictionary does not know. Bonuses are on a 0..~1.5 scale.
     */
    fun swipeContext(previousWord: String?, russianLayout: Boolean): SwipeEngine.Context? {
        if (!ready) return null
        val bonus = HashMap<String, Float>(256)
        val previousKey = previousWord?.let { normalize(it, russianLayout) }?.takeIf { it.isNotEmpty() }
        if (previousKey != null) {
            val shipped = if (russianLayout) russianBigrams?.next(previousKey) else null
            if (shipped != null && shipped.isNotEmpty()) {
                val max = ln(1f + shipped[0].count.toFloat())
                for (item in shipped) bonus[item.word] = ln(1f + item.count) / max
            }
            userBigramsFor(previousKey)?.forEach { (word, count) ->
                bonus[word] = (bonus[word] ?: 0f) + min(MAX_USER_BIGRAM_BOOST, USER_BIGRAM_WEIGHT * ln(1f + count)) * 0.5f
            }
        }
        val extra = ArrayList<String>()
        synchronized(userLock) {
            for (entry in userEntries.values) {
                if (!sameScript(entry.word, russianLayout)) continue
                val personal = min(MAX_PERSONAL_BOOST, 0.12f * ln(1f + entry.selected) + 0.02f * ln(1f + entry.typed))
                if (personal > 0f) bonus[entry.key] = (bonus[entry.key] ?: 0f) + personal
                if (!containsInDictionary(entry.word, russianLayout) && entry.typed + entry.selected >= 2) {
                    extra.add(entry.word)
                }
            }
        }
        if (bonus.isEmpty() && extra.isEmpty()) return null
        return SwipeEngine.Context(bonus, extra)
    }

    /** True when the shipped dictionary already contains [word] in the active layout. */
    private fun containsInDictionary(word: String, russianLayout: Boolean): Boolean {
        if (!ready) return false
        val trie = if (russianLayout) russian else english
        return trie.contains(normalize(word, russianLayout))
    }

    /** Returns the personal entry for [display], keeping the correct ё spelling when seen. */
    private fun userEntryFor(display: String): UserEntry {
        val key = foldYo(display)
        val existing = userEntries[key]
        if (existing == null) {
            val entry = UserEntry(display, key)
            userEntries[key] = entry
            return entry
        }
        if (display.indexOf('ё') >= 0 && existing.word.indexOf('ё') < 0) {
            val upgraded = UserEntry(display, key)
            upgraded.typed = existing.typed
            upgraded.selected = existing.selected
            userEntries[key] = upgraded
            return upgraded
        }
        return existing
    }

    /** Writes the personal dictionary synchronously; used when the IME goes away. */
    fun flushUserWords() {
        userSaveJob?.cancel()
        writeUserWords()
    }

    /**
     * Returns up to three completions for [prefix], ranked by frequency, typo distance,
     * the previous word ([previousWord]) and the personal dictionary.
     */
    suspend fun suggestions(
        prefix: String,
        russianLayout: Boolean,
        previousWord: String? = null,
        taps: TouchModel.TapContext? = null,
        touch: TouchModel? = null
    ): List<String> = withContext(Dispatchers.Default) {
        val scored = rank(prefix, russianLayout, previousWord, taps, touch)
            ?: return@withContext emptyList()
        val top = ArrayList(scored.take(SUGGESTION_LIMIT))
        // Keep one real completion of what was typed in the panel when corrections fill it.
        if (top.size == SUGGESTION_LIMIT && top.none { it.exact }) {
            scored.firstOrNull { it.exact }?.let { top[SUGGESTION_LIMIT - 1] = it }
        }
        top.map { displayWord(it.word, russianLayout) }
    }

    /**
     * Automatic correction of a finished word (space or punctuation after it), or null to keep the
     * word as typed. Deliberately conservative, like Gboard: it only replaces a word that is not in
     * the dictionary (or is a rare corpus misspelling of a much more frequent word), only by a word
     * of nearly the same length a small edit away, and only when that correction clearly beats every
     * other reading. Words the user typed before are never corrected.
     *
     * Runs synchronously (a few milliseconds) because the space key must decide immediately.
     */
    fun autocorrection(
        typed: String,
        russianLayout: Boolean,
        previousWord: String? = null,
        taps: TouchModel.TapContext? = null,
        touch: TouchModel? = null
    ): String? {
        if (!ready) return null
        val query = normalize(typed, russianLayout)
        if (query.length < AUTOCORRECT_MIN_LENGTH || query.length > MAX_PREFIX) return null
        for (letter in query) if (!letter.isLetter()) return null
        if (!sameScript(query, russianLayout)) return null
        synchronized(userLock) {
            val own = userEntries[query]
            if (own != null && (own.typed >= 1 || own.selected >= 1)) return null
            if (query in rejectedCorrections) return null
        }
        val trie = if (russianLayout) russian else english
        val costs = if (russianLayout) russianCosts else englishCosts
        val logFrequencies = trie.logFrequencies ?: return null
        val typedId = trie.idOf(query)
        if (typedId >= 0 && logFrequencies[typedId] > AUTOCORRECT_KNOWN_MAX_LOG) return null
        // Short real words («дынь», «маса») are too easy to confuse with frequent neighbours.
        if (typedId >= 0 && query.length <= AUTOCORRECT_SHORT_LENGTH) return null

        val ranked = rank(typed, russianLayout, previousWord, taps, touch) ?: return null
        val leader = ranked.firstOrNull() ?: return null
        if (leader.exact && normalize(leader.word, russianLayout).length > query.length) {
            // The typed letters are the start of a longer word: completing it is the panel's job.
            return null
        }
        // Re-rank the leading candidates as whole-word replacements: a completion that merely
        // starts like the typed letters («человека» for «чилавек») is not an alternative to a
        // correction of the same length («человек»).
        val budget = if (query.length <= 4) AUTOCORRECT_SHORT_BUDGET else AUTOCORRECT_BUDGET
        var best: Scored? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var secondScore = Float.NEGATIVE_INFINITY
        for (candidate in ranked.take(AUTOCORRECT_POOL)) {
            val key = normalize(candidate.word, russianLayout)
            if (key == query) continue
            if (kotlin.math.abs(key.length - query.length) > 1) continue
            val distance = wordCost(query, key, costs)
            if (distance > budget) continue
            val score = candidate.score - AUTOCORRECT_DISTANCE_WEIGHT * distance
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                best = candidate
            } else if (score > secondScore) {
                secondScore = score
            }
        }
        val chosen = best ?: return null
        if (chosen.score < AUTOCORRECT_MIN_SCORE) return null
        if (bestScore - secondScore < AUTOCORRECT_MARGIN) return null
        if (typedId >= 0) {
            val chosenLog = log10(chosen.frequency.coerceAtLeast(1).toDouble()).toFloat()
            if (chosenLog - logFrequencies[typedId] < AUTOCORRECT_KNOWN_MARGIN) return null
        }
        return displayWord(chosen.word, russianLayout)
    }

    /** Remembers that the user undid a correction of [typed]; it is not corrected again. */
    fun rejectCorrection(typed: String, russianLayout: Boolean) {
        val key = normalize(typed, russianLayout)
        if (key.isEmpty()) return
        synchronized(userLock) { rejectedCorrections.add(key) }
        // Two "typed" counts make it a personal word, so it is also offered as a completion.
        repeat(2) { learnWord(typed, russianLayout) }
    }

    /** Weighted Damerau-Levenshtein distance between two whole words. */
    private fun wordCost(query: String, word: String, costs: LayoutCosts): Int {
        val n = query.length
        val m = word.length
        if (n > MAX_WORD_LENGTH || m > MAX_WORD_LENGTH) return Int.MAX_VALUE
        val rows = Array(3) { IntArray(n + 1) }
        for (j in 0..n) rows[0][j] = j * INDEL_COST
        for (i in 1..m) {
            val current = rows[i % 3]
            val previous = rows[(i - 1) % 3]
            val beforePrevious = rows[(i - 2 + 3) % 3]
            current[0] = i * INDEL_COST
            for (j in 1..n) {
                val substitution = costs.substitution(query[j - 1], word[i - 1])
                var value = min(
                    min(previous[j] + INDEL_COST, current[j - 1] + INDEL_COST),
                    previous[j - 1] + substitution
                )
                if (i >= 2 && j >= 2 &&
                    word[i - 1] == query[j - 2] && word[i - 2] == query[j - 1]
                ) {
                    value = min(value, beforePrevious[j - 2] + TRANSPOSE_COST)
                }
                current[j] = value
            }
        }
        return rows[m % 3][n]
    }

    /** Scored candidates for [prefix], best first; null when nothing can be looked up. */
    private fun rank(
        prefix: String,
        russianLayout: Boolean,
        previousWord: String?,
        taps: TouchModel.TapContext?,
        touch: TouchModel?
    ): List<Scored>? {
        if (!ready) return null
        val query = normalize(prefix, russianLayout)
        if (query.isEmpty() || query.length > MAX_PREFIX) return null

        val trie = if (russianLayout) russian else english
        val costs = if (russianLayout) russianCosts else englishCosts
        val words = trie.words ?: return null
        val frequencies = trie.frequencies ?: return null
        val logFrequencies = trie.logFrequencies ?: return null

        val previousKey = previousWord?.let { normalize(it, russianLayout) }?.takeIf { it.isNotEmpty() }
        val bigramNext = if (russianLayout) previousKey?.let { russianBigrams?.next(it) } else null
        val userNext = previousKey?.let { userBigramsFor(it) }

        val ids = LinkedHashSet<Int>(96)
        val hasExactPrefix = trie.exactIds(query, ids, EXACT_CANDIDATES)
        val typedId = trie.idOf(query)
        // Fuzzy corrections are searched even when the typed letters are a valid prefix: corpora
        // contain misspellings («пожалуста», «зделать»), and most typos of a long word are still
        // the prefix of some rare word. Short prefixes stay exact-only to keep the panel calm.
        if (!hasExactPrefix || query.length >= MIN_FUZZY_WITH_PREFIX) {
            trie.fuzzyIds(query, costs, ids)
        }
        // Where exactly each letter was tapped. A tap on the border between two keys also looks up
        // the completions of its other reading, so «ло|по» both get a chance.
        val spatial = if (touch != null && taps != null && taps.size == query.length) taps else null
        if (spatial != null && touch != null) {
            for (variant in tapVariants(query, spatial, touch)) {
                trie.exactIds(variant, ids, VARIANT_CANDIDATES)
            }
        }
        // Words that usually follow the previous word join the pool even when they are not among
        // the most frequent completions of the prefix.
        bigramNext?.forEach { next ->
            if (next.word.startsWith(query)) {
                val id = trie.idOf(next.word)
                if (id >= 0) ids.add(id)
            }
        }
        userNext?.forEach { (key, _) ->
            if (key.startsWith(query)) {
                val id = trie.idOf(key)
                if (id >= 0) ids.add(id)
            }
        }

        val rowA = IntArray(MAX_WORD_LENGTH + 1)
        val rowB = IntArray(MAX_WORD_LENGTH + 1)
        val rowC = IntArray(MAX_WORD_LENGTH + 1)

        // First pass: typo cost and bigram count for every candidate.
        val costOf = IntArray(ids.size)
        val bigramOf = IntArray(ids.size)
        var minCost = Int.MAX_VALUE
        var position = 0
        for (id in ids) {
            val key = if (russianLayout) foldYo(words[id]) else words[id]
            val cost = if (key.startsWith(query)) 0 else prefixCost(query, key, costs, rowA, rowB, rowC)
            costOf[position] = cost
            val count = bigramCount(bigramNext, key)
            bigramOf[position] = count
            if (cost < minCost) minCost = cost
            position++
        }
        // The bigram bonus is scaled by the strongest pair among the plausible candidates. Noise
        // from fuzzy candidates at a higher edit cost must not dilute it.
        var maxBigram = 0
        for (index in costOf.indices) {
            if (costOf[index] <= minCost + 1 && bigramOf[index] > maxBigram) {
                maxBigram = bigramOf[index]
            }
        }
        val maxCost = maxCostFor(query.length)
        // A typed string that is itself a dictionary word is probably intended; a correction has
        // to be clearly more likely than the word as typed to be offered above completions.
        val typedPenalty = if (typedId >= 0) {
            KNOWN_TYPED_PENALTY + 0.5f * logFrequencies[typedId]
        } else {
            0f
        }

        val scored = ArrayList<Scored>(ids.size + 8)
        val knownKeys = HashSet<String>(ids.size + 8)
        position = 0
        for (id in ids) {
            val word = words[id]
            val cost = costOf[position]
            val bigram = bigramOf[position]
            position++
            if (cost > maxCost) continue
            // Keep the panel precise: once a cheap correction exists, candidates another full
            // edit step away are noise rather than suggestions. Exact completions always stay.
            if (cost > 0 && cost > minCost + 2) continue
            val display = displayWord(word, russianLayout)
            val exactTyped = word.equals(prefix, ignoreCase = true)
            // A suggestion that repeats the typed spelling exactly adds nothing, unless the
            // display form is different: a fully typed «оренбург» should still offer «Оренбург».
            // The ё twin of the typed word is different text and stays: «елка» -> «ёлка».
            if (exactTyped && display == word) continue
            val key = if (russianLayout) foldYo(word) else word
            if (!knownKeys.add(key)) continue
            val spatialPenalty = if (spatial != null && touch != null && cost > 0) {
                substitutionPenalty(query, key, spatial, touch)
            } else {
                null
            }
            var score = logFrequencies[id] -
                (spatialPenalty ?: COST_PENALTY[min(cost, COST_PENALTY.lastIndex)])
            if (exactTyped) score += EXACT_PROPER_BONUS
            if (cost > 0) {
                score -= typedPenalty * 0.5f
                // A correction for a word that was typed in full should be about as long as what
                // was typed; long completions of a fuzzy prefix are guesses.
                val extra = key.length - query.length - 1
                if (extra > 0) score -= FUZZY_EXTENSION_PENALTY * extra
            }
            // The first letter is a strong anchor: «привет» is a far better correction for
            // «превет» than the much closer by keys but unrelated «креветки».
            if (key.firstOrNull() != query.firstOrNull()) score -= FIRST_LETTER_PENALTY
            score += personalBoost(key)
            if (cost <= minCost + 1 && bigram > 0 && maxBigram > 0) {
                score += BIGRAM_WEIGHT * ln(1f + bigram) / ln(1f + maxBigram)
            }
            score += userBigramBoost(userNext, key)
            if (russianLayout && word.indexOf('ё') >= 0) score += YO_BONUS
            scored.add(Scored(word, score, frequencies[id], cost == 0))
        }

        addUserCandidates(query, prefix, russianLayout, bigramNext, maxBigram, userNext, knownKeys, scored)
        scored.sortWith(
            compareByDescending<Scored> { it.score }
                .thenByDescending { it.frequency }
                .thenBy { it.word }
        )
        return scored
    }

    /**
     * Next-word prediction after a finished word and a space: the most likely followers of
     * [previousWord] from the shipped bigram table and from the user's own word pairs.
     */
    suspend fun predictNext(
        previousWord: String,
        russianLayout: Boolean
    ): List<String> = withContext(Dispatchers.Default) {
        if (!ready) return@withContext emptyList()
        val previousKey = normalize(previousWord, russianLayout)
        if (previousKey.isEmpty()) return@withContext emptyList()
        val trie = if (russianLayout) russian else english
        val words = trie.words ?: return@withContext emptyList()
        val bigramNext = if (russianLayout) russianBigrams?.next(previousKey) else null
        val userNext = userBigramsFor(previousKey)
        val scores = LinkedHashMap<String, Float>()
        val display = HashMap<String, String>()
        val total = bigramNext?.sumOf { it.count } ?: 0
        if (bigramNext != null && total >= MIN_PREDICTION_EVIDENCE) {
            for (next in bigramNext) {
                if (next.count < 2 || next.word in PREDICTION_STOPLIST) continue
                val id = trie.idOf(next.word)
                display[next.word] = if (id >= 0) words[id] else next.word
                scores[next.word] = ln(next.count.toFloat() / total)
            }
        }
        if (userNext != null) {
            val userTotal = userNext.sumOf { it.second }.coerceAtLeast(1)
            for ((key, count) in userNext) {
                if (count < MIN_USER_BIGRAM_FOR_PREDICTION) continue
                val own = ln(count.toFloat() / userTotal) + USER_PREDICTION_BONUS
                scores[key] = maxOf(scores[key] ?: Float.NEGATIVE_INFINITY, own)
                if (key !in display) {
                    val id = trie.idOf(key)
                    display[key] = if (id >= 0) words[id] else userDisplay(key) ?: key
                }
            }
        }
        scores.entries
            .sortedByDescending { it.value }
            .take(SUGGESTION_LIMIT)
            .map { displayWord(display[it.key] ?: it.key, russianLayout) }
    }

    /**
     * Alternative spellings of [query] where an ambiguous tap is read as its neighbouring key.
     * At most the two most ambiguous taps are varied, which keeps the lookups to a handful.
     */
    private fun tapVariants(
        query: String,
        taps: TouchModel.TapContext,
        touch: TouchModel
    ): List<String> {
        val options = ArrayList<Pair<Int, Char>>(4)
        for (index in query.indices) {
            for (letter in touch.alternatives(taps, index, query[index])) {
                options.add(index to foldYo(letter.toString())[0])
            }
        }
        if (options.isEmpty()) return emptyList()
        val chosen = options.sortedBy { (index, letter) ->
            touch.substitutionPenalty(taps, index, query[index], letter)
        }.take(MAX_TAP_VARIANTS)
        val result = ArrayList<String>(chosen.size + 1)
        for ((index, letter) in chosen) {
            val chars = query.toCharArray()
            chars[index] = letter
            result.add(String(chars))
        }
        if (chosen.size >= 2 && chosen[0].first != chosen[1].first) {
            val chars = query.toCharArray()
            chars[chosen[0].first] = chosen[0].second
            chars[chosen[1].first] = chosen[1].second
            result.add(String(chars))
        }
        return result
    }

    /**
     * Spatial cost of reading the typed letters as the prefix of [key] when the two differ only
     * by substitutions; null when insertions/deletions are needed (the edit-distance penalty then
     * applies as before).
     */
    private fun substitutionPenalty(
        query: String,
        key: String,
        taps: TouchModel.TapContext,
        touch: TouchModel
    ): Float? {
        if (key.length < query.length) return null
        var penalty = 0f
        var substitutions = 0
        for (index in query.indices) {
            val typed = query[index]
            val wanted = key[index]
            if (typed == wanted) continue
            substitutions++
            if (substitutions > MAX_SPATIAL_SUBSTITUTIONS) return null
            penalty += touch.substitutionPenalty(taps, index, typed, wanted)
        }
        return if (substitutions == 0) null else penalty
    }

    /**
     * Probability of each letter being the next one after [prefix]: the mass of the most frequent
     * word below each child of the prefix node. Null when the prefix is not in the dictionary,
     * so an unknown word (a name, a password) is never steered.
     */
    fun nextLetterPrior(prefix: String, russianLayout: Boolean): Map<Char, Float>? {
        if (!ready) return null
        val trie = if (russianLayout) russian else english
        return trie.childMass(normalize(prefix, russianLayout))
    }

    /** User words that complete the prefix; they are not part of the shipped trie. */
    private fun addUserCandidates(
        query: String,
        prefix: String,
        russianLayout: Boolean,
        bigramNext: Array<BigramTable.Next>?,
        maxBigram: Int,
        userNext: List<Pair<String, Int>>?,
        knownKeys: MutableSet<String>,
        out: MutableList<Scored>
    ) {
        val candidates = ArrayList<UserWord>(16)
        synchronized(userLock) {
            for (entry in userEntries.values) {
                if (!sameScript(entry.word, russianLayout)) continue
                if (!entry.key.startsWith(query)) continue
                candidates.add(UserWord(entry.word, entry.key, entry.typed, entry.selected))
            }
        }
        for (candidate in candidates) {
            if (candidate.key == query && candidate.word.equals(prefix, ignoreCase = true)) continue
            if (knownKeys.contains(candidate.key)) continue
            var score = USER_BASE_ZIPF +
                0.6f * ln(1f + candidate.typed) +
                0.7f * ln(1f + candidate.selected)
            val bigram = bigramCount(bigramNext, candidate.key)
            if (bigram > 0 && maxBigram > 0) {
                score += BIGRAM_WEIGHT * ln(1f + bigram) / ln(1f + maxBigram)
            }
            score += userBigramBoost(userNext, candidate.key)
            out.add(Scored(candidate.word, score, 0, true))
        }
    }

    private fun bigramCount(next: Array<BigramTable.Next>?, key: String): Int {
        if (next == null) return 0
        for (item in next) if (item.word == key) return item.count
        return 0
    }

    /** The user's own followers of [previousKey], most frequent first; null when none. */
    private fun userBigramsFor(previousKey: String): List<Pair<String, Int>>? =
        synchronized(userLock) {
            val next = userBigrams[previousKey] ?: return@synchronized null
            if (next.isEmpty()) null else next.entries
                .sortedByDescending { it.value }
                .map { it.key to it.value }
        }

    /** Context boost for a pair the user has written before («я тебе» -> «позвоню»). */
    private fun userBigramBoost(userNext: List<Pair<String, Int>>?, key: String): Float {
        if (userNext == null) return 0f
        for ((word, count) in userNext) {
            if (word == key) return min(MAX_USER_BIGRAM_BOOST, USER_BIGRAM_WEIGHT * ln(1f + count))
        }
        return 0f
    }

    private fun userDisplay(key: String): String? = synchronized(userLock) { userEntries[key]?.word }

    /** Typo budget by query length: short prefixes allow one cheap slip, long words two edits. */
    private fun maxCostFor(length: Int): Int = when {
        length <= 3 -> 2
        length <= 5 -> 3
        else -> MAX_COST
    }

    private fun personalBoost(key: String): Float = synchronized(userLock) {
        val entry = userEntries[key] ?: return@synchronized 0f
        min(
            MAX_PERSONAL_BOOST,
            0.12f * ln(1f + entry.selected) + 0.02f * ln(1f + entry.typed)
        )
    }

    /**
     * Weighted edit distance between [query] and the closest prefix of [word]. Substituting a
     * physical neighbour on the active layout costs less than an arbitrary substitution, and
     * adjacent transpositions are cheap.
     */
    private fun prefixCost(
        query: String,
        word: String,
        costs: LayoutCosts,
        rowA: IntArray,
        rowB: IntArray,
        rowC: IntArray
    ): Int {
        val n = query.length
        val m = min(word.length, rowA.size - 1)
        val rows = arrayOf(rowA, rowB, rowC)
        val first = rows[0]
        for (j in 0..n) first[j] = j * INDEL_COST
        var best = Int.MAX_VALUE
        for (i in 1..m) {
            val current = rows[i % 3]
            val previous = rows[(i - 1) % 3]
            val beforePrevious = rows[(i - 2 + 3) % 3]
            current[0] = i * INDEL_COST
            for (j in 1..n) {
                val queryChar = query[j - 1]
                val wordChar = word[i - 1]
                val substitution = if (wordChar == queryChar) {
                    0
                } else {
                    costs.substitution(queryChar, wordChar)
                }
                var value = min(
                    min(previous[j] + INDEL_COST, current[j - 1] + INDEL_COST),
                    previous[j - 1] + substitution
                )
                if (i >= 2 && j >= 2 &&
                    word[i - 1] == query[j - 2] && word[i - 2] == query[j - 1]
                ) {
                    value = min(value, beforePrevious[j - 2] + TRANSPOSE_COST)
                }
                current[j] = value
            }
            if (current[n] < best) best = current[n]
        }
        return best
    }

    private fun loadAsset(asset: String, trie: CompactTrie, russianLayout: Boolean) {
        context.assets.open(asset).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val split = line.lastIndexOf('\t')
                if (split <= 0 || split == line.lastIndex) return@forEach
                val frequency = line.substring(split + 1).toIntOrNull() ?: return@forEach
                if (frequency <= 0) return@forEach
                val word = line.substring(0, split).lowercase(Locale.ROOT)
                if (word.length > MAX_WORD_LENGTH) return@forEach
                val path = if (russianLayout) foldYo(word) else word
                trie.add(word, path, frequency)
            }
        }
        trie.freeze()
    }

    /**
     * Reads the curated proper-noun display table. Keys are lowercase (ё-folded) spellings; the
     * value is the form to show, so compound names such as «Санкт-Петербург» keep their internal
     * capitalisation.
     */
    private fun loadProperNouns(asset: String): Map<String, String> = try {
        context.assets.open(asset).bufferedReader(Charsets.UTF_8).useLines { lines ->
            val result = HashMap<String, String>(1024)
            lines.forEach { line ->
                val split = line.indexOf('\t')
                if (split <= 0 || split == line.lastIndex) return@forEach
                val key = foldYo(line.substring(0, split).lowercase(Locale.ROOT))
                val display = line.substring(split + 1)
                if (key.isNotEmpty() && display.isNotEmpty()) result[key] = display
            }
            result
        }
    } catch (e: Exception) {
        Log.w(TAG, "proper noun table unavailable", e)
        emptyMap()
    }

    private fun loadBigrams(asset: String): BigramTable? = try {
        context.assets.open(asset).bufferedReader(Charsets.UTF_8).useLines { lines ->
            val grouped = HashMap<String, ArrayList<BigramTable.Next>>(32_768)
            // The table repeats the same few thousand words hundreds of thousands of times; one
            // shared String per word keeps the loaded table to a few megabytes.
            val pool = HashMap<String, String>(65_536)
            lines.forEach { line ->
                val first = line.indexOf('\t')
                val second = if (first > 0) line.indexOf('\t', first + 1) else -1
                if (first <= 0 || second <= first + 1) return@forEach
                val count = line.substring(second + 1).trim().toIntOrNull() ?: return@forEach
                if (count <= 0) return@forEach
                val previous = line.substring(0, first).let { pool.getOrPut(it) { it } }
                val next = line.substring(first + 1, second).let { pool.getOrPut(it) { it } }
                grouped.getOrPut(previous) { ArrayList(16) }.add(BigramTable.Next(next, count))
            }
            val table = HashMap<String, Array<BigramTable.Next>>(grouped.size * 2)
            for ((previous, next) in grouped) {
                next.sortWith(
                    compareByDescending<BigramTable.Next> { it.count }.thenBy { it.word }
                )
                table[previous] = if (next.size > MAX_BIGRAM_NEXT) {
                    next.subList(0, MAX_BIGRAM_NEXT).toTypedArray()
                } else {
                    next.toTypedArray()
                }
            }
            BigramTable(table)
        }
    } catch (e: Exception) {
        Log.w(TAG, "bigram table unavailable", e)
        null
    }

    private fun readUserBigrams() {
        if (!userBigramFile.exists()) return
        try {
            userBigramFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size < 3) return@forEach
                    val count = parts[2].toIntOrNull() ?: return@forEach
                    if (count <= 0 || parts[0].isEmpty() || parts[1].isEmpty()) return@forEach
                    synchronized(userLock) {
                        userBigrams.getOrPut(parts[0]) { HashMap(4) }[parts[1]] = count
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "personal word pairs read failed", e)
        }
    }

    private fun writeUserBigrams() {
        if (!userBigramDirty) return
        val snapshot = synchronized(userLock) {
            val all = ArrayList<Triple<String, String, Int>>()
            for ((previous, followers) in userBigrams) {
                for ((next, count) in followers) all.add(Triple(previous, next, count))
            }
            all.sortWith(compareByDescending<Triple<String, String, Int>> { it.third }
                .thenBy { it.first }.thenBy { it.second })
            all.take(MAX_USER_BIGRAMS)
        }
        synchronized(userWriteLock) {
            try {
                userBigramFile.parentFile?.mkdirs()
                userBigramFile.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for ((previous, next, count) in snapshot) {
                        writer.write(previous)
                        writer.write("\t")
                        writer.write(next)
                        writer.write("\t")
                        writer.write(count.toString())
                        writer.write("\n")
                    }
                }
                userBigramDirty = false
            } catch (e: Exception) {
                Log.w(TAG, "personal word pairs write failed", e)
            }
        }
    }

    private fun readUserWords() {
        if (userLoadStarted) return
        userLoadStarted = true
        readUserBigrams()
        if (!userFile.exists()) return
        try {
            userFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size < 3) return@forEach
                    val display = sanitize(parts[0]) ?: return@forEach
                    val typedCount = parts[1].toIntOrNull() ?: 0
                    val selectedCount = parts[2].toIntOrNull() ?: 0
                    if (typedCount <= 0 && selectedCount <= 0) return@forEach
                    val key = foldYo(display)
                    synchronized(userLock) {
                        val entry = userEntries.getOrPut(key) { UserEntry(display, key) }
                        entry.typed += typedCount
                        entry.selected += selectedCount
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "personal dictionary read failed", e)
        }
    }

    private fun scheduleUserSave() {
        userSaveJob?.cancel()
        userSaveJob = scope.launch(Dispatchers.IO) {
            delay(USER_SAVE_DELAY_MILLIS)
            writeUserWords()
        }
    }

    private fun writeUserWords() {
        writeUserBigrams()
        if (!userDirty) return
        val snapshot = synchronized(userLock) {
            userEntries.values
                .sortedWith(
                    compareByDescending<UserEntry> { it.typed + it.selected }
                        .thenBy { it.word }
                )
                .take(MAX_USER_WORDS)
                .map { Triple(it.word, it.typed, it.selected) }
        }
        synchronized(userWriteLock) {
            try {
                userFile.parentFile?.mkdirs()
                userFile.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for ((word, typed, selected) in snapshot) {
                        writer.write(word)
                        writer.write("\t")
                        writer.write(typed.toString())
                        writer.write("\t")
                        writer.write(selected.toString())
                        writer.write("\n")
                    }
                }
                userDirty = false
            } catch (e: Exception) {
                Log.w(TAG, "personal dictionary write failed", e)
            }
        }
    }

    /** Lowercase, letter-only word or null when it is not worth learning. */
    private fun sanitize(word: String): String? {
        val value = word.trim().lowercase(Locale.ROOT)
        if (value.length < 2 || value.length > MAX_WORD_LENGTH) return null
        for (letter in value) if (!letter.isLetter()) return null
        return value
    }

    /** The engine stores Cyrillic and Latin words; each layout only sees its own script. */
    private fun sameScript(word: String, russianLayout: Boolean): Boolean {
        val letter = word.firstOrNull() ?: return false
        val cyrillic = letter.code in 0x0400..0x04FF
        return if (russianLayout) cyrillic else !cyrillic
    }

    private fun normalize(word: String, russianLayout: Boolean): String {
        val lower = word.lowercase(Locale.ROOT)
        return if (russianLayout) foldYo(lower) else lower
    }

    private fun foldYo(word: String): String = word.replace('ё', 'е')

    private data class Scored(
        val word: String,
        val score: Float,
        val frequency: Int,
        /** True for a completion of the typed letters, false for a typo correction. */
        val exact: Boolean
    )

    private class BigramTable(private val map: HashMap<String, Array<Next>>) {
        class Next(val word: String, val count: Int)

        val size: Int get() = map.size

        fun next(previous: String): Array<Next>? = map[previous]
    }

    /**
     * Physical key adjacency converted into integer substitution costs. The DP works on integers
     * for speed: an adjacent-key typo costs 1, any other substitution 2, an insertion/deletion 2,
     * and a transposition 1.
     */
    private class LayoutCosts(
        neighbours: Map<Char, String>,
        soundAlike: List<String> = emptyList()
    ) {
        private val positionOf = IntArray(CHAR_INDEX_SIZE) { -1 }
        private val letterCount: Int
        private val adjacent: BooleanArray

        init {
            val letters = LinkedHashSet<Char>()
            for ((letter, neighboursOfLetter) in neighbours) {
                letters.add(letter)
                for (neighbour in neighboursOfLetter) letters.add(neighbour)
            }
            for ((position, letter) in letters.withIndex()) {
                if (letter.code < CHAR_INDEX_SIZE) positionOf[letter.code] = position
            }
            letterCount = letters.size
            adjacent = BooleanArray(letterCount * letterCount)
            for ((letter, neighboursOfLetter) in neighbours) {
                for (neighbour in neighboursOfLetter) {
                    mark(letter, neighbour)
                    mark(neighbour, letter)
                }
            }
            // Spelling errors that come from pronunciation rather than from the finger: unstressed
            // vowels (молоко/малако, извини/извени) and paired consonants (сделать/зделать) cost
            // the same as hitting a neighbouring key.
            for (pair in soundAlike) {
                mark(pair[0], pair[1])
                mark(pair[1], pair[0])
            }
        }

        fun substitution(a: Char, b: Char): Int {
            if (a == b) return 0
            val first = if (a.code < CHAR_INDEX_SIZE) positionOf[a.code] else -1
            val second = if (b.code < CHAR_INDEX_SIZE) positionOf[b.code] else -1
            if (first < 0 || second < 0) return SUBSTITUTE_COST
            return if (adjacent[first * letterCount + second]) ADJACENT_COST else SUBSTITUTE_COST
        }

        private fun mark(a: Char, b: Char) {
            val first = if (a.code < CHAR_INDEX_SIZE) positionOf[a.code] else -1
            val second = if (b.code < CHAR_INDEX_SIZE) positionOf[b.code] else -1
            if (first < 0 || second < 0) return
            adjacent[first * letterCount + second] = true
        }
    }

    private class CompactTrie {
        private var chars = CharArray(INITIAL_NODES)
        private var firstChild = IntArray(INITIAL_NODES) { -1 }
        private var nextSibling = IntArray(INITIAL_NODES) { -1 }
        private var top1 = IntArray(INITIAL_NODES) { -1 }
        private var top2 = IntArray(INITIAL_NODES) { -1 }
        private var top3 = IntArray(INITIAL_NODES) { -1 }
        /** Id of the word that ends at the node (the most frequent one for ё twins), or -1. */
        private var terminal = IntArray(INITIAL_NODES) { -1 }
        private var nodes = 1

        private var pendingWords: ArrayList<String>? = ArrayList(1024)
        private var pendingFrequencies: ArrayList<Int>? = ArrayList(1024)
        private var wordCount = 0

        var words: Array<String>? = null
            private set
        var frequencies: IntArray? = null
            private set
        var logFrequencies: FloatArray? = null
            private set

        val size: Int get() = wordCount

        fun add(word: String, path: String, frequency: Int) {
            val pending = pendingWords ?: return
            val pendingFrequency = pendingFrequencies ?: return
            val id = wordCount++
            pending.add(word)
            pendingFrequency.add(frequency)

            var node = 0
            offer(node, id, frequency)
            for (letter in path) {
                var child = firstChild[node]
                while (child != -1 && chars[child] != letter) child = nextSibling[child]
                if (child == -1) {
                    child = newNode(letter)
                    nextSibling[child] = firstChild[node]
                    firstChild[node] = child
                }
                node = child
                offer(node, id, frequency)
            }
            val existing = terminal[node]
            if (existing == -1 || frequency > frequencyOf(existing)) terminal[node] = id
        }

        /** Publishes the built arrays and drops the temporary builders. */
        fun freeze() {
            val pending = pendingWords ?: return
            val pendingFrequency = pendingFrequencies ?: return
            val publishedWords = pending.toTypedArray()
            val publishedFrequencies = pendingFrequency.toIntArray()
            words = publishedWords
            frequencies = publishedFrequencies
            logFrequencies = FloatArray(publishedFrequencies.size) {
                log10(publishedFrequencies[it].toDouble()).toFloat()
            }
            pendingWords = null
            pendingFrequencies = null

            chars = chars.copyOf(nodes)
            firstChild = firstChild.copyOf(nodes)
            nextSibling = nextSibling.copyOf(nodes)
            top1 = top1.copyOf(nodes)
            top2 = top2.copyOf(nodes)
            top3 = top3.copyOf(nodes)
            terminal = terminal.copyOf(nodes)
        }

        /** Exact word lookup (the path is already ё-folded for Russian). */
        fun contains(path: String): Boolean {
            val node = find(path) ?: return false
            return terminal[node] >= 0
        }

        /** Relative frequency of each next letter below [prefix], or null for an unknown prefix. */
        fun childMass(prefix: String): Map<Char, Float>? {
            val node = find(prefix) ?: return null
            val freq = frequencies ?: return null
            val result = HashMap<Char, Float>(16)
            var total = 0f
            var child = firstChild[node]
            while (child != -1) {
                val top = top1[child]
                if (top >= 0) {
                    val mass = freq[top].toFloat()
                    result[chars[child]] = mass
                    total += mass
                }
                child = nextSibling[child]
            }
            if (total <= 0f) return null
            for (entry in result.entries) entry.setValue(entry.value / total)
            return result
        }

        /** Id of the dictionary word spelled [path] (ё-folded for Russian), or -1. */
        fun idOf(path: String): Int {
            val node = find(path) ?: return -1
            return terminal[node]
        }

        fun toSwipeLexicon(russian: Boolean): SwipeLexicon {
            val allWords = words ?: emptyArray()
            val allFrequencies = frequencies ?: IntArray(0)
            return SwipeLexicon.build(allWords, allFrequencies, russian)
        }

        /**
         * Adds roughly the [limit] most frequent words of the subtree rooted at the prefix. Every
         * node knows the top three words below it, so a best-first walk ordered by those words
         * reaches the frequent completions after a few dozen nodes. A deep candidate list is what
         * lets the previous word and the personal dictionary promote a less frequent form
         * («на рабо» -> «работе») that is not among the three globally most frequent ones.
         */
        fun exactIds(prefix: String, out: MutableCollection<Int>, limit: Int): Boolean {
            val start = find(prefix) ?: return false
            val freq = frequencies ?: return true
            val queue = java.util.PriorityQueue<Int>(32) { a, b ->
                freq[top1[b]].compareTo(freq[top1[a]])
            }
            queue.add(start)
            var visited = 0
            val target = out.size + limit
            while (queue.isNotEmpty() && out.size < target && visited < MAX_EXACT_NODES) {
                val node = queue.poll()
                visited++
                appendTop(node, out)
                var child = firstChild[node]
                while (child != -1) {
                    if (top1[child] >= 0) queue.add(child)
                    child = nextSibling[child]
                }
            }
            return true
        }

        /**
         * Adds the top words of every trie node whose path is within [MAX_COST] of the query.
         * The DP row for each node is computed once and pruned when no continuation can recover.
         */
        fun fuzzyIds(query: String, costs: LayoutCosts, out: MutableCollection<Int>) {
            val length = query.length
            if (length < MIN_FUZZY_LENGTH) return
            val maxDepth = min(MAX_WORD_LENGTH, length + MAX_COST / INDEL_COST)
            val rows = Array(maxDepth + 1) { IntArray(length + 1) }
            val root = rows[0]
            for (j in 0..length) root[j] = j * INDEL_COST
            walk(0, 0, '\u0000', rows, query, costs, maxDepth, out)
        }

        private fun walk(
            node: Int,
            depth: Int,
            previousChar: Char,
            rows: Array<IntArray>,
            query: String,
            costs: LayoutCosts,
            maxDepth: Int,
            out: MutableCollection<Int>
        ) {
            var child = firstChild[node]
            while (child != -1) {
                val letter = chars[child]
                val newDepth = depth + 1
                val row = rows[depth]
                val newRow = rows[newDepth]
                newRow[0] = row[0] + INDEL_COST
                var rowMinimum = newRow[0]
                val previousRow = if (depth >= 1) rows[depth - 1] else null
                for (j in 1..query.length) {
                    val queryChar = query[j - 1]
                    val substitution = if (queryChar == letter) {
                        0
                    } else {
                        costs.substitution(queryChar, letter)
                    }
                    var value = min(
                        min(row[j] + INDEL_COST, newRow[j - 1] + INDEL_COST),
                        row[j - 1] + substitution
                    )
                    if (depth >= 1 && j >= 2 && queryChar == previousChar && query[j - 2] == letter) {
                        val transposed = previousRow?.get(j - 2) ?: Int.MAX_VALUE
                        value = min(value, transposed + TRANSPOSE_COST)
                    }
                    newRow[j] = value
                    if (value < rowMinimum) rowMinimum = value
                }
                if (newDepth >= query.length - MAX_EXTRA_SHORT &&
                    newRow[query.length] <= MAX_COST
                ) {
                    appendTop(child, out)
                }
                if (rowMinimum <= MAX_COST && newDepth < maxDepth) {
                    walk(child, newDepth, letter, rows, query, costs, maxDepth, out)
                }
                child = nextSibling[child]
            }
        }

        private fun appendTop(node: Int, out: MutableCollection<Int>) {
            if (top1[node] >= 0) out.add(top1[node])
            if (top2[node] >= 0) out.add(top2[node])
            if (top3[node] >= 0) out.add(top3[node])
        }

        private fun find(prefix: String): Int? {
            var node = 0
            for (letter in prefix) {
                var child = firstChild[node]
                while (child != -1 && chars[child] != letter) child = nextSibling[child]
                if (child == -1) return null
                node = child
            }
            return node
        }

        private fun offer(node: Int, id: Int, frequency: Int) {
            val current1 = top1[node]
            if (current1 == -1 || frequency > frequencyOf(current1)) {
                top3[node] = top2[node]
                top2[node] = top1[node]
                top1[node] = id
                return
            }
            val current2 = top2[node]
            if (current2 == -1 || frequency > frequencyOf(current2)) {
                top3[node] = top2[node]
                top2[node] = id
                return
            }
            val current3 = top3[node]
            if (current3 == -1 || frequency > frequencyOf(current3)) top3[node] = id
        }

        private fun frequencyOf(id: Int): Int = pendingFrequencies?.get(id) ?: 0

        private fun newNode(letter: Char): Int {
            if (nodes == chars.size) grow()
            val index = nodes++
            chars[index] = letter
            firstChild[index] = -1
            nextSibling[index] = -1
            top1[index] = -1
            top2[index] = -1
            top3[index] = -1
            terminal[index] = -1
            return index
        }

        private fun grow() {
            val size = chars.size * 2
            chars = chars.copyOf(size)
            firstChild = firstChild.copyOf(size)
            nextSibling = nextSibling.copyOf(size)
            top1 = top1.copyOf(size)
            top2 = top2.copyOf(size)
            top3 = top3.copyOf(size)
            terminal = terminal.copyOf(size)
        }

        private companion object {
            const val INITIAL_NODES = 16_384
            const val MAX_EXACT_NODES = 96
        }
    }

    private companion object {
        const val TAG = "VoiceBoard/T9"
        const val RU_ASSET = "ru_dict.tsv"
        const val EN_ASSET = "en_dict.tsv"
        const val RU_BIGRAMS = "ru_bigrams.tsv"
        const val RU_PROPER = "ru_proper.tsv"
        const val USER_WORDS = "user_words.tsv"
        const val MAX_PREFIX = 24
        const val MAX_WORD_LENGTH = 32
        const val MAX_USER_WORDS = 2000
        const val MAX_BIGRAM_NEXT = 240
        const val SUGGESTION_LIMIT = 3
        const val MAX_PERSONAL_BOOST = 1.3f
        const val USER_BASE_ZIPF = 3.2f
        const val BIGRAM_WEIGHT = 0.7f
        const val YO_BONUS = 0.02f
        const val FIRST_LETTER_PENALTY = 1.2f
        const val EXACT_PROPER_BONUS = 1.5f
        const val USER_SAVE_DELAY_MILLIS = 700L

        const val MAX_COST = 4
        const val EXACT_CANDIDATES = 24
        const val AUTOCORRECT_MIN_LENGTH = 3
        const val AUTOCORRECT_KNOWN_MAX_LOG = 3.1f
        const val AUTOCORRECT_KNOWN_MARGIN = 2.5f
        const val AUTOCORRECT_SHORT_BUDGET = 2
        const val AUTOCORRECT_BUDGET = 4
        const val AUTOCORRECT_MIN_SCORE = 2.5f
        const val AUTOCORRECT_MARGIN = 0.8f
        const val AUTOCORRECT_POOL = 12
        const val AUTOCORRECT_SHORT_LENGTH = 4
        const val AUTOCORRECT_DISTANCE_WEIGHT = 0.4f
        const val VARIANT_CANDIDATES = 8
        const val MAX_TAP_VARIANTS = 3
        const val MAX_SPATIAL_SUBSTITUTIONS = 2
        const val MIN_FUZZY_WITH_PREFIX = 4
        const val KNOWN_TYPED_PENALTY = 0.4f
        const val FUZZY_EXTENSION_PENALTY = 0.35f
        const val MAX_USER_BIGRAMS = 5000
        const val USER_BIGRAM_WEIGHT = 1.0f
        const val MAX_USER_BIGRAM_BOOST = 2.2f
        const val MIN_PREDICTION_EVIDENCE = 8
        const val MIN_USER_BIGRAM_FOR_PREDICTION = 2
        const val USER_PREDICTION_BONUS = 0.7f
        const val MAX_EXTRA_SHORT = 2
        const val MIN_FUZZY_LENGTH = 2
        const val INDEL_COST = 2
        const val SUBSTITUTE_COST = 2
        const val ADJACENT_COST = 1
        const val TRANSPOSE_COST = 1
        const val CHAR_INDEX_SIZE = 0x0500

        val COST_PENALTY = floatArrayOf(0f, 1.1f, 2.0f, 2.8f, 3.4f)

        /**
         * The shipped pairs come from Tatoeba, whose example sentences are full of «Том», «Мэри»
         * and «Бостон». Those stay usable for reranking typed prefixes, but are never offered as
         * an unprompted next word.
         */
        val PREDICTION_STOPLIST = setOf(
            "том", "тома", "тому", "томом", "томе", "мэри", "бостон", "бостоне", "бостона",
            "бостоном", "джон", "джона", "джону"
        )

        /** Letter pairs Russian writers confuse by ear: unstressed vowels, voiced/voiceless. */
        val RU_SOUND_ALIKE = listOf(
            "оа", "еи", "ия", "ея", "иы", "еэ", "шщ",
            "дт", "зс", "бп", "гк", "вф", "жш"
        )

        /** Physical neighbours on ЙЦУКЕН; the last row is offset one column to the right. */
        val RU_NEIGHBOURS = mapOf(
            'а' to "укевпчсм", 'б' to "лджью", 'в' to "цукыаячс", 'г' to "ншрол",
            'д' to "шщзлжьбю", 'е' to "кнапрё", 'ё' to "кнапр", 'ж' to "щзхдэбю",
            'з' to "щхджэ", 'и' to "промт", 'й' to "цфы", 'к' to "уевап",
            'л' to "гшщодтьб", 'м' to "апрси", 'н' to "егпро", 'о' to "нгшрлить",
            'п' to "кенарсми", 'р' to "енгпомит", 'с' to "вапчм", 'т' to "ролиь",
            'у' to "цкыва", 'ф' to "йцыя", 'х' to "зжэ", 'ц' to "йуфыв",
            'ч' to "ываяс", 'ш' to "гщолд", 'щ' to "шзлдж", 'ъ' to "ь",
            'ы' to "йцуфвяч", 'ь' to "олдтбъ", 'э' to "зхжю", 'ю' to "джэб",
            'я' to "фывч"
        )

        val EN_NEIGHBOURS = mapOf(
            'q' to "wa", 'w' to "qeas", 'e' to "wrsd", 'r' to "etdf", 't' to "ryfg",
            'y' to "tugh", 'u' to "yihj", 'i' to "uojk", 'o' to "ipkl", 'p' to "ol",
            'a' to "qwsz", 's' to "awedxz", 'd' to "serfcx", 'f' to "drtgvc",
            'g' to "ftyhbv", 'h' to "gyujnb", 'j' to "huikmn", 'k' to "jiolm",
            'l' to "kop", 'z' to "asx", 'x' to "zsdc", 'c' to "xdfv", 'v' to "cfgb",
            'b' to "vghn", 'n' to "bhjm", 'm' to "njk"
        )
    }
}
