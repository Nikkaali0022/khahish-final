package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khahish.app.crypto.E2eeIncomingMessageStore
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class E2eeIncomingMessageStoreInstrumentedTest {
    @Test
    fun encryptedInboxPersistsDeduplicatesAndClearsWithAccountReset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "e2ee_atomic_inbox_" + UUID.randomUUID().toString().replace("-", "")
        val accountScope = "inbox-account-" + UUID.randomUUID()
        val messageId = "incoming_" + UUID.randomUUID().toString().replace("-", "")
        val ciphertextHash = MessageDigest.getInstance("SHA-256")
            .digest("opaque-olm-ciphertext".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val store = E2eeIncomingMessageStore(context, prefsName)
        val message = E2eeIncomingMessageStore.IncomingMessage(
            messageId = messageId,
            chatId = "chat-inbox",
            senderUid = "sender-account",
            senderDeviceId = "sender_device_01",
            sessionId = "olm-session-inbox",
            ciphertextSha256 = ciphertextHash,
            plaintext = "decrypted only on this device",
            receivedAtMillis = 5678L
        )

        try {
            val editor = context.getSharedPreferences(prefsName, 0).edit()
            assertTrue(store.stageStore(editor, accountScope, message))
            assertTrue(editor.commit())

            val recreated = E2eeIncomingMessageStore(context, prefsName)
            assertEquals(message, recreated.get(accountScope, messageId))
            val duplicateEditor = context.getSharedPreferences(prefsName, 0).edit()
            assertFalse(recreated.stageStore(duplicateEditor, accountScope, message))

            recreated.deleteAccountInbox(accountScope)
            assertNull(recreated.get(accountScope, messageId))
            assertTrue(recreated.list(accountScope).isEmpty())
        } finally {
            store.deleteAccountInbox(accountScope)
            context.getSharedPreferences(prefsName, 0).edit().clear().commit()
        }
    }
}
