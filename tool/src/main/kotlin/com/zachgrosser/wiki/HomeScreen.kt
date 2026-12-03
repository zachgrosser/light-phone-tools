package com.zachgrosser.wiki

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextField
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.io.File

private const val SPLASH_MILLIS = 2_500L

class HomeViewModel(
    private val saved: SavedArticles,
    private val filesDir: File,
) : LightViewModel<Unit>() {

    // The credits screen only shows the first time Wiki opens.
    private val welcomedFile = File(filesDir, "welcomed")
    private val _showSplash = MutableStateFlow(!welcomedFile.exists())
    val showSplash: StateFlow<Boolean> = _showSplash

    private val _savedArticles = MutableStateFlow<List<SavedArticle>>(emptyList())
    val savedArticles: StateFlow<List<SavedArticle>> = _savedArticles

    // Kept so the keyboard opens with the last search, ready to tweak.
    private val _lastQuery = MutableStateFlow("")
    val lastQuery: StateFlow<String> = _lastQuery

    init {
        viewModelScope.launch { LanguageSetting.load(filesDir) }
        if (_showSplash.value) {
            viewModelScope.launch {
                delay(SPLASH_MILLIS)
                dismissSplash()
            }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch { _savedArticles.value = saved.list() }
    }

    // Results open once the home screen is back, not from the editor's callback: the SDK's
    // fallback editor reports before it closes, and its goBack() would close the results instead.
    private val _searches = Channel<String>(Channel.CONFLATED)
    val searches: Flow<String> = _searches.receiveAsFlow()

    fun search(query: String) {
        _lastQuery.value = query
        _searches.trySend(query)
    }

    fun dismissSplash() {
        if (!_showSplash.value) return
        _showSplash.value = false
        viewModelScope.launch(Dispatchers.IO) { runCatching { welcomedFile.createNewFile() } }
    }
}

@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, HomeViewModel>(sealedActivity) {

    override val viewModelClass: Class<HomeViewModel>
        get() = HomeViewModel::class.java

    override fun createViewModel() = HomeViewModel(SavedArticles(lightContext.filesDir), lightContext.filesDir)

    private fun search(title: String, query: String) {
        editText(title = title, text = query, singleLine = true, submitIcon = LightIcons.SEARCH) { result ->
            val text = (result as? LightTextEditResult.Submitted)?.text?.trim().orEmpty()
            if (text.isNotEmpty()) viewModel.search(text)
        }
    }

    @Composable
    override fun Content() {
        val showSplash by viewModel.showSplash.collectAsState()
        val savedArticles by viewModel.savedArticles.collectAsState()
        val lastQuery by viewModel.lastQuery.collectAsState()
        val searchTitle = strings().search

        LaunchedEffect(Unit) {
            viewModel.searches.collect { query -> navigateTo({ SearchScreen(it, query, LanguageSetting.current.value) }) }
        }

        WikiTheme {
            if (showSplash) {
                SplashContent(onContinue = viewModel::dismissSplash)
            } else {
                HomeContent(
                    lastQuery = lastQuery,
                    savedArticles = savedArticles,
                    onSearch = { search(searchTitle, lastQuery) },
                    onOpenArticle = { saved ->
                        navigateTo({ ArticleScreen(it, saved.title, Language.fromCode(saved.language)) })
                    },
                    onSettings = { navigateTo({ SettingsScreen(it) }) },
                )
            }
        }
    }
}

@Composable
internal fun SplashContent(onContinue: () -> Unit) {
    val unit = 1f.gridUnitsAsDp()
    // Scrolls on short screens like the Light Flip's.
    BoxWithConstraints(modifier = Modifier.fillMaxSize().lightClickable(onClick = onContinue)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 2f.gridUnitsAsDp(), vertical = unit),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            LightText(text = "Wiki", variant = LightTextVariant.Subtitle, align = TextAlign.Center)
            Spacer(Modifier.height(unit * 1.5f))
            LightText(text = Attribution.SPLASH_SOURCE, variant = LightTextVariant.Copy, align = TextAlign.Center)
            Spacer(Modifier.height(unit * 1.5f))
            LightText(text = Attribution.SPLASH_LICENSE, variant = LightTextVariant.Detail, align = TextAlign.Center)
            Spacer(Modifier.height(unit))
            LightText(
                text = Attribution.NOT_AFFILIATED,
                variant = LightTextVariant.Detail,
                lighten = true,
                align = TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun HomeContent(
    lastQuery: String,
    savedArticles: List<SavedArticle>,
    onSearch: () -> Unit,
    onOpenArticle: (SavedArticle) -> Unit,
    onSettings: () -> Unit,
) {
    val unit = 1f.gridUnitsAsDp()
    val strings = strings()
    val language = LocalLanguage.current

    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            rightButton = LightBarButton.LightIcon(
                icon = LightIcons.SETTINGS,
                onClick = onSettings,
                contentDescription = strings.settings,
            ),
        )
        LightTextField(
            label = strings.search,
            value = lastQuery,
            placeholder = strings.searchPlaceholder,
            onClick = onSearch,
            modifier = Modifier.padding(horizontal = unit),
        )
        LightText(
            text = strings.saved,
            variant = LightTextVariant.Detail,
            modifier = Modifier.padding(start = unit, top = unit * 1.5f, bottom = unit * 0.25f),
        )
        if (savedArticles.isEmpty()) {
            LightText(
                text = strings.savedHint,
                variant = LightTextVariant.Detail,
                lighten = true,
                modifier = Modifier.padding(horizontal = unit),
            )
        } else {
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = unit),
            ) {
                savedArticles.forEach { article ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { onOpenArticle(article) }
                            .padding(vertical = unit * 0.4f),
                    ) {
                        LightText(
                            text = if (article.language == language.code) article.title else "${article.title} (${article.language})",
                            variant = LightTextVariant.Copy,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        article.description?.let {
                            LightText(text = it, variant = LightTextVariant.Detail, lighten = true)
                        }
                    }
                }
            }
        }
    }
}
