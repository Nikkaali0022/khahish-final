package com.khahish.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KhahishOutboxInstrumentedTest {
    @Test
    fun queuedMediaAndStableMessageIdSurviveDatabaseReopen() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "outbox-test-${System.nanoTime()}.db"
        val first = Room.databaseBuilder(context, KhahishOutboxDatabase::class.java, databaseName)
            .allowMainThreadQueries()
            .build()
        val id = "kh_offline_stable_test_message"
        first.outbox().insert(
            KhahishOutboxItem(
                id = id,
                chatId = "test_chat",
                senderUid = "test_sender",
                localFilePath = "/test/private/media.jpg",
                mediaType = "image",
                caption = "saved caption",
                createdAt = 123456L,
                status = "queued"
            )
        )
        first.close()

        val reopened = Room.databaseBuilder(context, KhahishOutboxDatabase::class.java, databaseName)
            .allowMainThreadQueries()
            .build()
        try {
            val restored = reopened.outbox().pending().single()
            assertEquals(id, restored.id)
            assertEquals("saved caption", restored.caption)
            assertEquals("queued", restored.status)
            reopened.outbox().saveUploadedUrl(id, "https://example.invalid/media")
            assertEquals("https://example.invalid/media", reopened.outbox().pending().single().remoteUrl)
            reopened.outbox().delete(id)
            assertTrue(reopened.outbox().all().isEmpty())
        } finally {
            reopened.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun queuedVoiceMessageSurvivesDatabaseReopenAndRetryState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "outbox-voice-test-${System.nanoTime()}.db"
        val first = Room.databaseBuilder(context, KhahishOutboxDatabase::class.java, databaseName)
            .allowMainThreadQueries()
            .build()
        val id = "kh_voice_test_message"
        first.outbox().insert(
            KhahishOutboxItem(
                id = id,
                chatId = "voice_test_chat",
                senderUid = "voice_test_sender",
                localFilePath = "/test/private/voice.m4a",
                mediaType = "audio",
                caption = "",
                createdAt = 654321L,
                status = "queued"
            )
        )
        first.outbox().setStatus(id, "failed_retryable")
        first.close()

        val reopened = Room.databaseBuilder(context, KhahishOutboxDatabase::class.java, databaseName)
            .allowMainThreadQueries()
            .build()
        try {
            val restored = reopened.outbox().pending().single()
            assertEquals(id, restored.id)
            assertEquals("audio", restored.mediaType)
            assertEquals("failed_retryable", restored.status)
            assertEquals("voice_test_chat", restored.chatId)
        } finally {
            reopened.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun offlineStoryAudienceAndExplicitRecipientSnapshotArePersisted() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "outbox-story-test-${System.nanoTime()}.db"
        val db = Room.databaseBuilder(context, KhahishOutboxDatabase::class.java, databaseName)
            .allowMainThreadQueries()
            .build()
        try {
            db.outbox().insert(
                KhahishOutboxItem(
                    id = "kh_story_test",
                    chatId = "",
                    senderUid = "test_owner",
                    localFilePath = "",
                    mediaType = "text",
                    caption = "offline status",
                    createdAt = 99L,
                    outboxType = "story",
                    storyAudience = "only_share_with",
                    storyAllowedUidsJson = "[\"friend_a\",\"friend_b\"]",
                    storyOwnerName = "Test Owner",
                    storyText = "offline status"
                )
            )
            val story = db.outbox().all().single()
            assertEquals("story", story.outboxType)
            assertEquals("only_share_with", story.storyAudience)
            assertEquals("[\"friend_a\",\"friend_b\"]", story.storyAllowedUidsJson)
        } finally {
            db.close()
            context.deleteDatabase(databaseName)
        }
    }
}
