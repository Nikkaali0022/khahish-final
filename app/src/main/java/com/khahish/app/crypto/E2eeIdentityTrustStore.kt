package com.khahish.app.crypto

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import java.security.MessageDigest

/**
 * Local first-contact fingerprint pinning.
 *
 * This store never trusts a key merely because its signature is valid. Call
 * pinFirstContact only after the UI has shown the fingerprint and the user
 * explicitly confirmed it. A changed fingerprint is reported as a hard
 * mismatch; replacePin requires a separate explicit verification action.
 *
 * This class is a security primitive, not yet wired into the chat send flow.
 */
class E2eeIdentityTrustStore(
    context: Context,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    preferenceFile: String = "khahish_e2ee_identity_trust"
) {
    enum class State { FIRST_CONTACT, TRUSTED, KEY_CHANGED }

    data class IdentityStatus(
        val state: State,
        val pinnedFingerprint: String?,
        val presentedFingerprint: String
    )

    private val preferences = context.applicationContext
        .getSharedPreferences(preferenceFile, Context.MODE_PRIVATE)

    @Synchronized
    fun inspect(ownerUid: String, deviceId: String, fingerprint: String): IdentityStatus {
        validateIdentity(ownerUid, deviceId, fingerprint)
        val pinned = preferences.getString(storageKey(ownerUid, deviceId), null)
        return when {
            pinned == null -> IdentityStatus(State.FIRST_CONTACT, null, fingerprint)
            MessageDigest.isEqual(
                pinned.toByteArray(Charsets.US_ASCII),
                fingerprint.toByteArray(Charsets.US_ASCII)
            ) -> IdentityStatus(State.TRUSTED, pinned, fingerprint)
            else -> IdentityStatus(State.KEY_CHANGED, pinned, fingerprint)
        }
    }

    /** Pin only an unpinned device after explicit first-contact verification in UI. */
    @Synchronized
    fun pinFirstContact(ownerUid: String, deviceId: String, fingerprint: String) {
        requireSignedInUser()
        validateIdentity(ownerUid, deviceId, fingerprint)
        val key = storageKey(ownerUid, deviceId)
        check(!preferences.contains(key)) {
            "Identity already pinned; key changes require explicit re-verification"
        }
        check(preferences.edit().putString(key, fingerprint).commit()) {
            "Could not persist verified E2EE identity"
        }
    }

    /**
     * Replace a changed pin only after a separate identity verification flow
     * confirms the displayed new fingerprint. expectedOldFingerprint prevents
     * stale screens from overwriting a newer trust decision.
     */
    @Synchronized
    fun replacePinAfterExplicitVerification(
        ownerUid: String,
        deviceId: String,
        expectedOldFingerprint: String,
        newlyVerifiedFingerprint: String
    ) {
        requireCurrentUser(ownerUid)
        validateIdentity(ownerUid, deviceId, expectedOldFingerprint)
        validateIdentity(ownerUid, deviceId, newlyVerifiedFingerprint)
        check(expectedOldFingerprint != newlyVerifiedFingerprint) {
            "Fingerprint is unchanged"
        }
        val key = storageKey(ownerUid, deviceId)
        check(preferences.getString(key, null) == expectedOldFingerprint) {
            "Pinned identity changed while verification was in progress"
        }
        check(preferences.edit().putString(key, newlyVerifiedFingerprint).commit()) {
            "Could not save re-verified E2EE identity"
        }
    }

    private fun requireSignedInUser() {
        check(!auth.currentUser?.uid.isNullOrBlank()) {
            "Sign in before making an E2EE identity trust decision"
        }
    }

    private fun validateIdentity(ownerUid: String, deviceId: String, fingerprint: String) {
        require(ownerUid.isNotBlank() && ownerUid.length <= 128)
        require(deviceId.matches(DEVICE_ID_PATTERN))
        require(fingerprint.matches(FINGERPRINT_PATTERN)) {
            "Fingerprint must be a 32-byte SHA-256 hex value"
        }
    }

    private fun storageKey(ownerUid: String, deviceId: String): String {
        val localUid = auth.currentUser?.uid ?: "signed-out"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((localUid + "\u0000" + ownerUid + "\u0000" + deviceId).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "trusted_device_$digest"
    }

    companion object {
        private val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
        private val FINGERPRINT_PATTERN = Regex("^[a-f0-9]{64}$")
    }
}
