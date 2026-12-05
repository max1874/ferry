package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Actual JPEG decoder and matrix pixels; android.jar stubs cannot catch an orientation regression. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InlinePreviewOrientationTest {
    @Test fun jpegOrientationChangesDisplayedPixelsButNeverOriginalBytes() {
        val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
        val source = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        for (y in 0 until source.height) for (x in 0 until source.width) {
            source.setPixel(x, y, colors[(if (y < 20) 0 else 2) + if (x < 40) 0 else 1])
        }
        val encoded = ByteArrayOutputStream().also { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 100, it)) }.toByteArray()
        source.recycle()
        val expected = listOf(
            intArrayOf(0, 1, 2, 3), intArrayOf(1, 0, 3, 2), intArrayOf(3, 2, 1, 0), intArrayOf(2, 3, 0, 1),
            intArrayOf(0, 2, 1, 3), intArrayOf(2, 0, 3, 1), intArrayOf(3, 1, 2, 0), intArrayOf(1, 3, 0, 2),
        )
        for (orientation in 1..8) {
            val original = withOrientation(encoded, orientation)
            val unchanged = original.clone()
            val decoded = decodeInlinePreview(original)
            assertNotNull("EXIF orientation $orientation must decode", decoded)
            decoded!!
            assertEquals("width for orientation $orientation", if (orientation >= 5) 40 else 80, decoded.width)
            assertEquals("height for orientation $orientation", if (orientation >= 5) 80 else 40, decoded.height)
            val positions = listOf(1 to 1, 3 to 1, 1 to 3, 3 to 3)
            positions.forEachIndexed { quadrant, (x, y) ->
                val actual = decoded.getPixel(decoded.width * x / 4, decoded.height * y / 4)
                val wanted = colors[expected[orientation - 1][quadrant]]
                for (channel in listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)) {
                    assertTrue("quadrant $quadrant of orientation $orientation has the wrong pixel: $actual",
                        kotlin.math.abs(channel(actual) - channel(wanted)) <= 8)
                }
            }
            assertArrayEquals("Preview must preserve uploaded/downloaded bytes", unchanged, original)
            decoded.recycle()
        }
        val plain = decodeInlinePreview(encoded)!!
        assertEquals(80, plain.width)
        assertEquals(40, plain.height)
        plain.recycle()
    }

    private fun withOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        // A single TIFF SHORT entry in a JPEG APP1 block; the compressed raster is unchanged.
        val exif = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
            .put(byteArrayOf(69, 120, 105, 102, 0, 0)).putShort(0x4d4d).putShort(42).putInt(8)
            .putShort(1).putShort(0x0112).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0).putInt(0).array()
        return jpeg.copyOfRange(0, 2) + byteArrayOf(0xff.toByte(), 0xe1.toByte(), 0, 34) + exif + jpeg.copyOfRange(2, jpeg.size)
    }
}
