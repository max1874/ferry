package com.max1874.ferry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadsTest {
    private val saved = SavedDownload("a.pdf", "content://media/downloads/7")

    @Test fun progressThenFinishMarksTheRowSaved() {
        var d = Downloads().start("m1", "a.pdf", 1000, token = 1)
        assertEquals(DownloadBanner("Downloading a.pdf…", "0%", 0, running = true), d.banner)
        d = d.progress("m1", 1, 420)
        assertEquals(42, d.active["m1"]?.percent)
        d = d.finish("m1", 1, saved, 1000)
        assertTrue(d.active.isEmpty())
        assertEquals(saved, d.saved["m1"])
        assertEquals(DownloadBanner("Download complete · 1000 B", "a.pdf", null, running = false), d.banner)
    }

    @Test fun aStaleOrDroppedRunCannotMoveTheBarOrMarkTheRow() {
        val first = Downloads().start("m1", "a.pdf", 1000, token = 1)
        val dropped = first.drop("m1", 1)
        assertSame(dropped, dropped.progress("m1", 1, 900))
        assertSame(dropped, dropped.finish("m1", 1, saved))
        assertSame(dropped, dropped.fail("m1", 1, "late"))
        assertTrue(dropped.saved.isEmpty()); assertNull(dropped.outcome)

        // Replaced by a newer run of the same row: the old run's callbacks are ignored.
        val replaced = dropped.start("m1", "a.pdf", 1000, token = 2)
        assertSame(replaced, replaced.progress("m1", 1, 900))
        assertSame(replaced, replaced.finish("m1", 1, saved))
        assertSame(replaced, replaced.drop("m1", 1))
        assertEquals(0L, replaced.active["m1"]?.written)
    }

    @Test fun aGroupZipIsIndeterminateAndReportsItsWrittenSize() {
        var d = Downloads().start(GROUP_DOWNLOAD + "b", "Ferry group.zip", null, token = 3).progress(GROUP_DOWNLOAD + "b", 3, 3L shl 20)
        assertEquals(DownloadBanner("Downloading Ferry group.zip…", "3.0 MiB", null, running = true), d.banner)
        d = d.finish(GROUP_DOWNLOAD + "b", 3, saved)
        assertEquals("Download complete · 3.0 MiB", d.banner?.title)
    }

    @Test fun severalDownloadsShareOneBannerAndAFailureShowsItsReason() {
        var d = Downloads().start("m1", "a.pdf", 100, 1).start(GROUP_DOWNLOAD + "b", "g.zip", null, 2).progress("m1", 1, 50)
        assertEquals(DownloadBanner("Downloading 2 files…", null, null, running = true), d.banner)
        d = d.fail(GROUP_DOWNLOAD + "b", 2, "Server offline")
        assertEquals("Downloading a.pdf…", d.banner?.title) // A running download takes the banner first.
        d = d.drop("m1", 1)
        assertEquals(DownloadBanner("Download failed", "g.zip: Server offline", null, running = false, failed = true), d.banner)
        assertEquals(Downloads(), d.dismiss(2).copy())
        assertSame(d, d.dismiss(1))
    }

    @Test fun uploadProgressMovesThroughTheQueue() {
        var bar = UploadProgress(1, 1, 3, "a", 0, 0, 100, 500)
        bar = bar.copy(written = 100)
        assertTrue(bar.bodySent)
        bar = bar.next("b", 300).copy(written = 150)
        assertEquals("Sending 2 of 3: b", bar.label)
        assertEquals(50, bar.percent)
        assertTrue(!bar.bodySent)
        assertNull(UploadProgress(1, 1, 2, "a", 0, 10, null, null).percent) // An unknown size: indeterminate.
    }

    @Test fun theUploadBodyReportsEveryChunkWritten() {
        val seen = mutableListOf<Long>()
        val out = java.io.ByteArrayOutputStream()
        java.io.ByteArrayInputStream(ByteArray(150_000)).copyUploadTo(out, 150_000, kotlin.coroutines.EmptyCoroutineContext) { seen += it }
        assertEquals(listOf(65_536L, 131_072L, 150_000L), seen)
        assertEquals(150_000, out.size())
    }

    @Test fun theSendQueueNamesHowManyFilesAreReady() {
        assertEquals("1 file ready to send", readyLabel(1))
        assertEquals("3 files ready to send", readyLabel(3))
    }
}
