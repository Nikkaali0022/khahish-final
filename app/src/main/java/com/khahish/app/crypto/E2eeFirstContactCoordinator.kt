package com.khahish.app.crypto

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONObject

/**
 * Fail-closed first-contact bootstrap. It reserves the recipient's signed OTK
 * only after the recipient identity is already pinned locally, then persists
 * the sender's Olm session before exposing the initial ciphertext.
 *
 * This is a protocol coordinator, not yet the chat composer integration.
 * It creates an initial Olm PreKey message; callers must retain its exact
 * envelope for retry and must not invoke this again for the same logical send.
 */
class E2eeFirstContactCoordinator(
    context: Context,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val claimStore: E2eeOneTimeKeyClaim = E2eeOneTimeKeyClaim(auth),
    private val accountStore: KhahishOlmAccountStore = KhahishOlmAccountStore(context),
    private val trustStore: E2eeIdentityTrustStore = E2eeIdentityTrustStore(context, auth)
) {
    fun encryptInitialMessage(
        accountScope: String,
        recipient: SignedOlmKeyBundle.Verified,
        oneTimeKey: String,
        plaintext: String
    ): Task<KhahishOlmAccountStore.EncryptedText> {
        val senderUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before starting an encrypted session")
        require(accountScope == senderUid) {
            "Olm account scope must match the authenticated sender"
        }
        require(senderUid != recipient.ownerUid) {
            "Cannot create a one-to-one session with this account's own device"
        }
        // Verified is publicly constructible; re-check its signed bytes here.
        // Bind the original signature to the authenticated directory UID/device.
        val signedBytes = JSONObject()
            .put("signedPayload", recipient.signedPayload)
            .put("signature", recipient.signature)
            .toString()
        val checkedRecipient = SignedOlmKeyBundle.verify(
            signedBytes,
            expectedOwnerUid = recipient.ownerUid,
            expectedDeviceId = recipient.deviceId
        )
        check(checkedRecipient.identityFingerprint == recipient.identityFingerprint &&
            checkedRecipient.curve25519 == recipient.curve25519 &&
            checkedRecipient.ed25519 == recipient.ed25519 &&
            checkedRecipient.oneTimeKeys == recipient.oneTimeKeys &&
            checkedRecipient.fallbackKey == recipient.fallbackKey) {
            "Recipient bundle changed after signature verification"
        }
        require(oneTimeKey in checkedRecipient.oneTimeKeys) {
            "Selected OTK is not in the verified signed bundle"
        }

        require(plaintext.isNotEmpty() && plaintext.length <= 64 * 1024) {
            "Invalid encrypted text size"
        }

        val trust = trustStore.inspect(
            checkedRecipient.ownerUid, checkedRecipient.deviceId, checkedRecipient.identityFingerprint
        )
        check(trust.state == E2eeIdentityTrustStore.State.TRUSTED) {
            when (trust.state) {
                E2eeIdentityTrustStore.State.FIRST_CONTACT ->
                    "Recipient identity must be explicitly verified and pinned first"
                E2eeIdentityTrustStore.State.KEY_CHANGED ->
                    "Recipient identity changed; block encryption until re-verified"
                E2eeIdentityTrustStore.State.TRUSTED -> "Trusted"
            }
        }

        return claimStore.claim(checkedRecipient, oneTimeKey).onSuccessTask {
            // encryptText commits the encrypted session pickle before returning.
            Tasks.forResult(accountStore.encryptText(
                accountScope, checkedRecipient.curve25519, oneTimeKey, plaintext
            ))
        }
    }
}
