package com.max1874.ferry

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComposerDraftStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = ComposerDraftScope("http://10.0.0.2:42817", "a".repeat(32), "default")

    @Test fun filesPreserveExactTextAcrossStoreRecreationAndIsolateEveryScope() {
        val directory = temp.newFolder()
        val store = FileComposerDraftStore(directory)
        val scopes = listOf(first, first.copy(timeline = "b".repeat(32)),
            first.copy(device = "c".repeat(32)), first.copy(origin = "http://10.0.0.3:42817"))
        scopes.forEachIndexed { index, key -> store.write(key, "  Draft $index\n日本語 🛶\n") }
        val reopened = FileComposerDraftStore(directory)
        assertTrue(reopened.hasDrafts(first.origin, first.device))
        assertTrue(!reopened.hasDrafts(first.origin, "f".repeat(32)))
        scopes.forEachIndexed { index, key -> assertEquals("  Draft $index\n日本語 🛶\n", reopened.read(key)) }
        reopened.write(first, "")
        assertNull(FileComposerDraftStore(directory).read(first))
        assertEquals("  Draft 1\n日本語 🛶\n", reopened.read(scopes[1]))
    }

    @Test fun utf8LimitRejectsOversizeAndInvalidTextWithoutTruncatingOrReplacingTheSavedDraft() {
        val store = FileComposerDraftStore(temp.newFolder())
        val boundary = "é".repeat(MAX_COMPOSER_DRAFT_BYTES / 2)
        store.write(first, boundary)
        assertEquals(boundary, store.read(first))
        assertTrue(runCatching { store.write(first, boundary + "é") }.isFailure)
        assertTrue(runCatching { store.write(first, "\uD800") }.isFailure)
        assertEquals(boundary, store.read(first))
    }

    @Test fun unknownIdentityRetirementRequiresTheSameCredentialFingerprint() {
        val store = FileComposerDraftStore(temp.newFolder())
        val current = first.copy(device = "c".repeat(32))
        store.write(first, "old profile")
        store.write(current, "new profile")
        store.activate(current.origin, current.device, composerCredentialFingerprint("new token"))
        store.retire(current.origin)
        store.retire(current.origin, credentialFingerprint = composerCredentialFingerprint("old token"))
        assertEquals("new profile", store.read(current))
        assertEquals("old profile", store.read(first))
        store.retire(current.origin, credentialFingerprint = composerCredentialFingerprint("new token"))
        assertNull(store.read(current))
        assertEquals("old profile", store.read(first))
    }

    @Test fun unreadableSavedDataIsAnErrorAndRetirementOnlyRemovesTheSpecifiedIdentity() {
        val directory = temp.newFolder()
        val store = FileComposerDraftStore(directory)
        val otherTimeline = first.copy(timeline = "b".repeat(32))
        val otherDevice = first.copy(device = "c".repeat(32))
        val otherOrigin = first.copy(origin = "http://10.0.0.3:42817")
        for (key in listOf(first, otherTimeline, otherDevice, otherOrigin)) store.write(key, key.timeline)
        store.activate(first.origin, first.device, composerCredentialFingerprint("token-a"))
        store.activate(otherDevice.origin, otherDevice.device, composerCredentialFingerprint("token-c"))
        store.retire(first.origin, first.device)
        assertNull(store.read(first))
        assertNull(store.read(otherTimeline))
        assertEquals("default", store.read(otherDevice))
        assertEquals("default", store.read(otherOrigin))
        store.retire(first.origin, credentialFingerprint = composerCredentialFingerprint("token-c")) // A cold-start 401 retires only the last authenticated owner.
        assertNull(store.read(otherDevice))
        assertEquals("default", store.read(otherOrigin))
        val remaining = directory.walkTopDown().single { it.isFile && it.extension == "txt" }
        remaining.writeBytes(byteArrayOf(0xc3.toByte(), 0x28))
        assertTrue(runCatching { store.read(otherOrigin) }.isFailure)
        assertTrue(remaining.exists())
    }
}
