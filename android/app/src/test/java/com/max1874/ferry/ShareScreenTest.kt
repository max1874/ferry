package com.max1874.ferry

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShareScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reviewRequiresATimelineAndKeepsCancelSeparateFromSend() {
        val work = TimelineInfo("b".repeat(32), "Receipts")
        val review = ShareState.Review("https://ferry.example", listOf("Payment receipt.pdf · 42 KB", "Photo.jpg · 1.2 MB"),
            null, listOf(TimelineInfo("default", "Default"), work, TimelineInfo("c".repeat(32), "Photos")))
        val state = mutableStateOf(review)
        val dark = mutableStateOf(false)
        var sends = 0
        var cancels = 0
        compose.setContent {
            FerryTheme(darkTheme = dark.value) {
                ShareScreen(state.value, { id -> state.value = review.copy(target = review.timelines.single { it.id == id }) },
                    { sends++ }, {}, { cancels++ })
            }
        }
        compose.onNodeWithText("Send").assertIsNotEnabled()
        compose.onRoot().saveUiScreenshot("share-choose-light.png")
        compose.onNodeWithText("Receipts").performClick().assertIsSelected()
        compose.onRoot().saveUiScreenshot("share-review-light.png")
        compose.runOnIdle { dark.value = true }
        compose.onNodeWithText("Receipts").assertIsSelected()
        compose.onRoot().saveUiScreenshot("share-review-dark.png")
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(1, cancels); assertEquals(0, sends) }
        compose.onNodeWithText("Send").performClick()
        compose.runOnIdle { assertEquals(1, sends) }
    }
}
