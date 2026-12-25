package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khahish.app.crypto.E2eeMessageEnvelope
import com.khahish.app.crypto.E2eePendingMessageUploader
import com.khahish.app.crypto.E2eePendingMessageStore
import com.khahish.app.crypto.KhahishOlmAccountStore
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class E2eeAtomicOutboxStoreInstrumentedTest {
    @Test
    fun pushNotificationDocumentIdsCoverEveryUniqueRecipientDevice() {
        val uploader = E2eePendingMessageUploader(
            E2eePendingMessageStore(InstrumentationRegistry.getInstrumentation().targetContext)
        )
        val messageId = "message_multi_device"
        val envelopes = listOf(
            E2eeMessageEnvelope("sender_device_01", "recipient_device_01", "session-one", """{"type":1,"body":"cipher-one"}"""),
            E2eeMessageEnvelope("sender_device_01", "recipient_device_02", "session-two", """{"type":1,"body":"cipher-two"}"""),
            E2eeMessageEnvelope("sender_device_01", "recipient_device_03", "session-three", """{"type":1,"body":"cipher-three"}""")
        )
        assertEquals(listOf(
            "message_multi_device_recipient_device_01",
            "message_multi_device_recipient_device_02",
            "message_multi_device_recipient_device_03"
        ), uploader.notificationDocumentIds(messageId, envelopes))
    }
    @Test
    fun accountStoreOutboxUsesSamePreferenceFileAndIsClearedOnAccountReset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "e2ee_atomic_outbox_" + UUID.randomUUID().toString().replace("-", "")
        val accountScope = "atomic-account-" + UUID.randomUUID()
        val messageId = "message_" + UUID.randomUUID().toString().replace("-", "")
        val accountStore = KhahishOlmAccountStore(context, prefsName)
        val pendingStore = accountStore.pendingMessageStore()
        val pending = E2eePendingMessageStore.PendingMessage(
            messageId = messageId,
            chatId = "atomic-chat",
            createdAtMillis = 1234L,
            envelopes = listOf(
                E2eeMessageEnvelope(
                    senderDeviceId = "sender_device_01",
                    recipientDeviceId = "recipient_device_01",
                    sessionId = "olm-session-atomic",
                    olmMessageJson = """{"type":1,"body":"retryable-ciphertext"}"""
                ),
                E2eeMessageEnvelope(
                    senderDeviceId = "sender_device_01",
                    recipientDeviceId = "recipient_device_02",
                    sessionId = "olm-session-atomic-02",
                    olmMessageJson = """{"type":1,"body":"retryable-ciphertext-device-2"}"""
                )
            )
        )

        try {
            assertTrue(pendingStore.enqueue(accountScope, pending))
            val recreatedView = KhahishOlmAccountStore(context, prefsName).pendingMessageStore()
            assertEquals(pending, recreatedView.get(accountScope, messageId))

            accountStore.deleteAccount(accountScope)
            assertNull(recreatedView.get(accountScope, messageId))
            assertTrue(recreatedView.list(accountScope).isEmpty())
        } finally {
            accountStore.deleteAccount(accountScope)
            context.getSharedPreferences(prefsName, 0).edit().clear().commit()
        }
    }
}
