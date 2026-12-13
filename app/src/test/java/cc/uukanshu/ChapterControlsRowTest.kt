package cc.uukanshu

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import cc.uukanshu.ui.AppTheme
import cc.uukanshu.ui.detail.ChapterControlsRow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The detail chapter pager composes and stays inside the screen at the phone
 * widths and font scales the app is used at — same bounds-lock discipline as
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

    private fun assertPagerFits(pageCount: Int = 25) {
        RuntimeEnvironment.setFontScale(fontScale)
        compose.setContent {
            MaterialTheme(colorScheme = AppTheme.paperScheme()) {
                // The real screen: 12dp LazyColumn padding around the controls.
                Box(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    Column {
                        ChapterControlsRow(
                            display = { it },
                            page = 4,
                            pageCount = pageCount,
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
        if (pageCount <= 1) {
            // Single-page lists render no pager at all.
            compose.onNodeWithText("第 5 / 25 頁").assertDoesNotExist()
            return
        }
        val label = compose.onNodeWithText("第 5 / 25 頁", useUnmergedTree = true).getBoundsInRoot()
        // Content edge, not screen edge: the row lives inside the 12dp
        // screen padding, so a label clipped at the content edge must fail.
        assertTrue(
            "pager label out of bounds at width=$width fs=$fontScale: " +
                "[${label.left.value}..${label.right.value}] height=${(label.bottom - label.top).value}",
            label.left.value >= 11.5f && label.right.value <= width - 12f + 0.5f &&
                (label.bottom - label.top).value <= 30f * fontScale,
        )
        // Merged-tree nodes are the buttons themselves, but their bounds are
        // Material3's inner 40dp state-layer box; the 48dp touch target is
        // the *layout* size from minimumInteractiveComponentSize wrapping
        // it. So assert (a) nothing is clipped past the content edge (inner
        // right = layout right - 4dp, layout right edge is width - 12dp,
        // measured inner right is width - 16dp) and (b) adjacent button
        // centers are >= 47.5dp apart, which is the layout width (40dp
        // would give a 40dp center distance).
        val buttons = listOf("第一頁", "上一頁", "下一頁", "最後頁").map { desc ->
            desc to compose.onNodeWithContentDescription(desc).getBoundsInRoot()
        }
        for ((desc, b) in buttons) {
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

    @Test @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun fitsSmallPhone() {
        fontScale = 1f
        assertPagerFits()
    }

    @Test @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun fitsSmallPhoneLargeFont() {
        fontScale = 1.3f
        assertPagerFits()
    }

    @Test fun fitsNarrowPhone() {
        fontScale = 1f
        assertPagerFits()
    }

    @Test fun fitsNarrowPhoneLargeFont() {
        fontScale = 1.3f
        assertPagerFits()
    }

    @Test @Config(sdk = [34], qualifiers = "w393dp-h800dp-xhdpi")
    fun fitsTypicalPhoneLargeFont() {
        fontScale = 1.3f
        assertPagerFits()
    }

    @Test fun singlePageHidesPager() {
        fontScale = 1f
        assertPagerFits(pageCount = 1)
    }
}
