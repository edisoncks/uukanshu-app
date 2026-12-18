package cc.uukanshu.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import android.app.Application
import cc.uukanshu.core.Display
import cc.uukanshu.data.prefs.Prefs
import cc.uukanshu.di.AppContainer
import cc.uukanshu.di.LocalContainer
import cc.uukanshu.ui.detail.DetailScreen
import cc.uukanshu.ui.home.HomeScreen
import cc.uukanshu.ui.library.LibraryScreen
import cc.uukanshu.ui.reader.ReaderScreen
import cc.uukanshu.ui.search.SearchScreen
import cc.uukanshu.ui.settings.SettingsScreen
import cc.uukanshu.ui.update.UpdateDialog
import cc.uukanshu.ui.update.UpdateViewModel

private data class Tab(val route: String, val label: String, val icon: @Composable () -> Unit)

private const val TAG = "AppShell"

/**
 * App shell: bottom nav (4 tabs) + full-screen detail/reader + shared
 * update dialog overlay. Container is created once in MainActivity and
 * provided via LocalContainer — the only DI seam screens may use.
 */
@Composable
fun UukanshuApp(container: AppContainer, app: Application) {
    val prefs = remember { container.prefs }
    val t2s = remember { container.t2s }
    val simplified by remember(prefs) {
        prefs.simplified.catchOrLog(TAG, "simplified", false)
    }.collectAsState(initial = false)
    val theme by remember(prefs) {
        prefs.theme.catchOrLog(TAG, "theme", Prefs.SYSTEM)
    }.collectAsState(initial = Prefs.SYSTEM)
    fun display(raw: String): String = Display.text(t2s, raw, simplified)

    AppTheme(theme = theme) {
        CompositionLocalProvider(LocalContainer provides container) {
            val nav = rememberNavController()
            val tabs = listOf(
                Tab(Routes.HOME, display("首頁")) { Icon(Icons.Filled.Home, contentDescription = null) },
                Tab(Routes.SEARCH, display("搜索")) { Icon(Icons.Filled.Search, contentDescription = null) },
                Tab(Routes.LIBRARY, display("書架")) { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
                Tab(Routes.SETTINGS, display("設定")) { Icon(Icons.Filled.Settings, contentDescription = null) },
            )
            val updateVm: UpdateViewModel = viewModel(factory = vmFactory {
                UpdateViewModel(app, prefs, container.releaseApi, container.apkDownloader)
            })
            val updateUi by updateVm.ui.collectAsState()
            LaunchedEffect(Unit) { updateVm.autoCheck() }
            // 追更 dot: boolean only (not the list) + distinctUntilChanged,
            // so 2000 per-chapter DB writes don't recompose the whole scaffold.
            // Badge text lives in Library rows; tab shows dot only.
            val hasUpdates by remember(container.repo) {
                container.repo.libraryFlow()
                    .map { list -> list.any { it.newChapters > 0 } }
                    .distinctUntilChanged()
            }.collectAsState(initial = false)
            Scaffold(
                bottomBar = {
                    AppBottomBar(nav = nav, tabs = tabs, showLibraryDot = hasUpdates)
                },
            ) { inner ->
                AppNavHost(nav = nav, updateVm = updateVm, modifier = Modifier.padding(inner))
                UpdateDialog(
                    ui = updateUi,
                    display = ::display,
                    onDownload = { updateVm.startDownload() },
                    onInstall = { updateVm.install() },
                    onCancelDownload = { updateVm.cancelDownload() },
                    onSkip = { updateVm.skipVersion() },
                    onDismiss = { updateVm.dismiss() },
                    onRetry = { updateVm.manualCheck() },
                    onBrowser = { updateVm.openInBrowser() },
                    onOpenUnknownSources = { updateVm.openUnknownSources() },
                )
            }
        }
    }
}

@Composable
private fun AppBottomBar(nav: NavHostController, tabs: List<Tab>, showLibraryDot: Boolean = false) {
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    // Full-screen pages hide the bottom bar (Detail/Reader).
    if (route in tabs.map { it.route }) {
        NavigationBar {
            tabs.forEach { tab ->
                val isLibrary = tab.route == Routes.LIBRARY
                NavigationBarItem(
                    selected = route == tab.route,
                    onClick = { nav.navigateToTab(tab.route) },
                    icon = {
                        if (isLibrary && showLibraryDot) {
                            BadgedBox(badge = { Badge() }) { tab.icon() }
                        } else {
                            tab.icon()
                        }
                    },
                    label = { Text(tab.label) },
                )
            }
        }
    }
}

@Composable
private fun AppNavHost(nav: NavHostController, updateVm: UpdateViewModel, modifier: Modifier = Modifier) {
    NavHost(nav, startDestination = Routes.HOME, modifier) {
        composable(Routes.HOME) { HomeScreen(onBook = { id -> nav.navigateToBook(id) }) }
        composable(Routes.SEARCH) { SearchScreen(onBook = { id -> nav.navigateToBook(id) }) }
        composable(Routes.LIBRARY) { LibraryScreen(onBook = { id -> nav.navigateToBook(id) }) }
        composable(Routes.SETTINGS) { SettingsScreen(updateVm) }
        composable(
            Routes.DETAIL_PATTERN,
            arguments = listOf(navArgument("bookId") { type = NavType.StringType }),
        ) { entry ->
            DetailScreen(
                bookId = entry.arguments?.getString("bookId").orEmpty(),
                onChapter = { id, pos, pageId -> nav.navigateToChapter(id, pos, pageId) },
                onBack = { nav.popBackStack() },
            )
        }
        composable(
            Routes.READER_PATTERN,
            arguments = listOf(
                navArgument("bookId") { type = NavType.StringType },
                navArgument("position") { type = NavType.IntType },
                navArgument("pageId") { type = NavType.LongType; defaultValue = 0L },
            ),
        ) { entry ->
            ReaderScreen(
                bookId = entry.arguments?.getString("bookId").orEmpty(),
                position = entry.arguments?.getInt("position") ?: 1,
                pageId = entry.arguments?.getLong("pageId") ?: 0L,
                onBack = { nav.popBackStack() },
            )
        }
    }
}
