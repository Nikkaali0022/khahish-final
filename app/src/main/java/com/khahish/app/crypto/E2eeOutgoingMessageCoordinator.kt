package com.khahish.app.crypto

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth

/**
 * Fail-closed outgoing-message crypto boundary.
 *
 * This class returns only validated ciphertext envelopes. It does not write
 * Firestore documents or update chat previews; the caller must durably retain
 * the exact envelope and must never attach plaintext to an E2EE record.
 */
class E2eeOutgoingMessageCoordinator(
    context: Context,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val accountStore: KhahishOlmAccountStore = KhahishOlmAccountStore(context),
    private val trustStore: E2eeIdentityTrustStore = E2eeIdentityTrustStore(context, auth),
    private val firstContact: E2eeFirstContactCoordinator =
        E2eeFirstContactCoordinator(context, auth, accountStore = accountStore, trustStore = trustStore)
) {
    /**
     * Establishes the first Olm session using an OTK from the recipient's
     * verified signed bundle, then converts the exact ratchet output to an
     * envelope bound to the sender and recipient device IDs.
     */
    fun encryptFirstContact(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshot: SignedOlmKeyBundle.Verified,
        chatId: String,
        plaintext: String
    ): Task<E2eeMessageEnvelope> {
        val senderUid = requireAuthenticatedSender(accountScope, senderDeviceId)
        val recipient = SignedOlmKeyBundle.revalidateSnapshot(recipientSnapshot)
        require(recipient.ownerUid != senderUid) { "Cannot send to this account's own device" }
        requireTrusted(recipient)
        return firstContact.encryptInitialMessageWithKeyFallback(
            accountScope = accountScope,
            recipient = recipient,
            chatId = chatId,
            plaintext = plaintext
        ).continueWith { completed ->
            val encrypted = completed.getResult(Exception::class.java)
                ?: throw IllegalStateException("Olm encryption returned no ciphertext")
            E2eeMessageEnvelope.fromEncryptedText(
                senderDeviceId = senderDeviceId,
                recipientDeviceId = recipient.deviceId,
                encrypted = encrypted
            )
        }
    }

    /**
     * Encrypts a subsequent message on an existing session. A missing session,
     * changed recipient identity, or untrusted fingerprint fails closed.
     */
    fun encryptEstablishedSession(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshot: SignedOlmKeyBundle.Verified,
        sessionId: String,
        plaintext: String
    ): E2eeMessageEnvelope {
        requireAuthenticatedSender(accountScope, senderDeviceId)
        val recipient = SignedOlmKeyBundle.revalidateSnapshot(recipientSnapshot)
        require(recipient.ownerUid != auth.currentUser?.uid) {
            "Cannot send to this account's own device"
        }
        requireTrusted(recipient)
        val encrypted = accountStore.encryptTextInSession(accountScope, sessionId, plaintext)
        return E2eeMessageEnvelope.fromEncryptedText(
            senderDeviceId = senderDeviceId,
            recipientDeviceId = recipient.deviceId,
            encrypted = encrypted
        )
    }

    private fun requireAuthenticatedSender(accountScope: String, senderDeviceId: String): String {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before encrypting a message")
        require(accountScope == uid) { "Olm account scope does not match signed-in account" }
        require(senderDeviceId.matches(DEVICE_ID_PATTERN)) { "Invalid local E2EE device ID" }
        return uid
    }

    private fun requireTrusted(recipient: SignedOlmKeyBundle.Verified) {
        val status = trustStore.inspect(
            recipient.ownerUid, recipient.deviceId, recipient.identityFingerprint
        )
        check(status.state == E2eeIdentityTrustStore.State.TRUSTED) {
            when (status.state) {
                E2eeIdentityTrustStore.State.FIRST_CONTACT ->
                    "Recipient identity must be verified before sending encrypted messages"
                E2eeIdentityTrustStore.State.KEY_CHANGED ->
                    "Recipient identity changed; encrypted sending is blocked"
                E2eeIdentityTrustStore.State.TRUSTED -> "Trusted"
            }
        }
    }

    private companion object {
        val DEVICE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,80}$")
    }
}
