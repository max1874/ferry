package com.max1874.ferry

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageZoomTest {
    @Test fun fittedImageCannotPanIntoTheLetterboxAndZoomHasFiniteBounds() {
        val geometry = ImageZoomGeometry(800, 400, 400, 400)
        assertEquals(ImageZoomFrame(), geometry.panned(ImageZoomFrame(), 1000f, -1000f))
        assertEquals(ImageZoomFrame(8f), geometry.zoomed(ImageZoomFrame(), 1000f))
        assertEquals(ImageZoomFrame(), geometry.zoomed(ImageZoomFrame(2f, 100f, 100f), 0.1f))
        // At 2x the landscape image fills the viewport height exactly: no vertical drift.
        assertEquals(ImageZoomFrame(2f, 200f, 0f), geometry.panned(ImageZoomFrame(2f), 10000f, 10000f))
    }

    @Test fun zoomRetainsTheTouchedImagePointAndResizeReclampsPan() {
        val geometry = ImageZoomGeometry(800, 600, 400, 300)
        val before = ImageZoomFrame()
        val zoomed = geometry.zoomed(before, 3f, 40f, -30f)
        assertEquals(40f, (40f - zoomed.x) / zoomed.zoom, 0.001f)
        assertEquals(-30f, (-30f - zoomed.y) / zoomed.zoom, 0.001f)
        val panned = geometry.panned(zoomed, 10000f, -10000f)
        assertEquals(ImageZoomFrame(3f, 400f, -300f), panned)
        assertEquals(ImageZoomFrame(3f, 200f, 0f), ImageZoomGeometry(800, 600, 200, 600).clamped(panned))
        assertEquals(ImageZoomFrame(), ImageZoomGeometry(800, 600, 0, 0).clamped(panned))
    }

    @Test fun aSwipeStepsOrClosesOnlyAlongItsMainDirection() {
        assertEquals(ViewerSwipe.Step(1), viewerSwipe(-90f, 20f))
        assertEquals(ViewerSwipe.Step(-1), viewerSwipe(90f, -20f))
        assertEquals(ViewerSwipe.Close, viewerSwipe(40f, 120f))
        assertEquals(null, viewerSwipe(0f, -200f))
        assertEquals(null, viewerSwipe(60f, 80f))
    }
}
