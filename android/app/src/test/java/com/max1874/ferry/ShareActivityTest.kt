package com.max1874.ferry

import android.content.Intent
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 36])
class ShareActivityTest {
    @Test fun aShareThatCannotBeTakenSaysSoOverTheSourceAppAndCloses() {
        val activity = Robolectric.buildActivity(ShareActivity::class.java, Intent(Intent.ACTION_SEND).setType("image/png")).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("No screen of its own", activity.window.isFloating)
        assertEquals("No readable file, text or link was shared. Try sharing from the source app again.", ShadowToast.getTextOfLatestToast())
        assertTrue(activity.isFinishing)
    }
}
