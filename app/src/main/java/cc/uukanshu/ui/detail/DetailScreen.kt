package cc.uukanshu.ui.detail

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.LastPage
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FirstPage
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.uukanshu.core.Display
import cc.uukanshu.data.convert.T2S
import cc.uukanshu.data.download.BookDownloadManager
import cc.uukanshu.data.parse.BookIds
import cc.uukanshu.data.parse.Parser
import cc.uukanshu.data.repo.BookRepo
import cc.uukanshu.data.prefs.Prefs
import cc.uukanshu.core.Errors
import cc.uukanshu.ui.vmFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    bookId: String,
    onChapter: (bookId: String, position: Int, pageId: Long) -> Unit,
    onBack: () -> Unit,
) {
    val container = cc.uukanshu.di.LocalContainer.current
    val context = LocalContext.current
    val vm: DetailViewModel = viewModel(
        key = bookId,
        factory = vmFactory {
            DetailViewModel(
                container.repo, container.prefs, container.t2s, bookId,
                container.downloads, container.epubExporter,
            )
        },
    )
    val ui by vm.ui.collectAsState()
    // Chapter controls are LazyColumn item 1 (header is item 0). The signal
    // starts at 0 and only user paging actions bump it, so entry never
    // auto-scrolls past the header (see DetailViewModel.scrollSignal).
    val listState = rememberLazyListState()
    // Seeded with the current signal and only acted on when it changes, so
    // recreation (rotation) with a retained VM does not re-scroll.
    var handledSignal by remember { mutableStateOf(ui.scrollSignal) }
    LaunchedEffect(ui.scrollSignal) {
        if (ui.scrollSignal != handledSignal) {
            handledSignal = ui.scrollSignal
            if (ui.scrollSignal > 0) {
                // Rows start at item 2 (header 0, controls 1); a bookmark
                // jump carries its in-page row, everything else lands on
                // the controls.
                val row = ui.scrollChapterRow
                listState.animateScrollToItem(if (row != null) 2 + row else 1)
            }
        }
    }
    // One-shot share: consume before launching so a recomposition or rotation
    // cannot reopen the chooser; a launch failure becomes a visible error.
    val exportedFile = (ui.export as? DetailViewModel.Export.Ready)?.file
    LaunchedEffect(exportedFile) {
        if (exportedFile != null) {
            vm.consumeExport()
            try {
                shareEpub(context, exportedFile, vm.displayTitle("匯出 EPUB"))
            } catch (e: Exception) {
                vm.onShareFailed(e)
            }
        }
    }
    // Destructive and user-confirmed: accepting a shorter online TOC prunes the
    // chapters the site dropped, downloads included (see vm.forceResync).
    var confirmResync by remember { mutableStateOf(false) }
    var showJumpPage by rememberSaveable { mutableStateOf(false) }
    var jumpText by rememberSaveable { mutableStateOf("") }
    val jumpPageCount = (ui.load as? DetailViewModel.Load.Ready)
        ?.let { ChapterPaging.pageCount(it.chapters.size) } ?: 0
    LaunchedEffect(showJumpPage, jumpPageCount) {
        if (showJumpPage && jumpPageCount <= 1) showJumpPage = false
    }
    val barTitle = when (val load = ui.load) {
        is DetailViewModel.Load.Ready -> vm.displayTitle(load.meta.title)
        else -> "…"
    }

    Scaffold(
        topBar = {
            DetailTopBar(
                title = barTitle,
                backLabel = vm.displayTitle("返回"),
                onBack = onBack,
            )
        },
    ) { inner ->
        when (val load = ui.load) {
        is DetailViewModel.Load.Loading -> Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        is DetailViewModel.Load.Failed -> Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                // Error text renders through display() like everything else
                // (see Display): friendly() is Traditional-only.
                Text(vm.displayTitle(load.message))
                Button({ vm.refresh() }, Modifier.padding(top = 12.dp)) { Text(vm.displayTitle("重試")) }
            }
        }
        is DetailViewModel.Load.Ready -> {
            // Display-only paging: load.chapters stays the full ascending TOC
            // (continue/download/export read it whole); only this slice renders.
            val pageCount = ChapterPaging.pageCount(load.chapters.size)
            val page = ChapterPaging.clampPage(ui.chapterPage, load.chapters.size)
            // Recompositions fire per download/export tick (Ui copy with the
            // same Load); the slice only changes with list/sort/page, so memo
            // it instead of re-sorting the full TOC on every tick.
            val pageChapters = remember(load.chapters, ui.chapterSort, page) {
                ChapterPaging.slice(load.chapters, ui.chapterSort, page)
            }
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(inner).padding(12.dp)) {
            item {
                val m = load.meta
                if (load.refreshing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                }
                // TopBar owns the title (see DetailTopBar) — body starts at author.
                if (load.offline) {
                    Text(
                        vm.displayTitle("離線模式 · 緩存版本"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                    if (load.canResync) {
                        // Stalled shrink: the refresh guard's baseline is the
                        // cached row count, so only the user can break the tie
                        // between a truncated parse and a real site deletion.
                        Text(
                            vm.displayTitle("線上章節列表比本地短，已保留本地版本。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        OutlinedButton(
                            onClick = { confirmResync = true },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        ) {
                            Text(vm.displayTitle("重新同步章節列表"))
                        }
                    }
                }
                Text(
                    "作者：${vm.displayTitle(m.author)}  ${vm.displayTitle(m.status)}  ${m.words}".trim(),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (m.category.isNotEmpty()) Text(vm.displayTitle(m.category), style = MaterialTheme.typography.bodySmall)
                if (m.intro.isNotEmpty()) Text(
                    vm.displayTitle(m.intro),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
                val bookmarked = vm.continueChapter(load.chapters)
                if (ui.downloading) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (bookmarked != null) {
                            Button(
                                onClick = { onChapter(bookId, bookmarked.position, bookmarked.pageId) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Filled.AutoStories, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    vm.displayTitle("繼續閱讀：第${bookmarked.position}章"),
                                )
                            }
                        }
                        LinearProgressIndicator(
                            progress = {
                                val total = vm.progressTotal(load.chapters.size).coerceAtLeast(1)
                                (ui.done.toFloat() / total).coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(vm.displayTitle("下載中") + " ${ui.done}/${vm.progressTotal(load.chapters.size)}", style = MaterialTheme.typography.bodySmall)
                        Button({ vm.cancelDownload() }, Modifier.fillMaxWidth()) { Text(vm.displayTitle("取消")) }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (bookmarked != null) {
                            Button(
                                onClick = { onChapter(bookId, bookmarked.position, bookmarked.pageId) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Filled.AutoStories, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    vm.displayTitle("繼續閱讀：第${bookmarked.position}章"),
                                )
                            }
                        }
                        // fullyCached survives process restart (manager done/total
                        // don't); the 已緩存 count line below shows the same source.
                        val fullyCached = load.chapters.isNotEmpty() && ui.cached.size >= load.chapters.size
                        val progressTotal = vm.progressTotal(load.chapters.size)
                        Button({ vm.downloadAll() }, Modifier.fillMaxWidth()) {
                            Icon(Icons.Filled.Download, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (fullyCached || (ui.done > 0 && progressTotal > 0 && ui.done >= progressTotal)) vm.displayTitle("重新下載整本") else vm.displayTitle("下載整本"))
                        }
                    }
                }
                ui.downloadError?.let { Text(vm.displayTitle(it), color = MaterialTheme.colorScheme.error) }
                // Secondary action: sits below the primary download block so
                // 繼續閱讀/下載整本 stay dominant; outlined keeps hierarchy.
                OutlinedButton(
                    onClick = {
                        val url = BookIds.bookUrl(bookId)
                        context.startActivity(Intent.createChooser(buildShareIntent(url), null))
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(vm.displayTitle("分享連結"))
                }
                val export = ui.export
                OutlinedButton(
                    onClick = { vm.exportEpub() },
                    enabled = ui.cached.isNotEmpty() &&
                        export !is DetailViewModel.Export.Running &&
                        export !is DetailViewModel.Export.Ready,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    if (export is DetailViewModel.Export.Running) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.FileDownload, contentDescription = null)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(vm.displayTitle(if (export is DetailViewModel.Export.Running) "匯出中" else "匯出 EPUB"))
                }
                when (export) {
                    DetailViewModel.Export.Idle -> Unit
                    is DetailViewModel.Export.Ready -> Unit
                    is DetailViewModel.Export.Running -> Text(
                        vm.displayTitle("匯出中") + " ${export.done}/${export.total}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    is DetailViewModel.Export.Failed -> Text(
                        vm.displayTitle(export.message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Text(
                    "${vm.displayTitle("共")} ${load.chapters.size} ${vm.displayTitle("章")} · ${vm.displayTitle("已緩存")} ${ui.cached.size} ${vm.displayTitle("章")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
                if (ui.newCount > 0 && !ui.downloading) {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                vm.displayTitle("有") + " ${ui.newCount} " + vm.displayTitle("章更新") + " (${vm.displayTitle("共")} ${load.chapters.size} ${vm.displayTitle("章")})",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                            Button({ vm.downloadAll() }, Modifier.fillMaxWidth()) {
                                Icon(Icons.Filled.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(vm.displayTitle("下載新增"))
                            }
                        }
                    }
                }
                HorizontalDivider()
            }
            item {
                ChapterControlsRow(
                    display = vm::displayTitle,
                    sort = ui.chapterSort,
                    page = page,
                    pageCount = pageCount,
                    rangeLabel = pageChapters.minOfOrNull { it.position }
                        ?.let { lo -> "$lo–${pageChapters.maxOf { it.position }}" },
                    showBookmarkJump = vm.continueChapter(load.chapters) != null,
                    onSort = vm::setChapterSort,
                    onBookmarkJump = vm::jumpToBookmark,
                    onFirst = { vm.goToPage(1) },
                    onPrev = { vm.setChapterPage(page - 1) },
                    onNext = { vm.setChapterPage(page + 1) },
                    onLast = { vm.goToPage(pageCount) },
                    onJump = {
                        jumpText = "${page + 1}"
                        showJumpPage = true
                    },
                )
                HorizontalDivider()
            }
            items(pageChapters, key = { it.pageId }) { c ->
                Row(
                    Modifier.fillMaxWidth().clickable { onChapter(bookId, c.position, c.pageId) }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${c.position}. ${vm.displayTitle(c.title)}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        color = if (vm.isBookmarked(c)) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                    if (vm.isBookmarked(c)) {
                        Text(
                            "▶ ${vm.displayTitle("繼續")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(end = 4.dp),
                        )
                    }
                    if (c.pageId in ui.cached) {
                        Text(
                            "✓ ${vm.displayTitle("已緩存")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                HorizontalDivider()
            }
            if (pageCount > 1) {
                item {
                    ChapterPager(
                        display = vm::displayTitle,
                        page = page,
                        pageCount = pageCount,
                        onFirst = { vm.goToPage(1) },
                        onPrev = { vm.setChapterPage(page - 1) },
                        onNext = { vm.setChapterPage(page + 1) },
                        onLast = { vm.goToPage(pageCount) },
                        onJump = {
                            jumpText = "${page + 1}"
                            showJumpPage = true
                        },
                    )
                }
            }
            }
        }
        }
    }

    if (confirmResync) {
        AlertDialog(
            onDismissRequest = { confirmResync = false },
            title = { Text(vm.displayTitle("以線上章節列表覆蓋？")) },
            text = {
                Text(
                    vm.displayTitle(
                        "網站已移除的章節會連同已下載內容一起刪除；其餘章節的下載會保留。",
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResync = false
                        vm.forceResync()
                    },
                ) { Text(vm.displayTitle("覆蓋")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmResync = false }) {
                    Text(vm.displayTitle("取消"))
                }
            },
        )
    }

    if (showJumpPage && jumpPageCount > 1) {
        val confirmJump: () -> Unit = {
            jumpText.toIntOrNull()?.let { vm.goToPage(it) }
            showJumpPage = false
        }
        AlertDialog(
            onDismissRequest = { showJumpPage = false },
            title = { Text(vm.displayTitle("跳至頁面")) },
            text = {
                Column {
                    OutlinedTextField(
                        value = jumpText,
                        onValueChange = { jumpText = it.filter(Char::isDigit).take(6) },
                        label = { Text(vm.displayTitle("頁面")) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { if (jumpText.toIntOrNull() != null) confirmJump() },
                        ),
                    )
                    Text(
                        "1–$jumpPageCount",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = confirmJump, enabled = jumpText.toIntOrNull() != null) {
                    Text(vm.displayTitle("前往"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showJumpPage = false }) {
                    Text(vm.displayTitle("取消"))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailTopBar(title: String, backLabel: String, onBack: () -> Unit) {
    // Same chrome as ReaderTopBar: static bar + divider, no scroll-linked elevation.
    // Single line earns the default large title; Reader stays medium (two lines).
    Column {
        TopAppBar(
            // Outer NavHost padding owns status height once; Detail + Reader both zero.
            windowInsets = WindowInsets(0),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
                }
            },
            title = {
                Text(
                    title.ifEmpty { "…" },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )
        HorizontalDivider()
    }
}

@Composable
private fun SortButton(
    display: (String) -> String,
    label: String,
    ascending: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val content: @Composable RowScope.() -> Unit = {
        Icon(
            if (ascending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
            contentDescription = null,
        )
        Spacer(Modifier.width(4.dp))
        Text(display(label))
    }
    val modifier = Modifier.semantics { selected = isSelected }
    // Compact horizontal padding: the controls row must fit 320dp at large
    // font scales (bounds-locked by ChapterControlsRowTest).
    val padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    if (isSelected) Button(onClick = onClick, modifier = modifier, contentPadding = padding, content = content)
    else OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = padding, content = content)
}

/** First/prev/[page label]/next/last. The center label is the jump-dialog entry. */
@Composable
private fun ChapterPager(
    display: (String) -> String,
    page: Int,
    pageCount: Int,
    onFirst: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onLast: () -> Unit,
    onJump: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row {
            // Stock 48dp layout targets (minimumInteractiveComponentSize):
            // the width they cost at 320dp/1.3x is recovered by the bodySmall
            // page label below instead of shrinking the buttons
            // (bounds-locked by ChapterControlsRowTest).
            IconButton(onClick = onFirst, enabled = page > 0) {
                Icon(Icons.Filled.FirstPage, contentDescription = display("第一頁"))
            }
            IconButton(onClick = onPrev, enabled = page > 0) {
                Icon(Icons.Filled.ChevronLeft, contentDescription = display("上一頁"))
            }
        }
        TextButton(onClick = onJump, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
            Text(
                "${display("第")} ${page + 1} / $pageCount ${display("頁")}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row {
            IconButton(onClick = onNext, enabled = page < pageCount - 1) {
                Icon(Icons.Filled.ChevronRight, contentDescription = display("下一頁"))
            }
            IconButton(onClick = onLast, enabled = page < pageCount - 1) {
                Icon(Icons.AutoMirrored.Filled.LastPage, contentDescription = display("最後頁"))
            }
        }
    }
}

/**
 * Sort toggle + page range + bookmark jump, with a compact pager mirror.
 * Range wording (page slice bounds) deliberately differs from the header's
 * total/cached counts line above it.
 *
 * Lines are stacked, not one row: sort buttons, range label, bookmark jump,
 * and the pager together exceed a 320dp screen at 1.3x font scale on a
 * single line. `ChapterControlsRowTest` bounds-locks every label inside the
 * screen width at 320/360/393dp and font scales 1.0/1.3.
 */
@Composable
internal fun ChapterControlsRow(
    display: (String) -> String,
    sort: ChapterSort,
    page: Int,
    pageCount: Int,
    rangeLabel: String?,
    showBookmarkJump: Boolean,
    onSort: (ChapterSort) -> Unit,
    onBookmarkJump: () -> Unit,
    onFirst: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onLast: () -> Unit,
    onJump: () -> Unit,
) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SortButton(display, "升序", ascending = true, isSelected = sort == ChapterSort.ASC) {
                onSort(ChapterSort.ASC)
            }
            Spacer(Modifier.width(8.dp))
            SortButton(display, "降序", ascending = false, isSelected = sort == ChapterSort.DESC) {
                onSort(ChapterSort.DESC)
            }
            Spacer(Modifier.weight(1f))
            if (rangeLabel != null) {
                Text(
                    rangeLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (pageCount > 1) {
            ChapterPager(display, page, pageCount, onFirst, onPrev, onNext, onLast, onJump)
        }
        if (showBookmarkJump) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onBookmarkJump) { Text(display("目前章節")) }
            }
        }
    }
}

/** Pure share intent (see BookIds.bookUrl): JVM-testable, no Context needed. */
internal fun buildShareIntent(url: String): Intent =
    Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, url)
    }
