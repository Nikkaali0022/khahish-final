package com.khahish.app

import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FieldValue
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.ListenerRegistration
import java.util.UUID

data class KhahishCall(
    val id: String = "",
    val callerUid: String = "",
    val calleeUid: String = "",
    val callerName: String = "",
    val calleeName: String = "",
    val channelName: String = "",
    val callType: String = "voice",
    val status: String = "ringing",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val acceptedAt: Long = 0L,
    val endedAt: Long = 0L,
    val calleeRingingAt: Long = 0L,
    val participants: List<String> = emptyList(),
    val pendingUids: List<String> = emptyList(),
    val acceptedUids: List<String> = emptyList(),
    val participantNames: Map<String, String> = emptyMap()
) {
    val isVideo: Boolean get() = callType == "video"

    companion object {
        fun from(document: DocumentSnapshot): KhahishCall = KhahishCall(
            id = document.id,
            callerUid = document.getString("callerUid").orEmpty(),
            calleeUid = document.getString("calleeUid").orEmpty(),
            callerName = document.getString("callerName").orEmpty(),
            calleeName = document.getString("calleeName").orEmpty(),
            channelName = document.getString("channelName").orEmpty(),
            callType = document.getString("callType") ?: "voice",
            status = document.getString("status") ?: "ringing",
            createdAt = document.getLong("createdAt") ?: 0L,
            updatedAt = document.getLong("updatedAt") ?: 0L,
            acceptedAt = document.getLong("acceptedAt") ?: 0L,
            endedAt = document.getLong("endedAt") ?: 0L,
            calleeRingingAt = document.getLong("calleeRingingAt") ?: 0L,
            participants = (document.get("participants") as? List<*>)?.filterIsInstance<String>().orEmpty(),
            pendingUids = (document.get("pendingUids") as? List<*>)?.filterIsInstance<String>()
                ?: if ((document.getString("status") ?: "ringing") == "ringing") listOf(document.getString("calleeUid").orEmpty()).filter { it.isNotBlank() } else emptyList(),
            acceptedUids = (document.get("acceptedUids") as? List<*>)?.filterIsInstance<String>().orEmpty(),
            participantNames = (document.get("participantNames") as? Map<*, *>)?.mapNotNull { (key, value) ->
                if (key is String && value is String) key to value else null
            }?.toMap().orEmpty()
        )
    }
}

/**
 * Firestore signaling for one-to-one calls.
 *
 * IMPORTANT: Firestore security rules must restrict each call document to its
 * callerUid/calleeUid. Do not deploy calling until those rules are in place.
 */
class KhahishCallRepository(
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    private val calls = db.collection("calls")

    fun createOutgoingCall(
        callerUid: String,
        callerName: String,
        calleeUid: String,
        calleeName: String,
        isVideo: Boolean,
        onSuccess: (KhahishCall) -> Unit,
        onError: (String) -> Unit
    ) {
        if (callerUid.isBlank() || calleeUid.isBlank() || callerUid == calleeUid) {
            onError("Invalid call participants.")
            return
        }

        val callId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val call = KhahishCall(
            id = callId,
            callerUid = callerUid,
            calleeUid = calleeUid,
            callerName = callerName.ifBlank { "Khahish User" },
            calleeName = calleeName.ifBlank { "Khahish User" },
            channelName = "khahish_${callId.replace("-", "")}",
            callType = if (isVideo) "video" else "voice",
            status = "ringing",
            createdAt = now,
            updatedAt = now,
            participants = listOf(callerUid, calleeUid),
            pendingUids = listOf(calleeUid),
            acceptedUids = emptyList(),
            participantNames = mapOf(
                callerUid to callerName.ifBlank { "Khahish User" },
                calleeUid to calleeName.ifBlank { "Khahish User" }
            )
        )

        calls.document(callId).set(
            mapOf(
                "callerUid" to call.callerUid,
                "calleeUid" to call.calleeUid,
                "callerName" to call.callerName,
                "calleeName" to call.calleeName,
                "participants" to listOf(call.callerUid, call.calleeUid),
                "pendingUids" to listOf(call.calleeUid),
                "acceptedUids" to emptyList<String>(),
                "participantNames" to mapOf(
                    call.callerUid to call.callerName,
                    call.calleeUid to call.calleeName
                ),
                "channelName" to call.channelName,
                "callType" to call.callType,
                "status" to call.status,
                "createdAt" to call.createdAt,
                "updatedAt" to call.updatedAt
            )
        ).addOnSuccessListener {
            KhahishPushClient.notifyIncomingCall(call.id)
            onSuccess(call)
        }.addOnFailureListener { error ->
            onError(error.message ?: "Unable to start the call.")
        }
    }

    fun listenToCall(
        callId: String,
        onUpdate: (KhahishCall?) -> Unit
    ): ListenerRegistration = calls.document(callId)
        .addSnapshotListener { snapshot, error ->
            if (error != null || snapshot == null || !snapshot.exists()) {
                onUpdate(null)
            } else {
                onUpdate(KhahishCall.from(snapshot))
            }
        }

    fun listenForIncomingCalls(
        uid: String,
        onIncoming: (KhahishCall?) -> Unit
    ): ListenerRegistration = calls
        .whereArrayContains("participants", uid)
        .addSnapshotListener { snapshot, error ->
            if (error != null) {
                onIncoming(null)
                return@addSnapshotListener
            }
            val incoming = snapshot?.documents
                ?.map(KhahishCall::from)
                ?.filter {
                    // Ignore abandoned invitations left behind by a force-stopped caller.
                    // Unanswered calls are treated as missed after 45 seconds in the call UI.
                    val isPendingForUser = uid in it.pendingUids
                    val isActiveInvitation = it.status == "ringing" || it.status == "accepted"
                    val isFresh = it.createdAt > 0L &&
                        System.currentTimeMillis() - it.createdAt <= 60_000L
                    isPendingForUser && isActiveInvitation && isFresh
                }
                ?.maxByOrNull { it.createdAt }
            onIncoming(incoming)
        }

    fun listenForCallHistory(
        uid: String,
        onCalls: (List<KhahishCall>) -> Unit
    ): ListenerRegistration = calls
        .whereArrayContains("participants", uid)
        .addSnapshotListener { snapshot, error ->
            if (error != null || snapshot == null) {
                onCalls(emptyList())
            } else {
                onCalls(
                    snapshot.documents
                        .map(KhahishCall::from)
                        .sortedByDescending { it.createdAt }
                )
            }
        }

    /** Called by the callee only when the incoming-call UI is actually presented. */
    fun markCalleeRinging(callId: String, onError: (String) -> Unit = {}) {
        val now = System.currentTimeMillis()
        calls.document(callId).update(
            mapOf(
                "calleeRingingAt" to now,
                "updatedAt" to now
            )
        ).addOnFailureListener { error ->
            onError(error.message ?: "Unable to update ringing status.")
        }
    }

    fun acceptCall(callId: String, onError: (String) -> Unit = {}) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
        if (uid.isBlank()) {
            onError("Please sign in again before answering.")
            return
        }
        val reference = calls.document(callId)
        db.runTransaction { transaction ->
            val snapshot = transaction.get(reference)
            val call = KhahishCall.from(snapshot)
            if (uid !in call.pendingUids || uid !in call.participants) {
                throw IllegalStateException("This call invitation is no longer active.")
            }
            val now = System.currentTimeMillis()
            val acceptedAt = call.acceptedAt.takeIf { it > 0L } ?: now
            transaction.update(reference, mapOf(
                "status" to "accepted",
                "pendingUids" to FieldValue.arrayRemove(uid),
                "acceptedUids" to FieldValue.arrayUnion(uid),
                "acceptedAt" to acceptedAt,
                "updatedAt" to now
            ))
        }.addOnFailureListener { error ->
            onError(error.message ?: "Unable to answer the call.")
        }
    }

    fun rejectCall(callId: String, onError: (String) -> Unit = {}) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
        if (uid.isBlank()) {
            onError("Please sign in again before declining.")
            return
        }
        val reference = calls.document(callId)
        db.runTransaction { transaction ->
            val snapshot = transaction.get(reference)
            val call = KhahishCall.from(snapshot)
            if (uid !in call.pendingUids || uid !in call.participants) {
                throw IllegalStateException("This call invitation is no longer active.")
            }
            val now = System.currentTimeMillis()
            val updates = mutableMapOf<String, Any>(
                "pendingUids" to FieldValue.arrayRemove(uid),
                "updatedAt" to now
            )
            if (call.status == "ringing" && call.pendingUids.size == 1) {
                updates["status"] = "rejected"
            }
            transaction.update(reference, updates)
        }.addOnFailureListener { error ->
            onError(error.message ?: "Unable to decline the call.")
        }
    }

    fun addParticipants(
        callId: String,
        newParticipants: List<Pair<String, String>>,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
        val additions = newParticipants
            .filter { it.first.isNotBlank() && it.first != uid }
            .distinctBy { it.first }
        if (uid.isBlank() || additions.isEmpty()) {
            onError("Select at least one contact to add.")
            return
        }
        val reference = calls.document(callId)
        db.runTransaction { transaction ->
            val snapshot = transaction.get(reference)
            val call = KhahishCall.from(snapshot)
            if (uid !in call.participants || call.status !in listOf("ringing", "accepted")) {
                throw IllegalStateException("Only active call participants can add people.")
            }
            val fresh = additions.filter { it.first !in call.participants }
            if (fresh.isEmpty()) throw IllegalStateException("Those contacts are already in this call.")
            if (call.participants.size + fresh.size > 6) {
                throw IllegalStateException("A group call can have up to 6 people, including you.")
            }
            val names = call.participantNames.toMutableMap()
            fresh.forEach { names[it.first] = it.second.ifBlank { "Khahish User" } }
            val now = System.currentTimeMillis()
            val freshUids = fresh.map { it.first }
            transaction.update(reference, mapOf(
                "participants" to (call.participants + freshUids),
                "pendingUids" to (call.pendingUids + freshUids),
                "acceptedUids" to call.acceptedUids,
                "participantNames" to names,
                "updatedAt" to now
            ))
        }.addOnSuccessListener {
            KhahishPushClient.notifyIncomingCall(callId)
            onSuccess()
        }.addOnFailureListener { error ->
            onError(error.message ?: "Unable to add participants.")
        }
    }

    fun endCall(callId: String, onError: (String) -> Unit = {}) {
        updateStatus(callId, "ended", onError)
    }

    fun markMissed(callId: String, onError: (String) -> Unit = {}) {
        updateStatus(callId, "missed", onError)
    }

    private fun updateStatus(
        callId: String,
        status: String,
        onError: (String) -> Unit
    ) {
        val now = System.currentTimeMillis()
        val updates = mutableMapOf<String, Any>(
            "status" to status,
            "updatedAt" to now
        )
        if (status == "accepted") updates["acceptedAt"] = now
        if (status == "ended") updates["endedAt"] = now

        calls.document(callId).update(updates)
            .addOnFailureListener { error ->
            onError(error.message ?: "Unable to update call status.")
        }
    }
}
