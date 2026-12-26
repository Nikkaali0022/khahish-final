package com.khahish.app

import android.content.Context
import android.net.Uri
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

@Entity(tableName = "khahish_outbox")
data class KhahishOutboxItem(
    @PrimaryKey val id: String,
    val chatId: String,
    val senderUid: String,
    val localFilePath: String,
    val mediaType: String,
    val caption: String,
    val createdAt: Long,
    val remoteUrl: String = "",
    val status: String = "queued",
    val outboxType: String = "chat_media",
    val storyAudience: String = "my_friends",
    val storyAllowedUidsJson: String = "",
    val storyOwnerName: String = "",
    val storyText: String = "",
    val storyLinkUrl: String = ""
)

@Dao
interface KhahishOutboxDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: KhahishOutboxItem)

    @Query("SELECT * FROM khahish_outbox WHERE status IN ('queued','uploading','failed_retryable') ORDER BY createdAt ASC")
    suspend fun pending(): List<KhahishOutboxItem>

    @Query("SELECT * FROM khahish_outbox ORDER BY createdAt ASC")
    suspend fun all(): List<KhahishOutboxItem>

    @Query("UPDATE khahish_outbox SET status=:status WHERE id=:id")
    suspend fun setStatus(id: String, status: String)

    @Query("UPDATE khahish_outbox SET remoteUrl=:url, status='queued' WHERE id=:id")
    suspend fun saveUploadedUrl(id: String, url: String)

    @Query("DELETE FROM khahish_outbox WHERE id=:id")
    suspend fun delete(id: String)


}

@Database(entities = [KhahishOutboxItem::class], version = 1, exportSchema = false)
abstract class KhahishOutboxDatabase : RoomDatabase() {
    abstract fun outbox(): KhahishOutboxDao

    companion object {
        @Volatile private var instance: KhahishOutboxDatabase? = null
        fun get(context: Context): KhahishOutboxDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                KhahishOutboxDatabase::class.java,
                "khahish-durable-outbox.db"
            ).build().also { instance = it }
        }
    }
}

internal object KhahishDurableOutbox {
    suspend fun enqueue(context: Context, item: KhahishOutboxItem) {
        KhahishOutboxDatabase.get(context).outbox().insert(item)
        schedule(context)
    }

    fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<KhahishOutboxWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "khahish-durable-outbox",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }
}

class KhahishOutboxWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dao = KhahishOutboxDatabase.get(applicationContext).outbox()
        val currentUid = FirebaseAuth.getInstance().currentUser?.uid ?: return@withContext Result.retry()
        val http = OkHttpClient.Builder()
            .connectTimeout(45, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.MINUTES)
            .writeTimeout(10, TimeUnit.MINUTES)
            .callTimeout(15, TimeUnit.MINUTES)
            .retryOnConnectionFailure(true)
            .build()
        var activeItemId: String? = null

        try {
            for (item in dao.pending()) {
                activeItemId = item.id
                if (item.senderUid != currentUid) {
                    dao.setStatus(item.id, "failed_account")
                    continue
                }
                val file = File(item.localFilePath)
                if (item.localFilePath.isNotBlank() && (!file.exists() || !file.isFile || file.length() == 0L)) {
                    dao.setStatus(item.id, "failed_missing_file")
                    activeItemId = null
                    continue
                }
                dao.setStatus(item.id, "uploading")
                var remote = item.remoteUrl
                if (remote.isBlank() && item.localFilePath.isNotBlank()) {
                    val resource = when (item.mediaType) {
                        "image" -> "image"
                        "document" -> "raw"
                        "audio", "voice", "video" -> "video"
                        else -> error("Unsupported media type: ${item.mediaType}")
                    }
                    val mime = when (item.mediaType) {
                        "image" -> "image/*"
                        "audio", "voice" -> "audio/mp4"
                        "video" -> "video/mp4"
                        else -> "application/octet-stream"
                    }
                    val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("upload_preset", "ml_default")
                        .addFormDataPart("file", file.name, file.asRequestBody(mime.toMediaTypeOrNull()))
                        .build()
                    val request = Request.Builder()
                        .url("https://api.cloudinary.com/v1_1/koctiaes/$resource/upload")
                        .post(body)
                        .build()
                    http.newCall(request).execute().use { response ->
                        val responseText = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            error("Media upload failed (HTTP ${response.code}): ${responseText.take(300)}")
                        }
                        remote = JSONObject(responseText).optString("secure_url")
                        if (remote.isBlank()) error("Cloud media URL was not returned")
                    }
                    dao.saveUploadedUrl(item.id, remote)
                }

                val db = FirebaseFirestore.getInstance()
                if (item.outboxType == "story") {
                    publishOfflineStory(db, item, remote)
                    KhahishSoundEffects.play(applicationContext, KhahishSoundEffects.UPLOAD_COMPLETE)
                    dao.delete(item.id)
                    if (file.exists()) file.delete()
                    continue
                }
                val chatRef = db.collection("chats").document(item.chatId)
                val messageRef = chatRef.collection("messages").document(item.id)
                val message = hashMapOf<String, Any>(
                    "senderId" to item.senderUid,
                    "text" to item.caption,
                    "imageUrl" to remote,
                    "mediaType" to item.mediaType,
                    "timestamp" to item.createdAt,
                    "deliveredTo" to emptyList<String>(),
                    "readBy" to listOf(item.senderUid)
                )
                com.google.android.gms.tasks.Tasks.await(messageRef.set(message))
                val preview = when (item.mediaType) {
                    "image" -> "Photo"
                    "video" -> "Video"
                    "audio", "voice" -> "Audio"
                    "document" -> "Document"
                    else -> item.caption
                }
                com.google.android.gms.tasks.Tasks.await(chatRef.update(mapOf(
                    "lastMessage" to preview,
                    "lastMessageAt" to item.createdAt,
                    "updatedAt" to item.createdAt
                )))
                KhahishSoundEffects.play(applicationContext, KhahishSoundEffects.UPLOAD_COMPLETE)
                dao.delete(item.id)
                if (file.exists()) file.delete()
                activeItemId = null
            }
            Result.success()
        } catch (_: Exception) {
            activeItemId?.let { dao.setStatus(it, "failed_retryable") }
            Result.retry()
        }
    }

    private suspend fun publishOfflineStory(db: FirebaseFirestore, item: KhahishOutboxItem, mediaUrl: String) {
        val ownerUid = item.senderUid
        val accepted = linkedSetOf<String>()
        val sentRequests = com.google.android.gms.tasks.Tasks.await(
            db.collection("messageRequests").whereEqualTo("senderUid", ownerUid)
                .whereEqualTo("status", "accepted").get()
        )
        val receivedRequests = com.google.android.gms.tasks.Tasks.await(
            db.collection("messageRequests").whereEqualTo("receiverUid", ownerUid)
                .whereEqualTo("status", "accepted").get()
        )
        (sentRequests.documents + receivedRequests.documents).forEach { request ->
            val sender = request.getString("senderUid").orEmpty()
            val receiver = request.getString("receiverUid").orEmpty()
            val peer = if (sender == ownerUid) receiver else sender
            if (peer.isNotBlank() && peer != ownerUid) accepted += peer
        }

        val audience = item.storyAudience
        val selected = when (audience) {
            "close_friends" -> {
                val close = com.google.android.gms.tasks.Tasks.await(
                    db.collection("users").document(ownerUid).collection("closeFriends").get()
                ).documents.map { it.id }.toSet()
                accepted.filter { it in close }
            }
            "my_contacts" -> {
                val chats = com.google.android.gms.tasks.Tasks.await(
                    db.collection("chats").whereArrayContains("visibleToUids", ownerUid).get()
                )
                val contacts = chats.documents.flatMap { doc ->
                    val members = doc.get("members") as? List<*> ?: emptyList<Any>()
                    if (doc.getBoolean("isGroup") != true && members.size == 2)
                        members.filterIsInstance<String>().filter { it != ownerUid }
                    else emptyList()
                }.toSet()
                accepted.filter { it in contacts }
            }
            "only_share_with" -> {
                val explicit = org.json.JSONArray(item.storyAllowedUidsJson)
                val ids = (0 until explicit.length()).mapNotNull { explicit.optString(it).takeIf(String::isNotBlank) }.toSet()
                accepted.filter { it in ids }
            }
            else -> accepted.toList()
        }.distinct().take(500)
        if (selected.isEmpty()) error("Story audience has no currently accepted recipients")

        val now = System.currentTimeMillis()
        val expires = now + 24L * 60L * 60L * 1000L
        val story = hashMapOf<String, Any>(
            "ownerUid" to ownerUid,
            "ownerName" to item.storyOwnerName.ifBlank { "Khahish User" },
            "text" to item.storyText.trim(),
            "mediaUrl" to mediaUrl,
            "mediaType" to item.mediaType,
            "createdAt" to now,
            "expiresAt" to expires,
            "audience" to audience,
            "allowedUids" to selected
        )
        if (item.storyLinkUrl.isNotBlank()) story["linkUrl"] = item.storyLinkUrl
        com.google.android.gms.tasks.Tasks.await(db.collection("stories").document(item.id).set(story))
        val batch = db.batch()
        selected.forEach { viewerUid ->
            val feed = db.collection("users").document(viewerUid)
                .collection("storyFeed").document(ownerUid).collection("stories").document(item.id)
            batch.set(feed, mapOf(
                "ownerUid" to ownerUid,
                "viewerUid" to viewerUid,
                "storyId" to item.id,
                "createdAt" to now,
                "expiresAt" to expires
            ))
        }
        com.google.android.gms.tasks.Tasks.await(batch.commit())
    }
}
