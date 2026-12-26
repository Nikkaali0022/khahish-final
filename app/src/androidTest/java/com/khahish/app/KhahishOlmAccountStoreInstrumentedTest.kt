package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khahish.app.crypto.KhahishOlmAccountStore
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KhahishOlmAccountStoreInstrumentedTest {
    @Test
    fun accountIdentitySurvivesEncryptedLocalStoreRecreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefName = "e2ee_store_test_" + UUID.randomUUID().toString().replace("-", "")
        val scope = "test-user-" + UUID.randomUUID()
        val store = KhahishOlmAccountStore(context, prefName)
        try {
            val first = store.loadOrCreate(scope)
            val savedValue = context.getSharedPreferences(prefName, 0)
                .getString("account_" + java.security.MessageDigest.getInstance("SHA-256")
                    .digest(scope.toByteArray()).joinToString("") { String.format("%02x", it) }, null)
            assertFalse("Persistent record must not contain plaintext identity key", savedValue!!.contains(first.curve25519))

            val restored = KhahishOlmAccountStore(context, prefName).loadOrCreate(scope)
            assertEquals(first.curve25519, restored.curve25519)
            assertEquals(first.ed25519, restored.ed25519)
        } finally {
            store.deleteAccount(scope)
            context.getSharedPreferences(prefName, 0).edit().clear().commit()
        }
    }
}
