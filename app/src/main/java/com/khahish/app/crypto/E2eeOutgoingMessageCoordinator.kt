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
     * Creates an independent first-contact Olm envelope for every published
     * device belonging to the same recipient account. Each device gets its
     * own OTK claim and ratchet session; ciphertext is never copied between
     * devices. The returned list is all-or-fail so callers cannot accidentally
     * send a partial device fan-out as if it were complete.
     *
     * This method is for initial session establishment only. Later messages
     * must use each device's corresponding established session separately.
     */
    fun encryptInitialMessageForDevices(
        accountScope: String,
        senderDeviceId: String,
        recipientSnapshots: List<SignedOlmKeyBundle.Verified>,
        chatId: String,
        plaintext: String
    ): Task<List<E2eeMessageEnvelope>> {
        require(recipientSnapshots.isNotEmpty()) { "Recipient has no published E2EE devices" }
        val verified = recipientSnapshots.map(SignedOlmKeyBundle::revalidateSnapshot)
        val recipientUid = verified.first().ownerUid
        require(verified.all { it.ownerUid == recipientUid }) {
            "Multi-device fan-out must target one recipient account"
        }
        require(verified.map { it.deviceId }.distinct().size == verified.size) {
            "Recipient device list contains duplicate device IDs"
        }
        require(recipientUid != auth.currentUser?.uid) {
            "Recipient device list must not contain the sender account"
        }

        // Chain in deterministic device-list order. A failure rejects the
        // entire fan-out; callers must not publish a partial recipient set.
        var chain: Task<List<E2eeMessageEnvelope>> = Tasks.forResult(emptyList())
        verified.forEach { recipient ->
            chain = chain.continueWithTask { previous ->
                val accumulated = previous.getResult(Exception::class.java)
                    ?: throw IllegalStateException("Missing accumulated E2EE envelopes")
                encryptFirstContact(
                    accountScope = accountScope,
                    senderDeviceId = senderDeviceId,
                    recipientSnapshot = recipient,
                    chatId = chatId,
                    plaintext = plaintext
                ).continueWith { encrypted ->
                    accumulated + (encrypted.getResult(Exception::class.java)
                        ?: throw IllegalStateException("Device encryption returned no envelope"))
                }
            }
        }
        return chain
    }

    /**
     * Creates one independent first-contact Olm envelope for every published
     * device belonging to the same recipient account. Each device has its own
     * identity fingerprint, OTK claim, and Olm session; ciphertext is never
     * copied between devices.
     *
     * This is a protocol primitive only. The caller must durably persist the
     * complete returned envelope set before writing any message document.
     * A failed device encryption fails the whole operation; callers must not
     * silently send to only a subset of the recipient's devices.
     */
    fun encryptFirstContactForDevices(
        accountScope: String,
        senderDeviceId: String,
        recipientDevices: List<SignedOlmKeyBundle.Verified>,
        chatId: String,
        plaintext: String
    ): Task<List<E2eeMessageEnvelope>> {
        require(recipientDevices.isNotEmpty()) { "Recipient has no published E2EE devices" }
        val senderUid = requireAuthenticatedSender(accountScope, senderDeviceId)
        require(plaintext.isNotEmpty() && plaintext.length <= 64 * 1024) {
            "Invalid encrypted text size"
        }

        val checkedDevices = recipientDevices.map { SignedOlmKeyBundle.revalidateSnapshot(it) }
        require(checkedDevices.all { it.ownerUid == checkedDevices.first().ownerUid }) {
            "Recipient device list contains more than one account"
        }
        require(checkedDevices.first().ownerUid != senderUid) {
            "Recipient device list cannot contain the sender account"
        }
        require(checkedDevices.map { it.deviceId }.distinct().size == checkedDevices.size) {
            "Recipient device list contains duplicate device IDs"
        }
        // Preflight every fingerprint before consuming any one-time keys.
        checkedDevices.forEach(::requireTrusted)

        val tasks = checkedDevices.map { device ->
            encryptFirstContact(accountScope, senderDeviceId, device, chatId, plaintext)
        }
        return Tasks.whenAllSuccess<E2eeMessageEnvelope>(tasks)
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
