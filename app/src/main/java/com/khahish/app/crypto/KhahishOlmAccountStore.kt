package com.khahish.app.crypto

import android.content.Context
import android.util.Base64
import com.khahish.app.KhahishKeyVault
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/** Keystore-protected persistence for one vodozemac account. This does not encrypt chat messages. */
class KhahishOlmAccountStore(
    context: Context,
    private val preferenceFile: String = "khahish_olm_account_state"
) {
    data class Identity(val curve25519: String, val ed25519: String)

    private val appContext = context.applicationContext
    private val vault = KhahishKeyVault(appContext)
    private val preferences = appContext.getSharedPreferences(preferenceFile, Context.MODE_PRIVATE)

    @Synchronized
    fun loadOrCreate(accountScope: String): Identity {
        validateScope(accountScope)
        val storageKey = storageKey(accountScope)
        val alias = keyAlias(accountScope)
        val aad = associatedData(accountScope)
        val encoded = preferences.getString(storageKey, null)
        if (encoded != null) {
            val outer = JSONObject(String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8))
            val blob = KhahishKeyVault.EncryptedBlob(
                outer.getInt("v"),
                Base64.decode(outer.getString("iv"), Base64.NO_WRAP),
                Base64.decode(outer.getString("ct"), Base64.NO_WRAP)
            )
            val bundle = JSONObject(String(vault.decrypt(alias, blob, aad), Charsets.UTF_8))
            return parseIdentity(NativeE2eeBridge.nativeRestoreAccountIdentity(
                bundle.getString("pickle"), bundle.getString("pickleKey")
            ))
        }

        val pickleKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val pickleKeyHex = pickleKey.joinToString("") { String.format("%02x", it) }
        val encryptedPickle = NativeE2eeBridge.nativeCreateAccount(pickleKeyHex)
        val clearBundle = JSONObject()
            .put("schema", BUNDLE_SCHEMA)
            .put("pickleKey", pickleKeyHex)
            .put("pickle", encryptedPickle)
            .toString().toByteArray(Charsets.UTF_8)

        val blob = vault.encrypt(alias, clearBundle, aad)
        val outer = JSONObject()
            .put("v", blob.version)
            .put("iv", Base64.encodeToString(blob.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(blob.ciphertext, Base64.NO_WRAP))
        val persisted = Base64.encodeToString(outer.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        check(preferences.edit().putString(storageKey, persisted).commit()) {
            "Could not persist encrypted Olm account state"
        }
        return parseIdentity(NativeE2eeBridge.nativeRestoreAccountIdentity(encryptedPickle, pickleKeyHex))
    }

    @Synchronized
    fun deleteAccount(accountScope: String) {
        validateScope(accountScope)
        check(preferences.edit().remove(storageKey(accountScope)).commit()) {
            "Could not remove local Olm account record"
        }
        vault.deleteKey(keyAlias(accountScope))
    }

    private fun parseIdentity(json: String): Identity {
        val value = JSONObject(json)
        return Identity(value.getString("curve25519"), value.getString("ed25519"))
    }

    private fun storageKey(scope: String) = "account_" + digest(scope)
    private fun keyAlias(scope: String) = "olm." + digest(scope).take(60)
    private fun associatedData(scope: String) =
        ("khahish:olm-account:" + BUNDLE_SCHEMA + ":" + digest(scope)).toByteArray(Charsets.UTF_8)

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { String.format("%02x", it) }

    private fun validateScope(scope: String) {
        require(scope.isNotBlank() && scope.length <= 256) { "Invalid local account scope" }
    }

    private companion object {
        const val BUNDLE_SCHEMA = 1
    }
}
