package cc.uukanshu

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import cc.uukanshu.ui.AppTheme
import cc.uukanshu.ui.detail.ChapterControlsRow
import cc.uukanshu.ui.detail.ChapterSort
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The detail chapter controls (sort toggle, range label, pager, bookmark
 * jump) compose and stay inside the screen at the phone widths and font
 * scales the app is used at — same bounds-lock discipline as
 * `ThemeOptionsCardTest`, whose 1.2.26 crash proved composition-level tests
 * are the only thing that catches layout overflow of this class.
 *
 * A label that overruns gets wrapped or clipped by its parent; the assertions
 * are simply that every label is laid out inside the root width on one line.
 * The jump dialog itself is not composed here (it lives in `DetailScreen`);
 * its clamping arithmetic is covered by `DetailViewModelTest.goToPage*`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ChapterControlsRowTest {
    @get:Rule val compose = createComposeRule()

    private var fontScale = 1f

    private fun assertControlsFit(pageCount: Int = 25, showBookmarkJump: Boolean = true) {
        RuntimeEnvironment.setFontScale(fontScale)
        compose.setContent {
            MaterialTheme(colorScheme = AppTheme.paperScheme()) {
                // The real screen: 12dp LazyColumn padding around the controls.
                Box(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    Column {
                        ChapterControlsRow(
                            display = { it },
                            sort = ChapterSort.ASC,
                            page = 4,
                            pageCount = pageCount,
                            rangeLabel = "2401–2500",
                            showBookmarkJump = showBookmarkJump,
                            onSort = {},
                            onBookmarkJump = {},
                            onFirst = {},
                            onPrev = {},
                            onNext = {},
                            onLast = {},
                            onJump = {},
                        )
                    }
                }
            }
        }
        val width = compose.onRoot().getBoundsInRoot().right.value
        val labels = mutableListOf("升序", "降序", "2401–2500")
        if (showBookmarkJump) labels += "目前章節"
        if (pageCount > 1) labels += "第 5 / 25 頁"
        for (label in labels) {
            val b = compose.onNodeWithText(label, useUnmergedTree = true).getBoundsInRoot()
            // Content edge, not screen edge: the row lives inside the 12dp
            // screen padding, so a label clipped at the content edge must fail.
            assertTrue(
                "$label out of bounds at width=$width fs=$fontScale: " +
                    "[${b.left.value}..${b.right.value}] height=${(b.bottom - b.top).value}",
                b.left.value >= 11.5f && b.right.value <= width - 12f + 0.5f &&
                    (b.bottom - b.top).value <= 30f * fontScale,
            )
        }
        compose.onNodeWithText("升序").assertIsSelected()
        compose.onNodeWithText("降序").assertIsNotSelected()
        if (pageCount > 1) {
            // Merged-tree nodes are the buttons themselves, but their bounds
            // are Material3's inner 40dp state-layer box; the 48dp touch
            // target is the *layout* size from minimumInteractiveComponentSize
            // wrapping it. So assert (a) nothing is clipped past the right
            // edge (a clipped 最後頁 would pass the label assertions above)
            // and (b) adjacent button centers are >= 47.5dp apart, which is
            // the layout width (40dp would give a 40dp center distance).
            val buttons = listOf("第一頁", "上一頁", "下一頁", "最後頁").map { desc ->
                desc to compose.onNodeWithContentDescription(desc).getBoundsInRoot()
            }
            for ((desc, b) in buttons) {
                // Semantics box right = layout right - 4dp, and the layout
                // right edge is the content edge (width - 12dp): measured
                // inner right is width - 16dp, so anything past +0.5dp of
                // that is a trailing button clipped at the content edge.
                assertTrue(
                    "'$desc' button out of bounds at width=$width fs=$fontScale: " +
                        "[${b.left.value}..${b.right.value}]",
                    b.left.value >= 15.5f && b.right.value <= width - 16f + 0.5f,
                )
            }
            val centers = buttons.map { (_, b) -> (b.left.value + b.right.value) / 2f }
            assertTrue(
                "pager buttons below 48dp layout at width=$width fs=$fontScale: centers=$centers",
                centers[1] - centers[0] >= 47.5f && centers[3] - centers[2] >= 47.5f,
            )
        }
        if (pageCount <= 1) {
            compose.onNodeWithText("第 5 / 25 頁").assertDoesNotExist()
        }
    }

    @Test @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun fitsSmallPhone() {
        fontScale = 1f
        assertControlsFit()
    }

    @Test @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun fitsSmallPhoneLargeFont() {
        fontScale = 1.3f
        assertControlsFit()
    }

    @Test fun fitsNarrowPhone() {
        fontScale = 1f
        assertControlsFit()
    }

    @Test fun fitsNarrowPhoneLargeFont() {
        fontScale = 1.3f
        assertControlsFit()
    }

    @Test @Config(sdk = [34], qualifiers = "w393dp-h800dp-xhdpi")
    fun fitsTypicalPhoneLargeFont() {
        fontScale = 1.3f
        assertControlsFit()
    }

    @Test fun singlePageHidesPager() {
        fontScale = 1f
        assertControlsFit(pageCount = 1, showBookmarkJump = false)
    }
}
