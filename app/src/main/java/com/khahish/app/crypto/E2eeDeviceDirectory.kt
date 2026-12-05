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

        // Keep a small local OTK reserve. Persist generated keys before the
        // upload so network failures cannot lose private keys or reuse them.
        accountStore.ensureOneTimeKeyPool(accountScope)
        val signedBundle = accountStore.exportSignedPublicKeyBundle(accountScope, deviceId)
        val verified = SignedOlmKeyBundle.verify(signedBundle, uid, deviceId)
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
                // Keep the currently published signed OTK bundle stable on normal
                // app relaunch/login. Refresh/replenishment needs its own verified
                // server-key-count lifecycle; blindly replacing this record can
                // invalidate still-unclaimed keys.
                false
            } else {
                val data = hashMapOf<String, Any>(
                    "deviceId" to deviceId,
                    "protocol" to PROTOCOL,
                    "signedPayload" to verified.signedPayload,
                    "signature" to verified.signature,
                    "identityFingerprint" to verified.identityFingerprint,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                transaction.set(document, data, SetOptions.merge())
                true
            }
        }.onSuccessTask { newlyPublished ->
            // Only acknowledge keys included in the newly committed directory
            // bundle; existing records are deliberately left unchanged.
            if (newlyPublished) accountStore.markOneTimeKeysPublished(accountScope)
            com.google.android.gms.tasks.Tasks.forResult<Void>(null)
        }
    }

    /**
     * Fetches and cryptographically validates a device bundle, including its
     * signed UID/device binding and the directory path. This only verifies
     * authenticity; caller must compare identityFingerprint against the
     * locally pinned fingerprint or show first-contact verification.
     */
    fun fetchDeviceBundle(ownerUid: String, deviceId: String): Task<SignedOlmKeyBundle.Verified> {
        require(ownerUid.isNotBlank() && ownerUid.length <= 128)
        require(deviceId.matches(DEVICE_ID_PATTERN)) { "Invalid E2EE device ID" }
        check(auth.currentUser != null) { "Sign in before reading E2EE directory" }

        val document = firestore.collection("users")
            .document(ownerUid)
            .collection("e2eeDevices")
            .document(deviceId)
        return document.get().continueWith { completed ->
            val snapshot = completed.getResult(Exception::class.java)
                ?: throw IllegalStateException("E2EE device directory returned no document")
            check(snapshot.exists()) { "Recipient has not published an E2EE device" }
            check(snapshot.getString("deviceId") == deviceId) { "Directory device ID mismatch" }
            check(snapshot.getString("protocol") == PROTOCOL) { "Unsupported E2EE protocol" }
            val payload = snapshot.getString("signedPayload")
                ?: throw IllegalStateException("Signed key payload is missing")
            val signature = snapshot.getString("signature")
                ?: throw IllegalStateException("Key signature is missing")
            val verified = SignedOlmKeyBundle.verify(
                org.json.JSONObject()
                    .put("signedPayload", payload)
                    .put("signature", signature)
                    .toString(),
                ownerUid,
                deviceId
            )
            check(snapshot.getString("identityFingerprint") == verified.identityFingerprint) {
                "Directory fingerprint does not match signed identity"
            }
            verified
        }
    }

    /**
     * Lists and verifies every published device for a recipient. This is
     * discovery only: callers must display each fingerprint and obtain an
     * explicit local trust decision before using any returned key.
     */
    fun fetchDeviceBundles(ownerUid: String): Task<List<SignedOlmKeyBundle.Verified>> {
        require(ownerUid.isNotBlank() && ownerUid.length <= 128)
        check(auth.currentUser != null) { "Sign in before reading E2EE directory" }
        return firestore.collection("users")
            .document(ownerUid)
            .collection("e2eeDevices")
            .get()
            .continueWith { completed ->
                val snapshot = completed.getResult(Exception::class.java)
                    ?: throw IllegalStateException("E2EE device directory returned no result")
                snapshot.documents.map { document ->
                    val deviceId = document.getString("deviceId")
                        ?: throw IllegalStateException("Directory device ID is missing")
                    check(document.id == deviceId) { "Directory device path mismatch" }
                    check(document.getString("protocol") == PROTOCOL) {
                        "Unsupported E2EE protocol in recipient device directory"
                    }
                    val payload = document.getString("signedPayload")
                        ?: throw IllegalStateException("Signed key payload is missing")
                    val signature = document.getString("signature")
                        ?: throw IllegalStateException("Key signature is missing")
                    val verified = SignedOlmKeyBundle.verify(
                        org.json.JSONObject()
                            .put("signedPayload", payload)
                            .put("signature", signature)
                            .toString(),
                        ownerUid,
                        deviceId
                    )
                    check(document.getString("identityFingerprint") == verified.identityFingerprint) {
                        "Directory fingerprint does not match signed identity"
                    }
                    verified
                }
            }
    }

    companion object {
        const val PROTOCOL = "m.olm.v1"
        private val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}
