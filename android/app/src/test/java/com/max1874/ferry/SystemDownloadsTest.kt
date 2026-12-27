package com.max1874.ferry

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SystemDownloadsTest {
    @Test fun localLocksHideNamesAndFailureDetailsAndUnreadableLocksFailClosed() {
        var record: String? = null
        var unreadable = false
        val lock = object : LockStore {
            override fun read(): String? { if (unreadable) error("unreadable"); return record }
            override fun replace(value: String?) { record = value }
        }
        assertFalse(downloadPreviewsHidden(lock))
        assertEquals("private-report.pdf", downloadContent("private-report.pdf", DownloadStage.Done, false).title)
        record = "configured local lock"
        assertTrue(downloadPreviewsHidden(lock))
        for (stage in DownloadStage.entries) {
            val content = downloadContent("private-report.pdf", stage, downloadPreviewsHidden(lock), "private failure detail")
            assertEquals("Ferry", content.title)
            assertFalse(content.text.contains("private"))
        }
        record = null; unreadable = true
        assertTrue(downloadPreviewsHidden(lock))
    }

    @Test fun notificationOpenResolvesTypesAndAlwaysRoutesApkToDownloads() {
        val lookup: (String) -> String? = { mapOf("pdf" to "application/pdf", "png" to "image/png")[it] }
        assertEquals(APK_MIME, downloadMimeType("Ferry-1.2.APK", lookup))
        assertEquals("application/pdf", downloadMimeType("report.final.pdf", lookup))
        assertNull(downloadMimeType("README", lookup))
        assertNull(downloadMimeType("trailing.", lookup))
        assertEquals(DownloadOpen.Downloads(true), downloadOpen("file.apk", lookup) { true })
        assertEquals(DownloadOpen.View("image/png"), downloadOpen("photo.png", lookup) { true })
        assertEquals(DownloadOpen.Choose, downloadOpen("notes.unknown", lookup) { true })
        assertEquals(DownloadOpen.Downloads(false), downloadOpen("notes.unknown", lookup) { false })
        assertEquals(DownloadOpen.Downloads(false), downloadOpen("photo.png", lookup) { false })
        assertTrue(downloadDoneText(DownloadOpen.Downloads(true)).contains("tap it there to install"))
        assertTrue(downloadDoneText(null).contains("Downloads folder"))
    }

    @Test fun progressAndNotificationStagesHaveDistinctFeedback() {
        assertEquals(0L, downloadStep(0, 400))
        assertEquals(50L, downloadStep(200, 400))
        assertEquals(100L, downloadStep(400, 400))
        assertEquals(100L, downloadStep(0, 0))
        assertEquals(0L, downloadStep(1_048_575, null))
        assertEquals(1L, downloadStep(1_048_576, null))
        val running = downloadNotice(DownloadStage.Running)
        val done = downloadNotice(DownloadStage.Done)
        assertTrue(running.ongoing)
        assertFalse(running.opens)
        assertFalse(done.ongoing)
        assertTrue(done.opens)
        assertNotEquals(running.channel, done.channel)
        assertEquals(listOf("Open"), done.actions)
    }

    @Test fun completedTransferIsPublishedBeforeSuccessAndNeverDeletesAnotherEntry() = runTest {
        val host = TestDownloadHost()
        val content = CleanupContent()
        val uri = host.create("notes.md")
        val written = mutableListOf<Long>()
        publishDownload(host, content, "one", "notes.md", uri, 100, { written += it }) { report ->
            report(1); report(1); report(50); report(100)
            assertFalse(host.events.any { it.startsWith("publish") || it.startsWith("finished") })
        }
        assertEquals(listOf(0L, 1L, 50L, 100L), written)
        assertTrue(host.events.indexOf("publish $uri") < host.events.indexOf("finished one $uri"))
        assertTrue(content.deleted.isEmpty())
    }

    @Test fun cancellationRemovesOnlyTheOwnedPendingEntryWithoutPublishingIt() = runTest {
        val host = TestDownloadHost()
        val content = CleanupContent()
        val uri = host.create("file.txt")
        val gate = CompletableDeferred<Unit>()
        val job = launch {
            publishDownload(host, content, "one", "file.txt", uri, 10) { report -> report(5); gate.await() }
        }
        runCurrent()
        job.cancel()
        runCurrent()
        assertEquals(listOf(uri), content.deleted)
        assertFalse(host.events.any { it.startsWith("publish") || it.startsWith("finished") })
        assertTrue(host.events.contains("dismiss one"))
    }

    @Test fun failedTransferAndFailedPublicationRemoveTheirPendingEntry() = runTest {
        for (publicationFails in listOf(false, true)) {
            val host = TestDownloadHost().apply {
                if (publicationFails) publishError = IllegalStateException("provider unavailable")
            }
            val content = CleanupContent()
            val uri = host.create("group.zip")
            try {
                publishDownload(host, content, "zip", "group.zip", uri, null) {
                    if (!publicationFails) throw FerryProtocolException("unsealed ZIP")
                }
                fail("expected failure")
            } catch (_: Exception) {}
            assertEquals(listOf(uri), content.deleted)
            assertFalse(host.events.any { it.startsWith("finished") })
            assertTrue(host.events.any { it.startsWith("failed zip") })
        }
    }

    @Test fun notificationDenialStillPublishesAndDoesNotPostAFalseFailure() = runTest {
        val host = TestDownloadHost(notifications = false)
        val content = CleanupContent()
        val uri = host.create("file.txt")
        publishDownload(host, content, "one", "file.txt", uri, 0) {}
        assertTrue(host.events.contains("publish $uri"))
        assertTrue(host.events.contains("dismiss one"))
        assertFalse(host.events.any { it.startsWith("failed") || it.startsWith("finished") })
        assertTrue(content.deleted.isEmpty())
    }

    @Test fun aNotificationFailureCannotUndoAPublishedFile() = runTest {
        val host = TestDownloadHost().apply { noticeError = SecurityException("notifications disabled") }
        val content = CleanupContent()
        val uri = host.create("file.txt")
        publishDownload(host, content, "one", "file.txt", uri, 0) {}
        assertTrue(host.events.contains("publish $uri"))
        assertTrue(content.deleted.isEmpty())
    }

    private class CleanupContent : ContentStore {
        val deleted = mutableListOf<String>()
        override suspend fun describe(uri: String) = SelectedContent(uri, "file", "application/octet-stream", 0)
        override fun open(uri: String) = ByteArrayInputStream(byteArrayOf())
        override fun create(uri: String) = ByteArrayOutputStream()
        override fun delete(uri: String): Boolean { deleted += uri; return true }
    }
}

internal class TestDownloadHost(var notifications: Boolean = true) : DownloadHost {
    val events = mutableListOf<String>()
    var publishError: Exception? = null
    var noticeError: Exception? = null
    private var next = 0
    override val available = true
    override fun create(name: String): String {
        val uri = "content://media/downloads/${++next}"
        events += "create $name $uri"
        return uri
    }
    override fun createPhoto(name: String, mediaType: String): String {
        val uri = "content://media/images/${++next}"
        events += "create photo $name $mediaType $uri"
        return uri
    }
    override fun publish(uri: String) { publishError?.let { throw it }; events += "publish $uri" }
    override fun notifies() = notifications
    override fun requestable() = false
    override fun open(name: String, uri: String) { events += "open $name $uri" }
    override fun progress(key: String, name: String, written: Long, total: Long?) { events += "progress $key $written/$total" }
    override fun finished(key: String, name: String, uri: String) { noticeError?.let { throw it }; events += "finished $key $uri" }
    override fun failed(key: String, name: String, reason: String) { events += "failed $key $reason" }
    override fun dismiss(key: String) { events += "dismiss $key" }
    override fun privacyChanged() { events += "privacy changed" }
}
