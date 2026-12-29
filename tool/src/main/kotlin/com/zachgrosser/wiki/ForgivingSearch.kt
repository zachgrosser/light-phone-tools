package com.zachgrosser.wiki

import java.text.Normalizer
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay

// With fewer hits than this, and none of them a match, it's probably a typo.
private const val FEW_HITS = 100

private const val RETRY_AFTER_MS = 1_500L

private val COMBINING_MARKS = Regex("""\p{Mn}+""")
private val NOT_A_WORD = Regex("""[^\p{L}\p{N}]+""")

data class SearchResults(
    val results: List<SearchResult>,
    // Set when these are results for a corrected spelling.
    val correctedTo: String? = null,
    val canSearchAsTyped: Boolean = false,
    val didYouMean: String? = null,
)

internal data class FullTextResults(
    val results: List<SearchResult>,
    val totalHits: Int,
    val suggestion: String? = null,
    // Wikipedia corrects the spelling itself when there are no hits at all.
    val rewrittenTo: String? = null,
)

// Wikipedia suggests a spelling for plenty of names that are fine ("Lorde" gets "lord"), so a
// suggestion only replaces the search when the search went badly and the suggestion does better.
internal suspend fun forgivingSearch(
    query: String,
    fullText: suspend (String) -> FullTextResults,
    titles: suspend (String) -> List<SearchResult>,
    pause: suspend () -> Unit = { delay(RETRY_AFTER_MS) },
): SearchResults {
    var retried = false
    val typed = try {
        fullText(query)
    } catch (e: SearchOverloadedException) {
        // Title search is separate, and usually still up.
        val found = try {
            titles(query)
        } catch (e: WikipediaBusyException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        if (found.isNotEmpty()) return SearchResults(found)
        retried = true
        pause()
        fullText(query)
    }
    if (typed.rewrittenTo != null) return SearchResults(typed.results, correctedTo = typed.rewrittenTo)

    val suggestion = typed.suggestion
    if (suggestion != null && !typed.matches(query)) {
        if (typed.totalHits >= FEW_HITS) return SearchResults(typed.results, didYouMean = suggestion)
        val corrected = orNull {
            if (retried) fullText(suggestion) else retryIfOverloaded(pause) { fullText(suggestion) }
        } ?: return SearchResults(typed.results, didYouMean = suggestion)
        if (corrected.matches(suggestion)) {
            return SearchResults(
                results = corrected.results,
                correctedTo = suggestion,
                canSearchAsTyped = typed.results.isNotEmpty(),
            )
        }
    }
    if (typed.results.isEmpty() && suggestion == null) return SearchResults(orNull { titles(query) }.orEmpty())
    return SearchResults(typed.results)
}

internal suspend fun <T> retryIfOverloaded(
    pause: suspend () -> Unit = { delay(RETRY_AFTER_MS) },
    block: suspend () -> T,
): T = try {
    block()
} catch (e: SearchOverloadedException) {
    pause()
    block()
}

// One of the top titles has every word of the query, give or take accents.
private fun FullTextResults.matches(query: String): Boolean {
    val wanted = words(query)
    return results.take(3).any { words(it.title).containsAll(wanted) }
}

private fun words(text: String): Set<String> =
    Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")
        .split(NOT_A_WORD)
        .filterTo(mutableSetOf()) { it.isNotEmpty() }

private suspend fun <T> orNull(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}
