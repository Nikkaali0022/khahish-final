package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khahish.app.crypto.NativeE2eeBridge
import java.util.UUID
import javax.crypto.AEADBadTagException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun keystoreVaultEncryptsAndRestoresAcrossInstances() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vault = KhahishKeyVault(context)
        val alias = "instrumented.${UUID.randomUUID()}"
        val aad = "khahish-test-account-v1".toByteArray()
        val secret = "vodozemac-account-pickle-fixture".toByteArray()

        try {
            val blob = vault.encrypt(alias, secret, aad)
            assertFalse(secret.contentEquals(blob.ciphertext))
            assertArrayEquals(secret, KhahishKeyVault(context).decrypt(alias, blob, aad))
            assertTrue(vault.hasKey(alias))
        } finally {
            vault.deleteKey(alias)
        }
        assertFalse(vault.hasKey(alias))
    }

    @Test
    fun keystoreVaultRejectsModifiedCiphertextAndWrongAssociatedData() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vault = KhahishKeyVault(context)
        val alias = "tamper.${UUID.randomUUID()}"
        val aad = "account-state".toByteArray()
        val blob = vault.encrypt(alias, "private-state".toByteArray(), aad)

        try {
            val changed = blob.ciphertext.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            val tampered = blob.copy(ciphertext = changed)
            try {
                vault.decrypt(alias, tampered, aad)
                throw AssertionError("Tampered ciphertext must not decrypt")
            } catch (_: AEADBadTagException) {
                // Expected authenticated-encryption rejection.
            }

            try {
                vault.decrypt(alias, blob, "different-associated-data".toByteArray())
                throw AssertionError("Wrong associated data must not decrypt")
            } catch (_: AEADBadTagException) {
                // Expected authenticated-encryption rejection.
            }
        } finally {
            vault.deleteKey(alias)
        }
    }
    @Test
    fun signedDeviceBundleVerifiesUidDeviceBindingAndPrekeys() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = "bundle-test-" + UUID.randomUUID().toString()
        val deviceId = "test-device-" + UUID.randomUUID().toString().take(12)
        val store = com.khahish.app.crypto.KhahishOlmAccountStore(
            context, "e2ee_bundle_test_" + UUID.randomUUID().toString().replace("-", "")
        )
        try {
            store.loadOrCreate(scope)
            val signed = store.exportSignedPublicKeyBundle(scope, deviceId)
            val verified = com.khahish.app.crypto.SignedOlmKeyBundle.verify(
                signed, expectedOwnerUid = scope, expectedDeviceId = deviceId
            )
            assertTrue(verified.oneTimeKeys.isNotEmpty())
            assertTrue(verified.fallbackKey != null)
            assertFalse(verified.identityFingerprint.isBlank())
            try {
                com.khahish.app.crypto.SignedOlmKeyBundle.verify(
                    signed, expectedOwnerUid = scope + "-wrong", expectedDeviceId = deviceId
                )
                throw AssertionError("Bundle must reject a mismatched authenticated UID")
            } catch (_: IllegalArgumentException) {
                // Expected strict UID binding rejection.
            }
        } finally {
            store.deleteAccount(scope)
        }
    }

    @Test
    fun signedBundleRejectsWrongDeviceAndAlteredPayload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = "bundle-integrity-" + UUID.randomUUID().toString()
        val device = "device-" + UUID.randomUUID().toString().take(12)
        val store = com.khahish.app.crypto.KhahishOlmAccountStore(
            context, "e2ee_integrity_test_" + UUID.randomUUID().toString().replace("-", "")
        )
        try {
            store.loadOrCreate(scope)
            val signed = org.json.JSONObject(store.exportSignedPublicKeyBundle(scope, device))
            val payload = signed.getString("signedPayload")
            val signature = signed.getString("signature")
            try {
                com.khahish.app.crypto.SignedOlmKeyBundle.verify(
                    signed.toString(), expectedOwnerUid = scope, expectedDeviceId = device + "_wrong"
                )
                throw AssertionError("Device path mismatch must reject")
            } catch (_: IllegalArgumentException) {
                // Expected fail-closed binding check.
            }

            val alteredPayload = payload.replace("\"algorithm\":\"m.olm.v1\"", "\"algorithm\":\"m.olm.v2\"")
            val altered = org.json.JSONObject()
                .put("signedPayload", alteredPayload)
                .put("signature", signature)
            try {
                com.khahish.app.crypto.SignedOlmKeyBundle.verify(
                    altered.toString(), expectedOwnerUid = scope, expectedDeviceId = device
                )
                throw AssertionError("Changing signed bytes must invalidate signature")
            } catch (_: IllegalStateException) {
                // Expected signature or protocol validation failure.
            }
        } finally {
            store.deleteAccount(scope)
        }
    }


    @Test
    fun verifiedBundleSnapshotCannotBeMutatedAfterSignatureCheck() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = "snapshot-check-" + UUID.randomUUID()
        val device = "device-" + UUID.randomUUID().toString().take(12)
        val store = com.khahish.app.crypto.KhahishOlmAccountStore(
            context, "e2ee_snapshot_test_" + UUID.randomUUID().toString().replace("-", "")
        )
        try {
            store.loadOrCreate(scope)
            val signed = store.exportSignedPublicKeyBundle(scope, device)
            val original = com.khahish.app.crypto.SignedOlmKeyBundle.verify(
                signed, expectedOwnerUid = scope, expectedDeviceId = device
            )
            val checked = com.khahish.app.crypto.SignedOlmKeyBundle.revalidateSnapshot(original)
            assertEquals(original.identityFingerprint, checked.identityFingerprint)

            val modified = original.copy(curve25519 = original.ed25519)
            try {
                com.khahish.app.crypto.SignedOlmKeyBundle.revalidateSnapshot(modified)
                throw AssertionError("Mutated verified key snapshot must be rejected")
            } catch (_: IllegalStateException) {
                // Expected: mutable caller snapshot does not match its signature.
            }
        } finally {
            store.deleteAccount(scope)
        }
    }
}
