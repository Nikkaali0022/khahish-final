package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khahish.app.crypto.E2eeDeviceIdStore
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class E2eeDeviceIdStoreInstrumentedTest {
    @Test
    fun deviceIdIsStableAcrossStoreRecreationAndScopedPerFirebaseUid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferenceName = "e2ee_device_id_test_" + UUID.randomUUID().toString().replace("-", "")
        val uidA = "test-user-a-" + UUID.randomUUID()
        val uidB = "test-user-b-" + UUID.randomUUID()
        val store = E2eeDeviceIdStore(context, preferenceName)
        try {
            val first = store.getOrCreate(uidA)
            assertTrue(first.matches(Regex("^[A-Za-z0-9_-]{8,80}$")))
            assertEquals(first, E2eeDeviceIdStore(context, preferenceName).getOrCreate(uidA))
            assertNotEquals(first, store.getOrCreate(uidB))
            store.clear(uidA)
            val reset = E2eeDeviceIdStore(context, preferenceName).getOrCreate(uidA)
            assertNotEquals("Account reset must not silently reuse the old installation identity", first, reset)
            assertEquals(reset, store.getOrCreate(uidA))
        } finally {
            store.clear(uidA)
            store.clear(uidB)
            context.getSharedPreferences(preferenceName, 0).edit().clear().commit()
        }
    }
}
