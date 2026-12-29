package com.zachgrosser.wiki

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// Hit counts and suggestions are what Wikipedia really answered in December 2026.
class ForgivingSearchTest {

    private val asked = mutableListOf<String>()

    private fun hits(total: Int, vararg titles: String, suggestion: String? = null, rewrittenTo: String? = null) =
        FullTextResults(titles.map { SearchResult(it) }, total, suggestion, rewrittenTo)

    private fun search(
        query: String,
        fullText: Map<String, FullTextResults>,
        titles: List<String> = emptyList(),
    ) = runBlocking {
        forgivingSearch(
            query,
            fullText = { asked += it; fullText[it] ?: throw IOException("offline") },
            titles = { asked += "title:$it"; titles.map { title -> SearchResult(title) } },
        )
    }

    private fun SearchResults.titles() = results.map { it.title }

    @Test
    fun `a typo with only stray hits is corrected`() {
        val found = search(
            "light phoen",
            mapOf(
                "light phoen" to hits(8, "Isan language", "Persephone", suggestion = "light phone"),
                "light phone" to hits(23682, "Light Phone", "Light Phone III"),
            ),
        )
        assertEquals(listOf("Light Phone", "Light Phone III"), found.titles())
        assertEquals("light phone", found.correctedTo)
        assertTrue(found.canSearchAsTyped)
    }

    @Test
    fun `names that are spelled right are left alone`() {
        val names = mapOf(
            "Lorde" to hits(2714, "Lorde", "Audre Lorde", suggestion = "lord"),
            "Bjork" to hits(6586, "Björk", "Björk (name)", suggestion = "bjorn"),
            "MeshCore" to hits(1897, "MeshCore", suggestion = "mesh core"),
        )
        for ((name, result) in names) {
            assertEquals(SearchResults(result.results), search(name, mapOf(name to result)), name)
        }
        assertEquals(names.keys.toList(), asked) // one request each
    }

    @Test
    fun `with plenty of hits the spelling is only suggested`() {
        val found = search("Van Gough", mapOf("Van Gough" to hits(3336, "Vincent van Gogh", "Mike Dirnt", suggestion = "van gogh")))
        assertEquals("van gogh", found.didYouMean)
        assertNull(found.correctedTo)
        assertEquals("Vincent van Gogh", found.titles().first())
    }

    @Test
    fun `a suggestion that finds nothing better is ignored`() {
        val found = search(
            "Lord of the Rigns",
            mapOf(
                "Lord of the Rigns" to hits(1, "The Lord of the Rings", suggestion = "lord of the ringes"),
                "lord of the ringes" to hits(2, "Something else"),
            ),
        )
        assertEquals(listOf("The Lord of the Rings"), found.titles())
        assertNull(found.correctedTo)
    }

    @Test
    fun `a correction that fails to load is still suggested`() {
        val found = search("kubrik", mapOf("kubrik" to hits(11, "Stanley Kubrick", suggestion = "kubrick")))
        assertEquals(listOf("Stanley Kubrick"), found.titles())
        assertEquals("kubrick", found.didYouMean)
    }

    @Test
    fun `Wikipedia's own corrections are shown as corrections`() {
        val found = search("Shcwarzwald", mapOf("Shcwarzwald" to hits(15042, "Schwarzwald", rewrittenTo = "schwarzwald")))
        assertEquals("schwarzwald", found.correctedTo)
        assertFalse(found.canSearchAsTyped) // there was nothing to go back to
    }

    @Test
    fun `no hits falls back to similar titles`() {
        assertEquals(listOf("Nijmegen"), search("Nijmeggen", mapOf("Nijmeggen" to hits(0)), listOf("Nijmegen")).titles())
        assertTrue(search("qzxvbn", mapOf("qzxvbn" to hits(0))).results.isEmpty())
    }

    // Answers each request in turn, and records it.
    private fun searchInTurn(
        query: String,
        vararg answers: () -> FullTextResults,
        titles: () -> List<SearchResult> = { emptyList() },
    ) = runBlocking {
        val left = answers.toMutableList()
        forgivingSearch(
            query,
            fullText = { asked += it; left.removeAt(0)() },
            titles = { asked += "title:$it"; titles() },
            pause = { asked += "pause" },
        )
    }

    private val overloaded: () -> FullTextResults = { throw SearchOverloadedException() }

    @Test
    fun `title search stands in when full-text search is overloaded`() {
        val found = searchInTurn("light phoen", overloaded, titles = { listOf(SearchResult("Light Phone")) })
        assertEquals(listOf("Light Phone"), found.titles())
        assertEquals(listOf("light phoen", "title:light phoen"), asked)
    }

    @Test
    fun `an overloaded search is tried once more when no title is similar`() {
        val query = "who invented coffee"
        assertEquals(listOf("History of coffee"), searchInTurn(query, overloaded, { hits(900, "History of coffee") }).titles())
        assertEquals(listOf(query, "title:$query", "pause", query), asked)

        assertFailsWith<SearchOverloadedException> { searchInTurn(query, overloaded, overloaded) }
        assertFailsWith<SearchOverloadedException> {
            searchInTurn(query, overloaded, overloaded, titles = { throw IOException() })
        }
    }

    @Test
    fun `an overloaded correction is tried once more, then only suggested`() {
        val typed = { hits(8, "Persephone", suggestion = "light phone") }

        val corrected = searchInTurn("light phoen", typed, overloaded, { hits(23682, "Light Phone") })
        assertEquals("light phone", corrected.correctedTo)
        assertEquals(listOf("light phoen", "light phone", "pause", "light phone"), asked)

        val suggested = searchInTurn("light phoen", typed, overloaded, overloaded)
        assertEquals("light phone", suggested.didYouMean)
        assertNull(suggested.correctedTo)
    }

    @Test
    fun `there is only one retry per search`() {
        val found = searchInTurn("light phoen", overloaded, { hits(8, "Persephone", suggestion = "light phone") }, overloaded)
        assertEquals("light phone", found.didYouMean)
        assertEquals(1, asked.count { it == "pause" })
    }

    @Test
    fun `no retry when Wikipedia asks for fewer requests`() {
        val tooMany = { throw WikipediaBusyException() }
        assertFailsWith<WikipediaBusyException> { searchInTurn("coffee", tooMany) }
        assertFailsWith<WikipediaBusyException> { searchInTurn("coffee", overloaded, titles = tooMany) }
        searchInTurn("light phoen", { hits(8, "Persephone", suggestion = "light phone") }, tooMany)
        assertFalse("pause" in asked)
    }
}
