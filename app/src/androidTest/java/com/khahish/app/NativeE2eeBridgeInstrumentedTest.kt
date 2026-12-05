package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khahish.app.crypto.NativeE2eeBridge
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeE2eeBridgeInstrumentedTest {
    @Test
    fun nativeLibraryLoadsAndReturnsBuildInfo() {
        val info = NativeE2eeBridge.nativeBuildInfo()
        assertTrue(info.contains("feasibility build"))
        assertTrue(info.contains("encryption inactive"))
    }
}
