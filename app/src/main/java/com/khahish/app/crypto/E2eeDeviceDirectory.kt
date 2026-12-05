package com.khahish.app.crypto

import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions

/**
 * Publishes only the authenticated user's public Olm device material.
 *
 * This component does not make a contact trusted and does not enable message
 * encryption. Callers must surface identity verification before using fetched
 * keys for a new session.
 */
class E2eeDeviceDirectory(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    /**
     * Validates the local account's signed bundle before publishing it.
     * accountScope is deliberately required to equal Firebase UID so one
     * authenticated user cannot accidentally publish another local account.
     * deviceId must be stable and persisted by the caller.
     */
    fun publishOwnDevice(
        accountStore: KhahishOlmAccountStore,
        accountScope: String,
        deviceId: String
    ): Task<Void> {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before publishing E2EE keys")
        require(accountScope == uid) { "Olm account scope does not match signed-in account" }
        require(deviceId.matches(DEVICE_ID_PATTERN)) { "Invalid E2EE device ID" }

        val signedBundle = accountStore.exportSignedPublicKeyBundle(accountScope)
        val verified = SignedOlmKeyBundle.verify(signedBundle)
        val document = firestore.collection("users")
            .document(uid)
            .collection("e2eeDevices")
            .document(deviceId)

        return firestore.runTransaction { transaction ->
            val existing = transaction.get(document)
            if (existing.exists()) {
                check(existing.getString("deviceId") == deviceId) {
                    "Stored E2EE device ID does not match document path"
                }
                check(existing.getString("identityFingerprint") == verified.identityFingerprint) {
                    "This device identity changed; require explicit re-verification/new device registration"
                }
                check(existing.getString("protocol") == PROTOCOL) {
                    "Stored E2EE protocol is not supported"
                }
            }

            val data = hashMapOf<String, Any>(
                "deviceId" to deviceId,
                "protocol" to PROTOCOL,
                "signedPayload" to verified.signedPayload,
                "signature" to verified.signature,
                "identityFingerprint" to verified.identityFingerprint,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (existing.exists()) {
                data["createdAt"] = existing.get("createdAt")
                    ?: throw IllegalStateException("Device record has no creation timestamp")
            } else {
                data["createdAt"] = FieldValue.serverTimestamp()
            }
            transaction.set(document, data, SetOptions.merge())
            null
        }
    }

    companion object {
        const val PROTOCOL = "m.olm.v1"
        private val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}
