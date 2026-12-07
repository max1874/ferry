package com.max1874.ferry

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import java.io.File

/** Opt-in review images from the actual rendered UI; ordinary test runs do not write files. */
internal fun uiScreenshotDirectory(): File? {
    val path = System.getenv("FERRY_SCREENSHOTS") ?: System.getProperty("ferry.screenshots") ?: return null
    if (path.isBlank()) return null
    val directory = File(path).canonicalFile
    require(directory.path.startsWith("/tmp/")) { "FERRY_SCREENSHOTS must name a directory under /tmp" }
    return directory
}

internal fun SemanticsNodeInteraction.saveUiScreenshot(name: String) {
    val directory = uiScreenshotDirectory() ?: return
    check(directory.isDirectory || directory.mkdirs()) { "Could not create $directory" }
    val bitmap = captureToImage().asAndroidBitmap()
    File(directory, name).outputStream().use {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "Could not save $name" }
    }
}
