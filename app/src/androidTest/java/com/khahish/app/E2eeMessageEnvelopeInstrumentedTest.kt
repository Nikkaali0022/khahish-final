package com.khahish.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khahish.app.crypto.E2eeMessageEnvelope
import com.khahish.app.crypto.messageKind
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class E2eeMessageEnvelopeInstrumentedTest {
    private fun validFields(): MutableMap<String, Any?> = mutableMapOf(
        "e2ee" to true,
        "e2eeVersion" to 1,
        "e2eeProtocol" to "m.olm.v1",
        "senderDeviceId" to "sender_device_01",
        "recipientDeviceId" to "recipient_device_01",
        "olmSessionId" to "olm-session-test",
        "olmCiphertext" to """{"type":1,"body":"authenticated-ciphertext"}""",
        "senderId" to "firebase-user",
        "timestamp" to 123L,
        "deliveredTo" to emptyList<String>()
    )

    @Test
    fun ratchetOutputBuildsCiphertextOnlyFirestoreEnvelope() {
        val encrypted = com.khahish.app.crypto.KhahishOlmAccountStore.EncryptedText(
            sessionId = "session-factory-test",
            olmEnvelopeJson = """{"type":0,"body":"opaque-ciphertext"}"""
        )
        val envelope = E2eeMessageEnvelope.fromEncryptedText(
            senderDeviceId = "sender_device_01",
            recipientDeviceId = "recipient_device_01",
            encrypted = encrypted
        )
        val fields = envelope.toFirestoreFields()
        assertEquals(true, fields["e2ee"])
        assertEquals("session-factory-test", fields["olmSessionId"])
        assertEquals(encrypted.olmEnvelopeJson, fields["olmCiphertext"])
        assertEquals(false, fields.containsKey("text"))
        assertEquals(false, fields.containsKey("replyToText"))
        assertEquals(false, fields.containsKey("lastMessage"))
    }

    @Test
    fun validEncryptedDocumentRoundTripsEnvelopeFields() {
        val decoded = E2eeMessageEnvelope.fromFirestoreFields(validFields())
        val encoded = decoded.toFirestoreFields()
        assertEquals("sender_device_01", encoded["senderDeviceId"])
        assertEquals("recipient_device_01", encoded["recipientDeviceId"])
        assertEquals("olm-session-test", encoded["olmSessionId"])
        assertEquals(validFields()["olmCiphertext"], encoded["olmCiphertext"])
    }

    @Test
    fun encryptedDocumentWithLegacyPlaintextIsRejected() {
        val fields = validFields().apply { put("text", "must never be stored") }
        try {
            E2eeMessageEnvelope.fromFirestoreFields(fields)
            fail("Plaintext body should reject the encrypted envelope")
        } catch (expected: IllegalStateException) {
            // Fail-closed validation is expected.
        }
    }

    @Test
    fun unsupportedVersionAndMalformedOlmPayloadAreRejected() {
        val versionFields = validFields().apply { put("e2eeVersion", 99) }
        try {
            E2eeMessageEnvelope.fromFirestoreFields(versionFields)
            fail("Unsupported schema version should reject")
        } catch (expected: IllegalStateException) { }

        val malformedFields = validFields().apply { put("olmCiphertext", """{"type":1}""") }
        try {
            E2eeMessageEnvelope.fromFirestoreFields(malformedFields)
            fail("Malformed Olm message should reject")
        } catch (expected: Exception) { }
    }

    @Test
    fun incomingOlmDispatcherDistinguishesPreKeyAndRatchetMessages() {
        val preKey = E2eeMessageEnvelope.fromFirestoreFields(validFields())
        assertEquals(1, preKey.messageKind())

        val firstContact = E2eeMessageEnvelope.fromFirestoreFields(
            validFields().apply { put("olmCiphertext", """{"type":0,"body":"pre-key-ciphertext"}""") }
        )
        assertEquals(0, firstContact.messageKind())
    }

    @Test
    fun incomingOlmDispatcherRejectsUnsupportedMessageKinds() {
        val invalid = E2eeMessageEnvelope.fromFirestoreFields(
            validFields().apply { put("olmCiphertext", """{"type":9,"body":"unknown"}""") }
        )
        try {
            invalid.messageKind()
            fail("Unknown Olm message types must fail closed")
        } catch (expected: IllegalArgumentException) { }
    }

}
