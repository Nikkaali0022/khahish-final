package com.khahish.app.crypto

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.util.UUID

/**
 * One-to-one encrypted text send boundary.
 *
 * It validates chat membership, publishes the sender's signed device bundle,
 * checks recipient device discovery/trust, commits ciphertext to the durable
 * local outbox with the ratchet update, then uploads that exact ciphertext.
 *
 * Until atomic multi-device ratchet staging is available, this API deliberately
 * requires exactly one registered device on both accounts rather than silently
 * omitting any of a participant's devices.
 */
class E2eeOutgoingMessageRepository(
    context: Context,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    data class SendResult(
        val messageId: String,
        val sentAtMillis: Long
    )

    private val appContext = context.applicationContext
    private val accountStore = KhahishOlmAccountStore(appContext)
    private val directory = E2eeDeviceDirectory(auth, firestore)
    private val trustStore = E2eeIdentityTrustStore(appContext, auth)
    private val coordinator = E2eeOutgoingMessageCoordinator(
        appContext,
        auth = auth,
        accountStore = accountStore
    )
    private val sentMessageStore = E2eeIncomingMessageStore(appContext)
    private val uploader = E2eePendingMessageUploader(
        accountStore.pendingMessageStore(),
        auth = auth,
        firestore = firestore,
        localMessageStore = sentMessageStore
    )

    data class DeviceTrustPrompt(
        val deviceId: String,
        val fingerprint: String,
        val state: E2eeIdentityTrustStore.State
    )

    /**
     * Returns authenticated device fingerprints and local trust state.
     * A valid signature alone never auto-trusts a recipient identity.
     */
    fun inspectRecipientDevices(recipientUid: String): Task<List<DeviceTrustPrompt>> {
        val senderUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before inspecting E2EE identities")
        require(recipientUid.isNotBlank() && recipientUid != senderUid)
        return directory.fetchDeviceBundles(recipientUid).continueWith { completed ->
            val devices = completed.getResult(Exception::class.java)
                ?: throw IllegalStateException("Recipient device lookup returned no result")
            devices.map { device ->
                val status = trustStore.inspect(
                    device.ownerUid,
                    device.deviceId,
                    device.identityFingerprint
                )
                DeviceTrustPrompt(device.deviceId, status.presentedFingerprint, status.state)
            }
        }
    }

    /** Pins only the exact, still-current first-contact fingerprint explicitly confirmed by UI. */
    fun confirmFirstContact(
        recipientUid: String,
        deviceId: String,
        displayedFingerprint: String
    ): Task<Void> {
        val senderUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before confirming an E2EE identity")
        require(recipientUid.isNotBlank() && recipientUid != senderUid)
        return directory.fetchDeviceBundle(recipientUid, deviceId).continueWith { completed ->
            val current = completed.getResult(Exception::class.java)
                ?: throw IllegalStateException("Recipient device lookup returned no result")
            check(current.identityFingerprint == displayedFingerprint) {
                "Recipient identity changed while verification was in progress"
            }
            val status = trustStore.inspect(recipientUid, deviceId, current.identityFingerprint)
            check(status.state == E2eeIdentityTrustStore.State.FIRST_CONTACT) {
                "This identity is no longer awaiting first-contact verification"
            }
            trustStore.pinFirstContact(recipientUid, deviceId, displayedFingerprint)
            null
        }
    }

    /**
     * Sends one encrypted text message. The returned task succeeds only after
     * Firestore acknowledges the ciphertext transaction. On network failure,
     * the exact ciphertext remains queued for retry; the Olm ratchet is not run
     * again for that message.
     */
    fun sendText(
        chatId: String,
        recipientUid: String,
        plaintext: String,
        expiresAtMillis: Long? = null
    ): Task<SendResult> {
        val senderUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in before sending encrypted messages")
        require(chatId.isNotBlank() && chatId.length <= 256) { "Invalid chat ID" }
        require(recipientUid.isNotBlank() && recipientUid != senderUid) {
            "Invalid encrypted-message recipient"
        }
        require(plaintext.isNotEmpty() && plaintext.toByteArray(Charsets.UTF_8).size <= 64 * 1024) {
            "Encrypted text must contain 1..65536 UTF-8 bytes"
        }
        require(expiresAtMillis == null || expiresAtMillis > System.currentTimeMillis()) {
            "Encrypted message expiry must be in the future"
        }

        val chatRef = firestore.collection("chats").document(chatId)
        return chatRef.get().continueWithTask { chatTask ->
            val chat = chatTask.getResult(Exception::class.java)
                ?: throw IllegalStateException("Chat lookup returned no result")
            val members = (chat.get("members") as? List<*>)?.filterIsInstance<String>()
                ?: throw IllegalStateException("Chat membership is missing")
            check(members.size == 2 && senderUid in members && recipientUid in members) {
                "Encrypted Olm text is supported only for this one-to-one chat's members"
            }
            val consentedMembers = (chat.get("e2eeEnabledBy") as? List<*>)
                ?.filterIsInstance<String>() ?: emptyList()
            check(chat.getBoolean("e2eeEnabled") == true && consentedMembers.containsAll(members)) {
                "Both chat members must independently enable end-to-end encryption first"
            }
            check(chat.getBoolean("isGroup") != true) {
                "Encrypted Olm text is not enabled for group chats"
            }

            val deviceId = E2eeDeviceIdStore(appContext).getOrCreate(senderUid)
            accountStore.loadOrCreate(senderUid)
            directory.publishOwnDevice(accountStore, senderUid, deviceId)
                .continueWithTask { published ->
                    published.getResult(Exception::class.java)

                    // Drain older durable messages first so the peer's Olm
                    // receive ratchet observes ciphertext in the same order.
                    uploader.uploadPending(senderUid).continueWithTask { previousUploads ->
                        previousUploads.getResult(Exception::class.java)

                        directory.fetchDeviceBundles(senderUid).continueWithTask { ownDevicesTask ->
                            val ownDevices = ownDevicesTask.getResult(Exception::class.java)
                                ?: throw IllegalStateException("Sender device lookup returned no result")
                            check(ownDevices.size == 1 && ownDevices.single().deviceId == deviceId) {
                                "Secure text sending currently requires exactly one registered device on the sender account"
                            }

                            directory.fetchDeviceBundles(recipientUid).continueWithTask { devicesTask ->
                                val devices = devicesTask.getResult(Exception::class.java)
                                    ?: throw IllegalStateException("Recipient device lookup returned no result")
                                check(devices.isNotEmpty()) {
                                    "Recipient has not registered an E2EE device"
                                }
                                check(devices.size == 1) {
                                    "Recipient has multiple E2EE devices; secure atomic multi-device delivery is not enabled yet"
                                }
                                val recipient = devices.single()
                                // Enforce trust at the crypto boundary as well as in the UI.
                                // This prevents any future caller from bypassing first-contact
                                // verification or sending after an identity key change.
                                val recipientTrust = trustStore.inspect(
                                    recipient.ownerUid,
                                    recipient.deviceId,
                                    recipient.identityFingerprint
                                )
                                check(recipientTrust.state == E2eeIdentityTrustStore.State.TRUSTED) {
                                    when (recipientTrust.state) {
                                        E2eeIdentityTrustStore.State.FIRST_CONTACT ->
                                            "Recipient encryption identity must be verified before sending"
                                        E2eeIdentityTrustStore.State.KEY_CHANGED ->
                                            "Recipient encryption identity changed; re-verification is required"
                                        E2eeIdentityTrustStore.State.TRUSTED ->
                                            "Recipient encryption identity is trusted"
                                    }
                                }
                                val messageId = UUID.randomUUID().toString()
                                val sentAt = System.currentTimeMillis()
                                val existingSession = accountStore.findOutboundSession(
                                    senderUid, recipient.ownerUid, recipient.deviceId
                                )

                                if (existingSession != null) {
                                    coordinator.encryptEstablishedSessionAndEnqueue(
                                        accountScope = senderUid,
                                        senderDeviceId = deviceId,
                                        recipientSnapshot = recipient,
                                        messageId = messageId,
                                        chatId = chatId,
                                        createdAtMillis = sentAt,
                                        plaintext = plaintext,
                                        expiresAtMillis = expiresAtMillis
                                    )
                                    uploader.uploadMessage(senderUid, messageId).continueWith { uploaded ->
                                        uploaded.getResult(Exception::class.java)
                                        SendResult(messageId, sentAt)
                                    }
                                } else {
                                    coordinator.encryptFirstContactAndEnqueue(
                                        accountScope = senderUid,
                                        senderDeviceId = deviceId,
                                        recipientSnapshot = recipient,
                                        messageId = messageId,
                                        chatId = chatId,
                                        createdAtMillis = sentAt,
                                        plaintext = plaintext
                                    ).continueWithTask { encrypted ->
                                        encrypted.getResult(Exception::class.java)
                                            ?: throw IllegalStateException("First-contact encryption returned no envelope")
                                        uploader.uploadMessage(senderUid, messageId).continueWith { uploaded ->
                                            uploaded.getResult(Exception::class.java)
                                            SendResult(messageId, sentAt)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
        }
    }
}
