package com.zachgrosser.wiki

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Wikimedia's User-Agent policy asks for a name and a way to get in touch.
private val USER_AGENT = "LightPhoneWiki/${BuildConfig.VERSION_NAME} (https://${Attribution.SOURCE_CODE_URL})"

class ArticleNotFoundException(val title: String) : Exception("No article called $title")

// HTTP 429. Wikimedia asks apps to back off, so this is never retried automatically.
class WikipediaBusyException : Exception("Wikipedia asked for fewer requests")

// Wikipedia's full-text search has too much to do. Happens at busy times, whoever is asking.
class SearchOverloadedException : Exception("Wikipedia's search is overloaded")

fun errorMessage(error: Throwable, strings: UiStrings): String = when (error) {
    is WikipediaBusyException, is SearchOverloadedException -> strings.busy
    else -> strings.offline
}

object WikiApi {

    private val json = Json { ignoreUnknownKeys = true }

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 30_000
        }
        defaultRequest { header(HttpHeaders.UserAgent, USER_AGENT) }
    }

    // asTyped skips every spelling correction.
    suspend fun search(language: Language, query: String, asTyped: Boolean = false): Result<SearchResults> = apiCall {
        if (asTyped) {
            SearchResults(retryIfOverloaded { fullText(language, query, correct = false) }.results)
        } else {
            forgivingSearch(
                query,
                fullText = { fullText(language, it, correct = true) },
                titles = { similarTitles(language, it) },
            )
        }
    }

    private suspend fun fullText(language: Language, query: String, correct: Boolean): FullTextResults {
        val response = client.get("https://${language.host}/w/api.php") {
            parameter("action", "query")
            parameter("generator", "search")
            parameter("gsrsearch", query)
            parameter("gsrlimit", 20)
            parameter("gsrinfo", "totalhits|suggestion|rewrittenquery")
            parameter("gsrprop", "")
            if (correct) parameter("gsrenablerewrites", 1)
            parameter("prop", "description")
            parameter("format", "json")
            parameter("formatversion", 2)
        }
        checkStatus(response)
        val body = response.body<QueryResponse>()
        body.error?.let { apiError ->
            if (apiError.code == "cirrussearch-too-busy-error") throw SearchOverloadedException()
            error(apiError.info.ifEmpty { apiError.code })
        }
        val found = body.query ?: return FullTextResults(emptyList(), totalHits = 0)
        return FullTextResults(
            results = found.pages.sortedBy { it.index }.map { it.toResult() },
            totalHits = found.searchinfo.totalhits,
            suggestion = found.searchinfo.suggestion,
            rewrittenTo = found.searchinfo.rewrittenquery,
        )
    }

    private suspend fun similarTitles(language: Language, query: String): List<SearchResult> {
        val response = client.get("https://${language.host}/w/rest.php/v1/search/title") {
            parameter("q", query)
            parameter("limit", 10)
        }
        checkStatus(response)
        return response.body<TitleResponse>().pages.map { it.toResult() }
    }

    suspend fun fetchArticle(language: Language, title: String): Result<Article> = apiCall {
        val response = client.get("https://${language.host}/w/api.php") {
            parameter("action", "parse")
            parameter("page", title)
            parameter("prop", "text|revid")
            parameter("redirects", 1)
            parameter("disableeditsection", 1)
            parameter("disabletoc", 1)
            parameter("disablelimitreport", 1)
            parameter("format", "json")
            parameter("formatversion", 2)
        }
        checkStatus(response)
        val body = response.body<ParseResponse>()
        body.error?.let { apiError ->
            if (apiError.code == "missingtitle" || apiError.code == "invalidtitle") throw ArticleNotFoundException(title)
            error(apiError.info.ifEmpty { apiError.code })
        }
        val parsed = checkNotNull(body.parse) { "Wikipedia sent an empty response" }
        withContext(Dispatchers.Default) {
            ArticleParser.parse(parsed.title, parsed.pageid, parsed.revid, parsed.text, language)
        }
    }

    private fun checkStatus(response: HttpResponse) {
        if (response.status == HttpStatusCode.TooManyRequests) throw WikipediaBusyException()
        check(response.status.isSuccess()) { "Wikipedia answered HTTP ${response.status.value}" }
    }

    // runCatching, minus swallowing cancellation.
    private suspend fun <T> apiCall(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

@Serializable
private data class QueryResponse(val query: QueryBody? = null, val error: ApiError? = null)

@Serializable
private data class QueryBody(val searchinfo: SearchInfo = SearchInfo(), val pages: List<SearchPage> = emptyList())

@Serializable
private data class SearchInfo(
    val totalhits: Int = 0,
    val suggestion: String? = null,
    val rewrittenquery: String? = null,
)

@Serializable
private data class TitleResponse(val pages: List<SearchPage> = emptyList())

@Serializable
private data class SearchPage(val title: String, val description: String? = null, val index: Int = 0) {
    fun toResult() = SearchResult(title, description?.trim()?.ifEmpty { null })
}

@Serializable
private data class ParseResponse(val parse: ParseBody? = null, val error: ApiError? = null)

@Serializable
private data class ParseBody(
    val title: String,
    val pageid: Long = 0,
    val revid: Long = 0,
    val text: String = "",
)

@Serializable
private data class ApiError(val code: String = "", val info: String = "")
