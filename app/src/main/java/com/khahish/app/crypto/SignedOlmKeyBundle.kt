package com.khahish.app.crypto

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Strict client-side validation for the signed public portion of an Olm device bundle.
 * Verification proves the bundle was signed by its embedded identity; the caller must
 * separately bind/trust that identity to the authenticated UID + device ID.
 */
object SignedOlmKeyBundle {
    data class Verified(
        val ownerUid: String,
        val deviceId: String,
        val curve25519: String,
        val ed25519: String,
        val oneTimeKeys: List<String>,
        val fallbackKey: String?,
        val signedPayload: String,
        val signature: String,
        val identityFingerprint: String
    )

    fun verify(
        encodedBundle: String,
        expectedOwnerUid: String? = null,
        expectedDeviceId: String? = null
    ): Verified {
        require(encodedBundle.length in 1..32_768) { "Key bundle size is invalid" }
        val outer = JSONObject(encodedBundle)
        require(outer.keys().asSequence().toSet() == setOf("signedPayload", "signature")) {
            "Unexpected signed bundle fields"
        }
        val payload = outer.getString("signedPayload")
        val signature = outer.getString("signature")
        require(payload.length in 1..24_000 && signature.length in 1..256)
        val body = JSONObject(payload)
        require(body.keys().asSequence().toSet() ==
            setOf("ownerUid", "deviceId", "curve25519", "ed25519", "oneTimeKeys", "fallbackKey", "algorithm")) {
            "Unexpected signed payload fields"
        }
        require(body.getString("algorithm") == "m.olm.v1") { "Unsupported Olm algorithm" }
        val ownerUid = body.getString("ownerUid")
        val deviceId = body.getString("deviceId")
        require(ownerUid.isNotBlank() && ownerUid.length <= 128) { "Invalid signed owner UID" }
        require(deviceId.matches(DEVICE_ID_PATTERN)) { "Invalid signed device ID" }
        require(expectedOwnerUid == null || ownerUid == expectedOwnerUid) { "Bundle owner UID does not match directory owner" }
        require(expectedDeviceId == null || deviceId == expectedDeviceId) { "Bundle device ID does not match directory path" }
        val curve = body.getString("curve25519")
        val ed = body.getString("ed25519")
        require(curve.matches(KEY_PATTERN) && ed.matches(KEY_PATTERN)) { "Malformed identity key" }
        val otks = body.getJSONArray("oneTimeKeys")
        require(otks.length() in 1..100 && otks.length() == otks.toSetStrings().distinct().size) {
            // Outbound-session creation currently requires a claimed OTK. Until
            // fallback-key session creation is implemented, accepting an empty
            // list here would create a "verified" but unusable recipient bundle.
            "Recipient bundle must contain 1..100 unique one-time keys"
        }
        val keys = (0 until otks.length()).map { otks.getString(it) }
        require(keys.all { it.matches(KEY_PATTERN) }) { "Malformed one-time key" }
        val fallback = if (body.isNull("fallbackKey")) null else body.getString("fallbackKey")
        require(fallback == null || fallback.matches(KEY_PATTERN)) { "Malformed fallback key" }
        check(NativeE2eeBridge.nativeVerifyEd25519Signature(ed, payload, signature)) {
            "Key bundle signature is invalid"
        }
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest((curve + ":" + ed).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return Verified(ownerUid, deviceId, curve, ed, keys, fallback, payload, signature, fingerprint)
    }

    /**
     * Revalidates a public Verified snapshot before sensitive operations. Data
     * classes are caller-constructible/copyable, so never rely on the wrapper
     * alone as proof that its fields still match the signed bytes.
     */
    fun revalidateSnapshot(snapshot: Verified): Verified {
        val encoded = JSONObject()
            .put("signedPayload", snapshot.signedPayload)
            .put("signature", snapshot.signature)
            .toString()
        val checked = verify(
            encoded,
            expectedOwnerUid = snapshot.ownerUid,
            expectedDeviceId = snapshot.deviceId
        )
        check(checked.identityFingerprint == snapshot.identityFingerprint &&
            checked.curve25519 == snapshot.curve25519 &&
            checked.ed25519 == snapshot.ed25519 &&
            checked.oneTimeKeys == snapshot.oneTimeKeys &&
            checked.fallbackKey == snapshot.fallbackKey) {
            "Verified key bundle snapshot does not match its signed payload"
        }
        return checked
    }

    private fun JSONArray.toSetStrings(): List<String> =
        (0 until length()).map { getString(it) }

    private val KEY_PATTERN = Regex("^[A-Za-z0-9+/]{43}=$")
    private val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
}
