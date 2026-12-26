package com.max1874.ferry

import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PathPermission
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.PatternMatcher
import android.os.Process
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 36])
class SharePermissionTest {
    private val receipt = Uri.parse("content://bank/receipt.pdf")
    private val receiver = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
            assertEquals(Process.myPid(), pid)
            assertEquals(Process.myUid(), uid)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, modeFlags)
            return if (uri == receipt) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }

    @Test fun explicitGrantWorksWithoutFlagsOrCallerLookup() {
        assertTrue(receiver.canReadSharedUri(receipt) { error("The chooser need not be the provider") })
        val other = Uri.parse("content://bank/second.pdf")
        assertFalse(receiver.canReadSharedUri(other) { false })
        assertTrue(receiver.canReadSharedUri(other) { true })
    }

    @Test fun onlyUnrestrictedProviderPathsCanRelyOnPublicAccess() {
        val provider = ProviderInfo()
        assertFalse(provider.allowsPublicRead(receipt))
        provider.exported = true
        assertTrue(provider.allowsPublicRead(receipt))
        provider.readPermission = "bank.permission.READ"
        assertFalse(provider.allowsPublicRead(receipt))
        provider.readPermission = null
        provider.pathPermissions = arrayOf(PathPermission("/receipt.pdf", PatternMatcher.PATTERN_LITERAL, "bank.permission.READ", null))
        assertFalse(provider.allowsPublicRead(receipt))
        assertTrue(provider.allowsPublicRead(Uri.parse("content://bank/public.pdf")))
    }

    @Test fun privateCameraAndLocalFilesCannotBeSharedBack() {
        val camera = "${receiver.packageName}.camera"
        for (uri in listOf("content://$camera/item", "content://0@${camera.uppercase()}/item", "file:///private")) {
            assertFalse(receiver.canReadSharedUri(Uri.parse(uri)) { true })
        }
    }
}
