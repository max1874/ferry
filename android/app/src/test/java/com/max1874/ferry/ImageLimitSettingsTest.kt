package com.max1874.ferry

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercise the real Settings dialog: the slider previews locally, then Save performs one CAS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageLimitSettingsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun changingTheSliderUpdatesTheExampleButOnlySaveChangesTheServer() {
        val device = FerryDevice("a".repeat(32), "Pixel", DeviceKind.ANDROID, "2026-12-06T13:17:00Z")
        var stored = FerryImageLimit.DEFAULT_BYTES
        val writes = mutableListOf<Pair<Long, Long>>()
        val service = FerryViewModelTest.FakeService().apply {
            joinResult = { AccessClaim(device, "token") }
            sessionInfoResult = { SessionInfo(device, features = ServerFeatures(imageLimit = true), maxImageBytes = stored) }
            accessResult = { false }
            imageLimitResult = { stored }
            setImageLimitResult = { value, expected -> writes += value to expected; stored = value; value }
        }
        val model = FerryViewModel(service, FerryViewModelTest.MemoryCredentials(), FerryViewModelTest.MemorySettings(),
            FerryViewModelTest.MemoryContentStore(), "Pixel")
        compose.setContent {
            MaterialTheme { SettingsScreen(model.state.collectAsState().value, model, onPickPhoto = {}) }
        }
        compose.runOnIdle { model.updateServerAddress("http://ferry.local"); model.connect() }
        compose.waitUntil { model.state.value.features.imageLimit }
        compose.runOnIdle { model.openSettings() }
        compose.waitUntil { model.state.value.imageLimit.loaded }
        val slider = compose.onNodeWithContentDescription("Maximum image size")
        val save = compose.onNodeWithContentDescription("Save maximum image size")
        save.assertIsNotEnabled()
        slider.performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { action -> assertTrue(action(32f)) }
        compose.onNodeWithContentDescription("Cove.jpg: a sheltered cove", useUnmergedTree = true).assertExists()
        compose.runOnIdle { assertTrue(writes.isEmpty()); assertEquals(FerryImageLimit.DEFAULT_BYTES, stored) }
        save.assertIsEnabled()
        slider.performSemanticsAction(SemanticsActions.SetProgress) { action -> assertTrue(action(1f)) }
        compose.onNodeWithText("Pier.jpg · 2 MiB · File").assertExists()
        compose.onNodeWithText("Cove.jpg · 24 MiB · File").assertExists()
        slider.performSemanticsAction(SemanticsActions.SetProgress) { action -> assertTrue(action(32f)) }
        save.performScrollTo().performClick()
        compose.waitUntil { model.state.value.maxImageBytes == 32L * FerryImageLimit.MIB && !model.state.value.imageLimit.busy }
        compose.runOnIdle { assertEquals(listOf((32L * FerryImageLimit.MIB) to FerryImageLimit.DEFAULT_BYTES), writes) }
        save.assertIsNotEnabled()
        compose.onNode(isDialog()).saveUiScreenshot("android-image-size-settings.png")
        compose.onNodeWithText("Example · Two photos, one send").performScrollTo()
        compose.onNode(isDialog()).saveUiScreenshot("android-timeline-image-preview.png")
        compose.runOnIdle { model.disconnect() }
    }
}
