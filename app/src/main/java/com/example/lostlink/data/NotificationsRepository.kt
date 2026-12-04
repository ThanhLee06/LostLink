package com.example.lostlink.data

import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.tasks.await

data class AppNotification(
    val id: String,
    val type: String,
    val postId: String,
    val title: String,
    val body: String,
    val read: Boolean,
    val createdAtMillis: Long,
)

class NotificationsRepository(
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(),
) {
    fun observeNotifications(uid: String): Flow<List<AppNotification>> {
        val cleanUid = uid.trim()
        if (cleanUid.isEmpty()) return flowOf(emptyList())
        return callbackFlow {
            val registration = firestore
                .collection("users")
                .document(cleanUid)
                .collection("notifications")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(50)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        close(error)
                        return@addSnapshotListener
                    }
                    val items = snapshot?.documents
                        ?.mapNotNull(::parseSnapshot)
                        .orEmpty()
                    trySend(items)
                }
            awaitClose { registration.remove() }
        }
    }

    suspend fun markAsRead(uid: String, notificationId: String) {
        val cleanUid = uid.trim()
        val cleanId = notificationId.trim()
        if (cleanUid.isEmpty() || cleanId.isEmpty()) return
        firestore
            .collection("users")
            .document(cleanUid)
            .collection("notifications")
            .document(cleanId)
            .update(
                mapOf(
                    "read" to true,
                    "readAt" to FieldValue.serverTimestamp(),
                )
            )
            .await()
    }

    suspend fun markAllAsRead(uid: String, unreadIds: List<String>) {
        val cleanUid = uid.trim()
        if (cleanUid.isEmpty() || unreadIds.isEmpty()) return
        val col = firestore.collection("users").document(cleanUid).collection("notifications")
        unreadIds.chunked(400).forEach { chunk ->
            val batch = firestore.batch()
            chunk.forEach { id ->
                batch.update(
                    col.document(id),
                    mapOf("read" to true, "readAt" to FieldValue.serverTimestamp()),
                )
            }
            batch.commit().await()
        }
    }

    suspend fun deleteNotification(uid: String, notificationId: String) {
        val cleanUid = uid.trim()
        val cleanId = notificationId.trim()
        if (cleanUid.isEmpty() || cleanId.isEmpty()) return
        firestore
            .collection("users")
            .document(cleanUid)
            .collection("notifications")
            .document(cleanId)
            .delete()
            .await()
    }

    companion object {
        internal fun parseSnapshot(doc: DocumentSnapshot): AppNotification? {
            if (!doc.exists()) return null
            val postId = doc.getString("postId")?.trim().orEmpty()
            val title = doc.getString("title")?.trim().orEmpty()
            val body = doc.getString("body")?.trim().orEmpty()
            if (postId.isEmpty() || title.isEmpty()) return null
            return AppNotification(
                id = doc.id,
                type = doc.getString("type")?.trim().orEmpty(),
                postId = postId,
                title = title,
                body = body,
                read = doc.getBoolean("read") == true,
                createdAtMillis = doc.getTimestamp("createdAt")?.toDate()?.time ?: 0L,
            )
        }
    }
}
