package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khahish.app.crypto.E2eeMessageEnvelope
import com.khahish.app.crypto.E2eePendingMessageStore
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class E2eePendingMessageStoreInstrumentedTest {
    @Test
    fun queuedCiphertextSurvivesStoreRecreationAndIsScopedToAccount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "e2ee_outbox_test_" + UUID.randomUUID().toString().replace("-", "")
        val accountA = "outbox-account-a-" + UUID.randomUUID()
        val accountB = "outbox-account-b-" + UUID.randomUUID()
        val messageId = "message_" + UUID.randomUUID().toString().replace("-", "")
        val envelope = E2eeMessageEnvelope(
            senderDeviceId = "sender_device_01",
            recipientDeviceId = "recipient_device_01",
            sessionId = "olm-session-outbox-test",
            olmMessageJson = """{"type":1,"body":"opaque-ciphertext-for-retry"}"""
        )
        val pending = E2eePendingMessageStore.PendingMessage(
            messageId = messageId,
            chatId = "chat-account-a",
            createdAtMillis = 123456789L,
            envelopes = listOf(envelope),
            localPlaintext = "sender-only local message copy",
            expiresAtMillis = 123456999L
        )
        val store = E2eePendingMessageStore(context, prefsName)

        try {
            assertTrue(store.enqueue(accountA, pending))
            assertFalse("A duplicate logical message must not replace its ciphertext", store.enqueue(
                accountA, pending.copy(envelopes = listOf(envelope.copy(
                    olmMessageJson = """{"type":1,"body":"different-ciphertext"}"""
                )))
            ))

            val recreated = E2eePendingMessageStore(context, prefsName)
            val restored = recreated.get(accountA, messageId)
            assertEquals(pending, restored)
            val rawPreferences = context.getSharedPreferences(prefsName, 0).all.values.joinToString("|")
            assertFalse("Local plaintext must not be visible in SharedPreferences", rawPreferences.contains("sender-only local message copy"))
            assertEquals(pending.envelopes.single().olmMessageJson, restored?.envelopes?.single()?.olmMessageJson)
            assertNull("Another account must not see this queue record", recreated.get(accountB, messageId))
            assertEquals(1, recreated.list(accountA).size)
            assertTrue(recreated.remove(accountA, messageId))
            assertFalse(recreated.remove(accountA, messageId))
            assertTrue(recreated.list(accountA).isEmpty())
        } finally {
            store.deleteAccountQueue(accountA)
            store.deleteAccountQueue(accountB)
            context.getSharedPreferences(prefsName, 0).edit().clear().commit()
        }
    }

    @Test
    fun durableQueueSequencePreservesEnqueueOrderEvenWhenTimestampsMatchOrGoBackwards() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "e2ee_outbox_order_" + UUID.randomUUID().toString().replace("-", "")
        val account = "outbox-order-" + UUID.randomUUID()
        val store = E2eePendingMessageStore(context, prefsName)
        val envelope = E2eeMessageEnvelope(
            "sender_device_01", "recipient_device_01", "olm-session-order",
            """{"type":1,"body":"ordered-ciphertext"}"""
        )
        fun pending(id: String, timestamp: Long) =
            E2eePendingMessageStore.PendingMessage(id, "chat-order", timestamp, listOf(envelope))
        val firstId = "message_" + UUID.randomUUID().toString().replace("-", "")
        val secondId = "message_" + UUID.randomUUID().toString().replace("-", "")
        val thirdId = "message_" + UUID.randomUUID().toString().replace("-", "")
        try {
            assertTrue(store.enqueue(account, pending(firstId, 900L)))
            assertTrue(store.enqueue(account, pending(secondId, 900L)))
            assertTrue(store.enqueue(account, pending(thirdId, 700L)))
            val ordered = store.list(account)
            assertEquals(listOf(firstId, secondId, thirdId), ordered.map { it.messageId })
            assertEquals(listOf(0L, 1L, 2L), ordered.map { it.queueSequence })
            val reopened = E2eePendingMessageStore(context, prefsName)
            assertEquals(listOf(firstId, secondId, thirdId), reopened.list(account).map { it.messageId })
        } finally {
            store.deleteAccountQueue(account)
            context.getSharedPreferences(prefsName, 0).edit().clear().commit()
        }
    }

    @Test
    fun pendingMessageRejectsDuplicateRecipientDeviceEnvelopes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "e2ee_outbox_invalid_" + UUID.randomUUID().toString().replace("-", "")
        val account = "outbox-invalid-" + UUID.randomUUID()
        val first = E2eeMessageEnvelope(
            "sender_device_01", "recipient_device_01", "session-one",
            """{"type":1,"body":"ciphertext-one"}"""
        )
        val second = first.copy(sessionId = "session-two", olmMessageJson = """{"type":1,"body":"ciphertext-two"}""")
        val store = E2eePendingMessageStore(context, prefsName)
        try {
            try {
                store.enqueue(account, E2eePendingMessageStore.PendingMessage(
                    "message_" + UUID.randomUUID().toString().replace("-", ""),
                    "chat-id",
                    1L,
                    listOf(first, second)
                ))
                throw AssertionError("Duplicate recipient device was accepted")
            } catch (_: IllegalArgumentException) {
                // Expected: each recipient device receives one envelope per logical message.
            }
        } finally {
            store.deleteAccountQueue(account)
            context.getSharedPreferences(prefsName, 0).edit().clear().commit()
        }
    }
}
