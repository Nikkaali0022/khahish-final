package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khahish.app.crypto.E2eeIdentityTrustStore
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class E2eeIdentityTrustStoreInstrumentedTest {
    @Test
    fun unpinnedIdentityIsNeverReportedTrustedAndChangedKeyIsBlocked() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "e2ee_trust_test_" + UUID.randomUUID().toString().replace("-", "")
        val prefs = context.getSharedPreferences(prefsName, 0)
        val uid = "test-owner"
        val deviceId = "device_123456"
        val oldFingerprint = "a".repeat(64)
        val newFingerprint = "b".repeat(64)
        val localUid = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: "signed-out"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((localUid + "\u0000" + uid + "\u0000" + deviceId).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val store = E2eeIdentityTrustStore(context, preferenceFile = prefsName)

        try {
            assertEquals(
                E2eeIdentityTrustStore.State.FIRST_CONTACT,
                store.inspect(uid, deviceId, oldFingerprint).state
            )
            prefs.edit().putString("trusted_device_$digest", oldFingerprint).commit()
            assertEquals(
                E2eeIdentityTrustStore.State.TRUSTED,
                store.inspect(uid, deviceId, oldFingerprint).state
            )
            val changed = store.inspect(uid, deviceId, newFingerprint)
            assertEquals(E2eeIdentityTrustStore.State.KEY_CHANGED, changed.state)
            assertEquals(oldFingerprint, changed.pinnedFingerprint)
            assertEquals(newFingerprint, changed.presentedFingerprint)
        } finally {
            prefs.edit().clear().commit()
        }
    }


    @Test
    fun revocationRequiresCurrentPinAndReturnsDeviceToFirstContact() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "e2ee_trust_revoke_" + UUID.randomUUID().toString().replace("-", "")
        val prefs = context.getSharedPreferences(prefsName, 0)
        val uid = "test-owner"
        val deviceId = "device_123456"
        val fingerprint = "c".repeat(64)
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance()
        val localUid = auth.currentUser?.uid ?: "signed-out"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((localUid + "\u0000" + uid + "\u0000" + deviceId).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val store = E2eeIdentityTrustStore(context, auth, prefsName)

        try {
            prefs.edit().putString("trusted_device_$digest", fingerprint).commit()
            if (auth.currentUser == null) {
                assertThrows(IllegalStateException::class.java) {
                    store.revokePinAfterExplicitConfirmation(uid, deviceId, fingerprint)
                }
            } else {
                assertThrows(IllegalStateException::class.java) {
                    store.revokePinAfterExplicitConfirmation(uid, deviceId, "d".repeat(64))
                }
                assertEquals(E2eeIdentityTrustStore.State.TRUSTED,
                    store.inspect(uid, deviceId, fingerprint).state)
                store.revokePinAfterExplicitConfirmation(uid, deviceId, fingerprint)
                assertEquals(E2eeIdentityTrustStore.State.FIRST_CONTACT,
                    store.inspect(uid, deviceId, fingerprint).state)
            }
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun malformedFingerprintIsRejected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = E2eeIdentityTrustStore(context, preferenceFile = "e2ee_trust_invalid_test")
        assertThrows(IllegalArgumentException::class.java) {
            store.inspect("owner", "device_123456", "not-a-fingerprint")
        }
    }
}
