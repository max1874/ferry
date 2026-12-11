package com.max1874.ferry

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GalleryReadPriorityTest {
    @Test fun newSelectionSkipsQueuedGalleryWorkAndPreservesRenderedThumbnailOwnership() = runTest {
        val device = FerryDevice("0123456789abcdef0123456789abcdef", "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z")
        val fake = FerryViewModelTest.FakeService().apply { joinResult = { AccessClaim(device, "token") } }
        val gate = CompletableDeferred<Unit>()
        val reads = mutableListOf<String>()
        val forgotten = mutableListOf<String>()
        val service = object : FerryService by fake {
            override suspend fun thumbnail(endpoint: ServerEndpoint, token: String, message: FerryMessage.File): ByteArray {
                reads += "preview:" + message.id
                if (message.id == "active") gate.await()
                throw FerryProtocolException("fixture image unavailable")
            }
            override suspend fun attachment(endpoint: ServerEndpoint, token: String, file: FerryFile): ByteArray {
                reads += "full:" + file.downloadUrl.substringAfterLast('/')
                throw FerryProtocolException("fixture image unavailable")
            }
            override fun forgetImagePreview(endpoint: ServerEndpoint, token: String, id: String) { forgotten += id }
        }
        fun row(id: String) = FerryMessage.File(id, 1, "Pixel", DeviceKind.ANDROID, "2026-08-30T10:00:00Z",
            FerryFile("$id.png", "image/png", 4, "/api/v1/files/$id"))
        val model = FerryViewModel(service, FerryViewModelTest.MemoryCredentials(), FerryViewModelTest.MemorySettings(),
            FerryViewModelTest.MemoryContentStore(), "Pixel", this, StandardTestDispatcher(testScheduler))
        model.updateServerAddress("http://10.0.0.2:42817")
        model.connect(); runCurrent()
        val releaseRow = model.retainImage("rendered")
        var releaseGallery: () -> Unit = {}
        try {
            model.loadImage(row("active")); runCurrent()
            val previous = model.retainGalleryImages(listOf("previous", "obsolete", "rendered"))
            model.loadFullImage(row("previous"))
            model.loadImage(row("obsolete"), explicitlyRequested = true)
            model.loadImage(row("rendered"), explicitlyRequested = true)
            runCurrent()
            releaseGallery = model.retainGalleryImages(listOf("selected"))
            previous() // An old window's release must not cancel the replacement window.
            model.loadFullImage(row("selected"))
            runCurrent()
            assertEquals(listOf("preview:active"), reads)

            gate.complete(Unit); runCurrent()
            assertEquals(listOf("preview:active", "full:selected", "preview:rendered"), reads)
            assertTrue(model.state.value.images.containsKey("rendered"))
            assertEquals(setOf("selected"), model.state.value.fullImages.keys)
            assertTrue("Selection changes never invalidate persistent thumbnails", forgotten.isEmpty())
            releaseGallery()
            assertTrue(model.state.value.images.containsKey("rendered"))
            assertTrue(model.state.value.fullImages.isEmpty())
        } finally {
            gate.complete(Unit)
            releaseGallery()
            releaseRow()
            model.disconnect()
        }
    }
}
