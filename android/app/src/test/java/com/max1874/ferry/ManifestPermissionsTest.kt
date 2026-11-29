package com.max1874.ferry

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestPermissionsTest {
    // JobScheduler throws when a job with a network constraint is scheduled by an app
    // that does not hold ACCESS_NETWORK_STATE: the app then crashes as soon as the job is set up.
    @Test
    fun networkConstrainedJobHasItsPermission() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val job = File("src/main/java/com/max1874/ferry/NotificationJob.kt").readText()
        if ("setRequiredNetworkType" in job) {
            assertTrue(manifest.contains("android.permission.ACCESS_NETWORK_STATE"))
        }
        assertTrue("The install permission was removed on purpose", !manifest.contains("REQUEST_INSTALL_PACKAGES"))
    }
}
