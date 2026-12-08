package com.khahish.app.crypto

import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.security.MessageDigest

/**
 * Atomic, single-use reservation of a recipient's published Olm one-time key.
 *
 * Call only after SignedOlmKeyBundle.verify() and the local fingerprint trust
 * gate have both succeeded. A successful reservation is intentionally not
 * released: recovering from a crash by reusing a claimed OTK risks replay and
 * key reuse. The caller must fetch a fresh bundle when a reservation conflicts.
 */
class E2eeOneTimeKeyClaim(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    fun claim(
        verifiedBundle: SignedOlmKeyBundle.Verified,
        oneTimeKey: String,
        chatId: String
    ): Task<Void> {
        val claimantUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before claiming an Olm one-time key")
        require(verifiedBundle.ownerUid.isNotBlank())
        require(chatId.isNotBlank() && chatId.length <= 128 && !chatId.contains('/')) {
            "Invalid chat ID for OTK reservation"
        }
        require(verifiedBundle.deviceId.matches(DEVICE_ID_PATTERN))
        require(claimantUid != verifiedBundle.ownerUid) {
            "Do not claim a one-time key from your own device"
        }
        require(oneTimeKey.matches(KEY_PATTERN)
            && verifiedBundle.oneTimeKeys.contains(oneTimeKey)) {
            "One-time key is not part of the verified recipient bundle"
        }

        val keyId = sha256Hex(oneTimeKey)
        val chatRef = firestore.collection("chats").document(chatId)
        val claimRef = firestore.collection("users")
            .document(verifiedBundle.ownerUid)
            .collection("e2eeDevices")
            .document(verifiedBundle.deviceId)
            .collection("oneTimeKeyClaims")
            .document(keyId)

        val deviceRef = firestore.collection("users")
            .document(verifiedBundle.ownerUid)
            .collection("e2eeDevices")
            .document(verifiedBundle.deviceId)

        return firestore.runTransaction { transaction ->
            // Re-read the live signed directory entry in this same transaction.
            // This prevents stale clients from claiming a key after its bundle
            // has been rotated, and serializes claims against OTK replenishment.
            val device = transaction.get(deviceRef)
            check(device.exists()
                && device.getString("deviceId") == verifiedBundle.deviceId
                && device.getString("protocol") == E2eeDeviceDirectory.PROTOCOL) {
                "Recipient E2EE device is no longer published"
            }
            val payload = device.getString("signedPayload")
                ?: throw IllegalStateException("Recipient signed key payload is missing")
            val signature = device.getString("signature")
                ?: throw IllegalStateException("Recipient key signature is missing")
            val liveBundle = SignedOlmKeyBundle.verify(
                org.json.JSONObject().put("signedPayload", payload).put("signature", signature).toString(),
                verifiedBundle.ownerUid,
                verifiedBundle.deviceId
            )
            check(device.getString("identityFingerprint") == liveBundle.identityFingerprint
                && liveBundle.identityFingerprint == verifiedBundle.identityFingerprint
                && liveBundle.oneTimeKeys.contains(oneTimeKey)) {
                "Recipient key is no longer in the current signed directory bundle"
            }

            val chat = transaction.get(chatRef)
            check(chat.exists()) { "Chat does not exist; cannot reserve an OTK" }
            val members = chat.get("members") as? List<*>
            check(members != null && members.size == 2
                && members.contains(claimantUid) && members.contains(verifiedBundle.ownerUid)
                && chat.getBoolean("isGroup") != true) {
                "OTK reservation must be for the authenticated user's one-to-one chat"
            }
            val existing = transaction.get(claimRef)
            check(!existing.exists()) {
                "This Olm one-time key has already been claimed; fetch a fresh bundle"
            }
            transaction.set(claimRef, mapOf(
                "ownerUid" to verifiedBundle.ownerUid,
                "deviceId" to verifiedBundle.deviceId,
                "keyId" to keyId,
                "chatId" to chatId,
                "claimantUid" to claimantUid,
                "createdAt" to FieldValue.serverTimestamp()
            ))
            null
        }
    }

    /**
     * Atomically reserves one OTK for each recipient device in a single
     * multi-device first-contact operation. All live device bundles and claim
     * documents are read before any write, so Firestore commits either the
     * complete reservation set or none of it.
     */
    data class ClaimTarget(
        val verifiedBundle: SignedOlmKeyBundle.Verified,
        val oneTimeKey: String
    )

    fun claimBatch(
        targets: List<ClaimTarget>,
        chatId: String
    ): Task<Void> {
        val claimantUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before claiming Olm one-time keys")
        require(targets.isNotEmpty() && targets.size <= 100) {
            "Multi-device OTK claim must contain 1..100 recipient devices"
        }
        require(chatId.isNotBlank() && chatId.length <= 128 && !chatId.contains('/')) {
            "Invalid chat ID for OTK reservation"
        }
        val checked = targets.map { target ->
            val bundle = SignedOlmKeyBundle.revalidateSnapshot(target.verifiedBundle)
            require(bundle.ownerUid != claimantUid) {
                "Do not claim one-time keys from your own account in recipient fan-out"
            }
            require(bundle.deviceId.matches(DEVICE_ID_PATTERN))
            require(target.oneTimeKey.matches(KEY_PATTERN) &&
                bundle.oneTimeKeys.contains(target.oneTimeKey)) {
                "One-time key is not part of its verified recipient bundle"
            }
            bundle to target.oneTimeKey
        }
        val ownerUids = checked.map { it.first.ownerUid }.distinct()
        require(ownerUids.size == 1) { "Batch OTK claim must target one recipient account" }
        require(checked.map { it.first.deviceId }.distinct().size == checked.size) {
            "Batch OTK claim contains duplicate recipient devices"
        }

        val ownerUid = ownerUids.single()
        val chatRef = firestore.collection("chats").document(chatId)
        val deviceRefs = checked.map { (bundle, _) ->
            firestore.collection("users").document(ownerUid)
                .collection("e2eeDevices").document(bundle.deviceId)
        }
        val claimRefs = checked.map { (bundle, key) ->
            firestore.collection("users").document(ownerUid)
                .collection("e2eeDevices").document(bundle.deviceId)
                .collection("oneTimeKeyClaims").document(sha256Hex(key))
        }
        require(claimRefs.map { it.path }.distinct().size == claimRefs.size) {
            "Batch OTK claim contains duplicate key reservations"
        }

        return firestore.runTransaction { transaction ->
            val chat = transaction.get(chatRef)
            val devices = deviceRefs.map(transaction::get)
            val claims = claimRefs.map(transaction::get)

            val members = chat.get("members") as? List<*>
            check(chat.exists() && members != null && members.size == 2
                && members.contains(claimantUid) && members.contains(ownerUid)
                && chat.getBoolean("isGroup") != true) {
                "OTK batch reservation requires a valid one-to-one chat"
            }

            checked.forEachIndexed { index, (bundle, key) ->
                val device = devices[index]
                check(device.exists()
                    && device.getString("deviceId") == bundle.deviceId
                    && device.getString("protocol") == E2eeDeviceDirectory.PROTOCOL) {
                    "Recipient device is no longer published"
                }
                val payload = device.getString("signedPayload")
                    ?: throw IllegalStateException("Recipient signed key payload is missing")
                val signature = device.getString("signature")
                    ?: throw IllegalStateException("Recipient key signature is missing")
                val live = SignedOlmKeyBundle.verify(
                    org.json.JSONObject().put("signedPayload", payload)
                        .put("signature", signature).toString(),
                    ownerUid,
                    bundle.deviceId
                )
                check(device.getString("identityFingerprint") == live.identityFingerprint
                    && live.identityFingerprint == bundle.identityFingerprint
                    && live.oneTimeKeys.contains(key)) {
                    "Recipient device key changed during atomic OTK reservation"
                }
                check(!claims[index].exists()) {
                    "An OTK in this multi-device reservation was already claimed; refresh all keys"
                }
            }

            checked.forEachIndexed { index, (bundle, key) ->
                transaction.set(claimRefs[index], mapOf(
                    "ownerUid" to ownerUid,
                    "deviceId" to bundle.deviceId,
                    "keyId" to sha256Hex(key),
                    "chatId" to chatId,
                    "claimantUid" to claimantUid,
                    "createdAt" to FieldValue.serverTimestamp()
                ))
            }
            null
        }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private companion object {
        private val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
        private val KEY_PATTERN = Regex("^[A-Za-z0-9+/]{43}=$")
    }
}
