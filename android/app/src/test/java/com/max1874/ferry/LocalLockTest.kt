package com.max1874.ferry

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalLockTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun lockRecordIsAtomicBoundedAndNeverStoresThePassword() {
        val store = FileLockStore(temp.root)
        assertNull(store.read())
        val record = OpeningPassword.create("local secret")
        assertTrue(!record.contains("local secret"))
        store.replace(record)
        assertTrue(OpeningPassword.verify(store.read()!!, "local secret"))
        assertTrue(!OpeningPassword.verify(store.read()!!, "incorrect"))
        File(temp.root, "opening-lock").writeText("x".repeat(128))
        assertThrows(IllegalArgumentException::class.java) { store.read() }
        store.replace(record)
        store.replace(null)
        assertNull(store.read())
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }
}
