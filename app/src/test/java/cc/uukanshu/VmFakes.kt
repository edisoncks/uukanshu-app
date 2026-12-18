package cc.uukanshu

import cc.uukanshu.data.parse.Parser
import cc.uukanshu.data.repo.BookRepo
import cc.uukanshu.data.prefs.Prefs
import cc.uukanshu.data.update.UpdateDownloadRecord
import cc.uukanshu.di.PrefsApi
import cc.uukanshu.di.RepoApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Test

fun testMeta(title: String = "T") =
    Parser.BookMeta(title, "A", "", "", "", "", "", null, "")

fun testRef(pos: Int, pageId: Long) =
    Parser.ChapterRef(pos, pageId, "t-$pos", "https://uukanshu.cc/book/1/$pageId.html")

fun testDetail(vararg ids: Long, title: String = "T"): BookRepo.Detail =
    BookRepo.Detail(testMeta(title), ids.mapIndexed { i, id -> testRef(i + 1, id) })

/** Mutable repo fake for VM orchestration tests (defaults: everything empty, no failure). */
class MutableFakeRepo(
    var cached: BookRepo.Detail? = null,
    var fresh: BookRepo.Detail? = null,
    var failure: Exception? = null,
    var chaptersText: MutableMap<Long, String> = mutableMapOf(),
    var searchResult: Parser.SearchResult = Parser.SearchResult(null, emptyList()),
    var searchFailure: Exception? = null,
    /** Shorter TOC served to [detailAcceptingShrink] only (null = same as [detail]). */
    var shrinkAccepted: BookRepo.Detail? = null,
    /** Thrown by [detailAcceptingShrink]: a confirmed run that still fails (network). */
    var shrinkFailure: Exception? = null,
    var libraryRows: List<BookRepo.CachedBook> = emptyList(),
    var libraryFlowRows: List<BookRepo.CachedBook> = emptyList(),
    var libraryFailure: Exception? = null,
    var libraryFlowFailure: Exception? = null,
    var checkAllFailure: Exception? = null,
    var checkAllResult: BookRepo.CheckAllResult = BookRepo.CheckAllResult(0, 0, 0),
    var deleteFailure: Exception? = null,
    var clearFailure: Exception? = null,
) : RepoApi {
    val savedProgress = mutableListOf<Triple<String, Int, Long>>()
    val savedContent = mutableListOf<Triple<String, Long, String>>()
    var downloadAllCalls = 0
    var forcedDetailCalls = 0
    var deleted = mutableListOf<String>()
    var cleared = 0
    var checkAllCalls = 0
    var libraryCalls = 0
    var markSeenCalls = mutableListOf<String>()
    var cachedRefs: List<Parser.ChapterRef> = emptyList()
    var cachedChapterCalls = 0

    override suspend fun category(categoryId: Int, page: Int) = emptyList<Parser.BookItem>()
    override suspend fun recent(page: Int) = emptyList<Parser.BookItem>()
    override suspend fun search(keyword: String): Parser.SearchResult =
        searchFailure?.let { throw it } ?: searchResult
    override suspend fun cachedDetail(bookId: String) = cached
    override suspend fun detail(bookId: String): BookRepo.Detail =
        failure?.let { throw it } ?: fresh ?: throw java.io.IOException("no fresh stub")
    override suspend fun detailAcceptingShrink(bookId: String): BookRepo.Detail {
        forcedDetailCalls++
        // Models the user-confirmed path: the guard is off, so a shorter
        // [shrinkAccepted] list is served even when [detail] throws. The guard is
        // off, the network is not — [shrinkFailure] still throws.
        shrinkFailure?.let { throw it }
        return shrinkAccepted ?: detail(bookId)
    }
    override suspend fun chapter(url: String): Parser.ChapterContent {
        val pageId = Regex("""/(\d+)\.html""").find(url)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val text = chaptersText[pageId] ?: "text-$pageId"
        return Parser.ChapterContent(book = "T", title = "c", text = text, prevUrl = null, tocUrl = null, nextUrl = null)
    }
    override suspend fun cachedChapterContent(bookId: String, pageId: Long): String? =
        chaptersText[pageId]
    override fun cachedPositionsFlow(bookId: String): Flow<Set<Long>> =
        flowOf(chaptersText.keys.toSet())
    override suspend fun cachedChapters(bookId: String): List<Parser.ChapterRef> {
        cachedChapterCalls++
        return cachedRefs
    }
    override suspend fun saveChapterContent(bookId: String, pageId: Long, content: String) {
        savedContent += Triple(bookId, pageId, content)
        chaptersText[pageId] = content
    }
    override suspend fun saveProgress(bookId: String, position: Int, pageId: Long) {
        savedProgress += Triple(bookId, position, pageId)
    }
    override fun bookmarkFlow(bookId: String): Flow<BookRepo.Bookmark?> = flowOf(null)
    override suspend fun getBookmark(bookId: String): BookRepo.Bookmark? = null
    override fun progressFlow(bookId: String): Flow<Int?> = flowOf(null)
    override suspend fun getProgress(bookId: String): Int? = null
    override suspend fun bookEntry(bookId: String): BookRepo.BookInfo? =
        cached?.let { BookRepo.BookInfo(bookId, it.meta.title) }
    override fun bookInfoFlow(bookId: String): Flow<BookRepo.BookInfo?> =
        flowOf(cached?.let { BookRepo.BookInfo(bookId, it.meta.title) })
    override suspend fun checkUpdate(bookId: String): BookRepo.UpdateCheck = BookRepo.UpdateCheck.Ok(0)
    override suspend fun checkAllUpdates(limit: Int): BookRepo.CheckAllResult {
        checkAllCalls++
        checkAllFailure?.let { throw it }
        return checkAllResult
    }
    override suspend fun markSeen(bookId: String) {
        markSeenCalls += bookId
    }

    /** Records the post-download variant separately: it must not be interchangeable with [markSeen]. */
    val markSeenIfCoveredCalls = mutableListOf<String>()
    override suspend fun markSeenIfCovered(bookId: String) {
        markSeenIfCoveredCalls += bookId
    }
    override suspend fun library(): List<BookRepo.CachedBook> {
        libraryCalls++
        return libraryFailure?.let { throw it } ?: libraryRows
    }
    override fun libraryFlow(): Flow<List<BookRepo.CachedBook>> =
        libraryFlowFailure?.let { throw it } ?: flowOf(libraryFlowRows)
    override suspend fun crawlDelay() = Unit
    override suspend fun downloadAll(bookId: String, onProgress: (Int, Int) -> Unit) {
        downloadAllCalls++
    }
    override suspend fun deleteBook(bookId: String) {
        deleteFailure?.let { throw it }
        deleted += bookId
    }
    override suspend fun clearAll() {
        clearFailure?.let { throw it }
        cleared++
    }
}

class MutableFakePrefs(
    simplified: Boolean = false,
    lastCheck: Long = 0L,
    bookCheck: Long = 0L,
    autoBookEnabled: Boolean = true,
    val started: MutableList<String> = mutableListOf(),
    val skipped: MutableList<String?> = mutableListOf(),
) : PrefsApi {
    /** Last value passed to setLastUpdateCheck (null = never called). */
    var lastCheckSet: Long? = null
    /** Last value passed to setLastBookCheck (null = never called). */
    var lastBookCheckSet: Long? = null
    private val _simplified = MutableStateFlow(simplified)
    override val simplified: Flow<Boolean> = _simplified
    private val _theme = MutableStateFlow(Prefs.SYSTEM)
    override val theme: Flow<String> = _theme
    // Mutable like _simplified/_theme: production clamps on write (see Prefs),
    // so the fake must persist + clamp too or font tests pass on fake, fail on real.
    private val _fontScale = MutableStateFlow(Prefs.FONT_DEFAULT)
    override val fontScale: Flow<Float> = _fontScale
    private val _readerFont = MutableStateFlow(Prefs.READER_FONT_SANS)
    override val readerFont: Flow<String> = _readerFont
    private val _lineScale = MutableStateFlow(Prefs.LINE_DEFAULT)
    override val lineScale: Flow<Float> = _lineScale
    private val _paraScale = MutableStateFlow(Prefs.PARA_DEFAULT)
    override val paraScale: Flow<Float> = _paraScale
    override val lastUpdateCheck: Flow<Long> = flowOf(lastCheck)
    override val skippedVersion: Flow<String?> = flowOf(null)
    private val _updateDownloadRecord = MutableStateFlow<UpdateDownloadRecord?>(null)
    override val updateDownloadRecord: Flow<UpdateDownloadRecord?> = _updateDownloadRecord
    private val _autoBookEnabled = MutableStateFlow(autoBookEnabled)
    override val autoBookCheckEnabled: Flow<Boolean> = _autoBookEnabled
    private val _lastBookCheck = MutableStateFlow(bookCheck)
    override val lastBookCheck: Flow<Long> = _lastBookCheck
    override suspend fun setAutoBookCheckEnabled(v: Boolean) {
        _autoBookEnabled.value = v
    }
    override suspend fun setLastBookCheck(now: Long) {
        lastBookCheckSet = now
        _lastBookCheck.value = now
    }
    override suspend fun setSimplified(v: Boolean) {
        started += "simplified=$v"
        _simplified.value = v
    }
    override suspend fun setFontScale(v: Float) {
        _fontScale.value = Prefs.coerceFontScale(v)
    }
    override suspend fun setReaderFont(v: String) {
        _readerFont.value = Prefs.normalizeReaderFont(v)
    }
    override suspend fun setLineScale(v: Float) {
        _lineScale.value = Prefs.coerceLineScale(v)
    }
    override suspend fun setParaScale(v: Float) {
        _paraScale.value = Prefs.coerceParaScale(v)
    }
    override suspend fun setTheme(v: String) {
        // Mirror production write-normalization so tests cannot pass on the
        // fake while failing on Prefs (see PrefsStoreTest.themeWriteNormalizesUnknown).
        _theme.value = Prefs.normalizeTheme(v)
    }
    override suspend fun setLastUpdateCheck(now: Long) {
        lastCheckSet = now
    }
    override suspend fun setSkippedVersion(v: String?) {
        skipped += v
    }
    override suspend fun setUpdateDownloadRecord(record: UpdateDownloadRecord?) {
        _updateDownloadRecord.value = record
    }

    override suspend fun clearUpdateDownloadRecord(expected: UpdateDownloadRecord) {
        val current = _updateDownloadRecord.value ?: return
        if (current.sameRequestAs(expected)) _updateDownloadRecord.value = null
    }
}

/** Prefs fake whose named reads/writes fail with an IOException (DataStore failure injection). */
class ThrowingPrefs(
    private val base: MutableFakePrefs = MutableFakePrefs(),
    private val failingReads: Set<String> = emptySet(),
    private val failingWrites: Set<String> = emptySet(),
) : PrefsApi by base {
    private fun <T> read(name: String, upstream: Flow<T>): Flow<T> =
        if (name in failingReads) flow<T> { throw java.io.IOException("$name read failed") } else upstream

    private fun failWrite(name: String) {
        if (name in failingWrites) throw java.io.IOException("$name write failed")
    }

    override val simplified: Flow<Boolean> = read("simplified", base.simplified)
    override val fontScale: Flow<Float> = read("fontScale", base.fontScale)
    override val theme: Flow<String> = read("theme", base.theme)
    override val readerFont: Flow<String> = read("readerFont", base.readerFont)
    override val lineScale: Flow<Float> = read("lineScale", base.lineScale)
    override val paraScale: Flow<Float> = read("paraScale", base.paraScale)
    override val lastUpdateCheck: Flow<Long> = read("lastUpdateCheck", base.lastUpdateCheck)
    override val skippedVersion: Flow<String?> = read("skippedVersion", base.skippedVersion)
    override val updateDownloadRecord: Flow<UpdateDownloadRecord?> =
        read("updateDownloadRecord", base.updateDownloadRecord)
    override val autoBookCheckEnabled: Flow<Boolean> =
        read("autoBookCheckEnabled", base.autoBookCheckEnabled)
    override val lastBookCheck: Flow<Long> = read("lastBookCheck", base.lastBookCheck)

    override suspend fun setSimplified(v: Boolean) {
        failWrite("setSimplified")
        base.setSimplified(v)
    }
    override suspend fun setFontScale(v: Float) {
        failWrite("setFontScale")
        base.setFontScale(v)
    }
    override suspend fun setTheme(v: String) {
        failWrite("setTheme")
        base.setTheme(v)
    }
    override suspend fun setReaderFont(v: String) {
        failWrite("setReaderFont")
        base.setReaderFont(v)
    }
    override suspend fun setLineScale(v: Float) {
        failWrite("setLineScale")
        base.setLineScale(v)
    }
    override suspend fun setParaScale(v: Float) {
        failWrite("setParaScale")
        base.setParaScale(v)
    }
    override suspend fun setLastUpdateCheck(now: Long) {
        failWrite("setLastUpdateCheck")
        base.setLastUpdateCheck(now)
    }
    override suspend fun setSkippedVersion(v: String?) {
        failWrite("setSkippedVersion")
        base.setSkippedVersion(v)
    }
    override suspend fun setUpdateDownloadRecord(record: UpdateDownloadRecord?) {
        failWrite("setUpdateDownloadRecord")
        base.setUpdateDownloadRecord(record)
    }
    override suspend fun clearUpdateDownloadRecord(expected: UpdateDownloadRecord) {
        failWrite("clearUpdateDownloadRecord")
        base.clearUpdateDownloadRecord(expected)
    }
    override suspend fun setAutoBookCheckEnabled(v: Boolean) {
        failWrite("setAutoBookCheckEnabled")
        base.setAutoBookCheckEnabled(v)
    }
    override suspend fun setLastBookCheck(now: Long) {
        failWrite("setLastBookCheck")
        base.setLastBookCheck(now)
    }
}

/** Fake fidelity: MutableFakePrefs must mirror production write contracts. */
class MutableFakePrefsContractTest {
    @Test fun themeWriteNormalizesLikeProduction() = kotlinx.coroutines.runBlocking {
        val p = MutableFakePrefs()
        p.setTheme("dark-mode")
        assertEquals(Prefs.SYSTEM, p.theme.first())
        p.setTheme(Prefs.DARK)
        assertEquals(Prefs.DARK, p.theme.first())
    }
}
