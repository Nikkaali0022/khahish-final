package com.khahish.app.crypto

import android.content.Context
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Stable installation-level E2EE device identifier, scoped to the signed-in
 * Firebase UID. It contains no user information and is not an authentication
 * secret. Keep it stable so published device records and Olm sessions remain
 * addressable across app restarts.
 */
class E2eeDeviceIdStore(
    context: Context,
    private val preferencesName: String = "khahish_e2ee_device_identity"
) {
    private val preferences = context.applicationContext
        .getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    @Synchronized
    fun getOrCreate(firebaseUid: String): String {
        require(firebaseUid.isNotBlank() && firebaseUid.length <= 128) {
            "Invalid Firebase user ID"
        }
        val key = preferenceKey(firebaseUid)
        preferences.getString(key, null)?.let { existing ->
            check(existing.matches(DEVICE_ID_PATTERN)) {
                "Stored E2EE device identifier is invalid; do not silently replace it"
            }
            return existing
        }

        val random = ByteArray(18).also(SecureRandom()::nextBytes)
        val deviceId = Base64.encodeToString(
            random,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        check(deviceId.matches(DEVICE_ID_PATTERN))
        check(preferences.edit().putString(key, deviceId).commit()) {
            "Could not persist stable E2EE device identifier"
        }
        return deviceId
    }

    /** Remove only this account's local device identifier during account reset. */
    @Synchronized
    fun clear(firebaseUid: String) {
        require(firebaseUid.isNotBlank() && firebaseUid.length <= 128)
        check(preferences.edit().remove(preferenceKey(firebaseUid)).commit()) {
            "Could not clear E2EE device identifier"
        }
    }

    private fun preferenceKey(uid: String): String = "device_" + MessageDigest.getInstance("SHA-256")
        .digest(uid.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

    private companion object {
        val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}
