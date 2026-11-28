package com.max1874.ferry

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerStorageTest {
    @Test fun measuresUsedNotFreeIncludingEmptyAndFullVolumes() {
        assertEquals(0.0, ServerStorage(8, 8).usedPercent, 0.0)
        assertEquals(100.0, ServerStorage(0, 8).usedPercent, 0.0)
        assertEquals(62.5, ServerStorage(3, 8).usedPercent, 0.0)
        assertEquals(50.0, ServerStorage(Long.MAX_VALUE / 2, Long.MAX_VALUE).usedPercent, 1e-12)
    }

    @Test fun exactStopsClampAtEachEndAndInterpolateEachRgbChannel() {
        fun check(p: Double, r: Int, g: Int, b: Int) = assertEquals("$p%", 0xff000000.toInt() or (r shl 16) or (g shl 8) or b, storageArgb(p))
        for (p in listOf(0.0, 40.0, 50.0)) check(p, 33, 119, 222)
        check(55.0, 100, 112, 209); check(60.0, 166, 104, 196)
        check(64.0, 193, 136, 125); check(68.0, 220, 168, 54)
        check(70.0, 221, 170, 48); check(71.0, 222, 171, 45); check(74.0, 224, 174, 36)
        check(77.0, 224, 172, 27); check(80.0, 223, 170, 17)
        check(87.5, 222, 117, 49)
        for (p in listOf(95.0, 99.0, 100.0)) check(p, 220, 64, 81)
    }
}
