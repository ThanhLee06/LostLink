package com.example.lostlink.data

import android.content.Context
import android.util.Log
import com.example.lostlink.notification.LostLinkMessagingService
import com.example.lostlink.notification.NotificationHelper
import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

data class FcmSessionSnapshot(
    val uid: String,
    val email: String,
    val isEmailVerified: Boolean,
) {
    val isVerifiedUthStudent: Boolean
        get() = uid.isNotBlank() &&
            isEmailVerified &&
            FirebaseAccountRepository.isAllowedEmail(email)
}

interface FcmTokenDataSource {
    fun currentSession(): FcmSessionSnapshot?
    fun hasNotificationPermission(): Boolean
    suspend fun isAccountActive(uid: String): Boolean
    suspend fun fetchInstallationId(): String
    suspend fun fetchFcmToken(): String
    suspend fun writeTokenDocument(
        uid: String,
        installationId: String,
        payload: Map<String, Any>,
    )
    suspend fun deleteTokenDocument(uid: String, installationId: String)
    suspend fun invalidateLocalMessagingToken()
}

class FirebaseFcmTokenDataSource(
    context: Context,
    authProvider: () -> FirebaseAuth = { FirebaseAuth.getInstance() },
    firestoreProvider: () -> FirebaseFirestore = { FirebaseFirestore.getInstance() },
    messagingProvider: () -> FirebaseMessaging = { FirebaseMessaging.getInstance() },
) : FcmTokenDataSource {
    private val appContext = context.applicationContext
    private val auth by lazy(authProvider)
    private val firestore by lazy(firestoreProvider)
    private val messaging by lazy(messagingProvider)

    override fun currentSession(): FcmSessionSnapshot? {
        val user = auth.currentUser ?: return null
        return FcmSessionSnapshot(
            uid = user.uid,
            email = user.email.orEmpty(),
            isEmailVerified = user.isEmailVerified,
        )
    }

    override fun hasNotificationPermission(): Boolean {
        val uid = auth.currentUser?.uid
        return NotificationHelper.hasNotificationPermission(appContext) &&
            NotificationHelper.isInAppNotificationEnabled(appContext, uid)
    }

    override suspend fun isAccountActive(uid: String): Boolean = withTimeout(TIMEOUT_MS) {
        try {
            val doc = firestore.collection("account_states")
                .document(uid)
                .get(Source.SERVER)
                .await()
            if (!doc.exists()) {
                true
            } else {
                doc.getString("status") == "ACTIVE"
            }
        } catch (e: FirebaseFirestoreException) {
            if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                // If client read on account_states/{uid} is not permitted in current live rules,
                // allow proceeding and let users/{uid}/fcmTokens/{installationId} rules enforce active state.
                true
            } else {
                throw e
            }
        }
    }

    override suspend fun fetchInstallationId(): String = withTimeout(TIMEOUT_MS) {
        // Obtain FirebaseInstallations.getInstance().id via runtime class present in Firebase SDK
        val clazz = Class.forName("com.google.firebase.installations.FirebaseInstallations")
        val instance = clazz.getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val idTask = clazz.getMethod("getId").invoke(instance) as Task<String>
        idTask.await().trim()
    }

    override suspend fun fetchFcmToken(): String = withTimeout(TIMEOUT_MS) {
        messaging.token.await().trim()
    }

    override suspend fun writeTokenDocument(
        uid: String,
        installationId: String,
        payload: Map<String, Any>,
    ) = withTimeout(TIMEOUT_MS) {
        firestore.collection("users")
            .document(uid)
            .collection("fcmTokens")
            .document(installationId)
            .set(payload)
            .await()
        Unit
    }

    override suspend fun deleteTokenDocument(
        uid: String,
        installationId: String,
    ) = withTimeout(TIMEOUT_MS) {
        firestore.collection("users")
            .document(uid)
            .collection("fcmTokens")
            .document(installationId)
            .delete()
            .await()
        Unit
    }

    override suspend fun invalidateLocalMessagingToken() = withTimeout(SIGN_OUT_TOKEN_DELETE_TIMEOUT_MS) {
        messaging.deleteToken().await()
        Unit
    }

    companion object {
        private const val TIMEOUT_MS = 15_000L
        private const val SIGN_OUT_TOKEN_DELETE_TIMEOUT_MS = 2_000L
    }
}


class FcmTokenRepository(
    private val dataSource: FcmTokenDataSource,
    private val timestampFactory: () -> Any = { FieldValue.serverTimestamp() },
) {
    private data class SyncedTokenRecord(
        val uid: String,
        val installationId: String,
        val token: String,
        val enabled: Boolean,
    )

    private val syncMutex = Mutex()
    @Volatile
    private var lastSyncedRecord: SyncedTokenRecord? = null


    suspend fun syncCurrentToken(
        expectedUid: String? = null,
        providedToken: String? = null,
        force: Boolean = providedToken != null,
    ): Result<Boolean> = syncMutex.withLock {
        try {
            val initialSession = validateEligibleSession(expectedUid) ?: return Result.success(false)
            val uid = initialSession.uid

            if (!dataSource.hasNotificationPermission()) {
                runCatching { Log.d(TAG, "Token sync skipped: notification permission not granted") }
                return Result.success(false)
            }

            val installationId = dataSource.fetchInstallationId().trim()
            if (!isValidInstallationId(installationId)) {
                return Result.failure(IllegalStateException("Invalid Firebase Installation ID"))
            }

            val rawToken = (providedToken ?: dataSource.fetchFcmToken()).trim()
            if (rawToken.isEmpty()) {
                return Result.failure(IllegalStateException("FCM token is blank"))
            }

            val targetRecord = SyncedTokenRecord(
                uid = uid,
                installationId = installationId,
                token = rawToken,
                enabled = true,
            )
            if (!force && lastSyncedRecord == targetRecord) {
                return Result.success(true)
            }

            // Re-verify session after async token/installationId resolution
            if (validateEligibleSession(uid) == null || !dataSource.hasNotificationPermission()) {
                runCatching { Log.d(TAG, "Token sync aborted: session or permission changed mid-flight") }
                return Result.success(false)
            }

            val active = dataSource.isAccountActive(uid)
            if (!active) {
                runCatching { Log.w(TAG, "Token sync skipped: account status is not ACTIVE for uid=$uid") }
                return Result.success(false)
            }

            // Final check immediately before Firestore write to prevent cross-account write races
            if (validateEligibleSession(uid) == null || !dataSource.hasNotificationPermission()) {
                runCatching { Log.d(TAG, "Token sync aborted right before write: session changed") }
                return Result.success(false)
            }

            val payload = buildTokenDocumentPayload(
                token = rawToken,
                enabled = true,
                updatedAt = timestampFactory(),
            )
            dataSource.writeTokenDocument(
                uid = uid,
                installationId = installationId,
                payload = payload,
            )
            lastSyncedRecord = targetRecord
            runCatching {
                Log.d(
                    TAG,
                    "Synced FCM token to users/$uid/fcmTokens/$installationId " +
                        "(${LostLinkMessagingService.redactTokenForLog(rawToken)})",
                )
            }
            Result.success(true)
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) {
                logSafeError("syncCurrentToken(timeout)", e)
                Result.failure(IllegalStateException("Đồng bộ FCM token quá thời gian chờ.", e))
            } else {
                throw e
            }
        } catch (e: Exception) {
            logSafeError("syncCurrentToken", e)
            Result.failure(e)
        }
    }


    suspend fun revokeCurrentInstallationToken(
        expectedUid: String,
        deleteDocument: Boolean = true,
        timeoutMs: Long = SIGN_OUT_REVOKE_TIMEOUT_MS,
    ): Result<Boolean> {
        return try {
            withTimeout(timeoutMs) {
                syncMutex.withLock {
                    val session = validateEligibleSession(expectedUid) ?: return@withLock Result.success(false)
                    val installationId = dataSource.fetchInstallationId().trim()
                    if (!isValidInstallationId(installationId)) {
                        return@withLock Result.failure(IllegalStateException("Invalid Firebase Installation ID"))
                    }
                    if (validateEligibleSession(session.uid) == null) {
                        return@withLock Result.success(false)
                    }
                    if (deleteDocument) {
                        dataSource.deleteTokenDocument(session.uid, installationId)
                        if (lastSyncedRecord?.uid == session.uid) {
                            lastSyncedRecord = null
                        }
                        runCatching {
                            Log.d(TAG, "Deleted FCM token document users/${session.uid}/fcmTokens/$installationId")
                        }
                    } else {
                        val token = dataSource.fetchFcmToken().trim()
                        if (token.isEmpty()) return@withLock Result.success(false)
                        val payload = buildTokenDocumentPayload(
                            token = token,
                            enabled = false,
                            updatedAt = timestampFactory(),
                        )
                        dataSource.writeTokenDocument(session.uid, installationId, payload)
                        lastSyncedRecord = SyncedTokenRecord(
                            uid = session.uid,
                            installationId = installationId,
                            token = token,
                            enabled = false,
                        )
                        runCatching {
                            Log.d(TAG, "Disabled FCM token document users/${session.uid}/fcmTokens/$installationId")
                        }
                    }
                    Result.success(true)
                }
            }
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) {
                logSafeError("revokeCurrentInstallationToken(timeout)", e)
                Result.failure(e)
            } else {
                throw e
            }
        } catch (e: Exception) {
            logSafeError("revokeCurrentInstallationToken", e)
            Result.failure(e)
        }
    }


    suspend fun signOutWithTokenCleanup(
        expectedUid: String?,
        onClearLocalNotifications: () -> Unit = {},
        onSignOutAuth: () -> Unit,
    ) {
        val cleanUid = expectedUid?.trim().orEmpty()
        if (cleanUid.isNotEmpty()) {
            revokeCurrentInstallationToken(
                expectedUid = cleanUid,
                deleteDocument = true,
            )
        }
        lastSyncedRecord = null
        runCatching { dataSource.invalidateLocalMessagingToken() }
            .onFailure { err -> logSafeError("invalidateLocalMessagingToken", err) }
        runCatching { onClearLocalNotifications() }
        onSignOutAuth()
    }

    private fun validateEligibleSession(expectedUid: String?): FcmSessionSnapshot? {
        val session = dataSource.currentSession() ?: return null
        if (!session.isVerifiedUthStudent) return null
        val target = expectedUid?.trim()?.takeIf { it.isNotEmpty() }
        if (target != null && session.uid != target) return null
        return session
    }

    private fun logSafeError(operation: String, error: Throwable) {
        runCatching {
            val code = (error as? FirebaseFirestoreException)?.code?.name ?: error::class.java.simpleName
            Log.w(TAG, "FCM token repository error in $operation: code=$code")
        }
    }

    companion object {
        internal const val TAG = "LostLinkFcmRepo"
        const val PLATFORM_ANDROID = "android"
        private const val SIGN_OUT_REVOKE_TIMEOUT_MS = 2_000L

        @Volatile
        private var instance: FcmTokenRepository? = null

        fun getInstance(context: Context): FcmTokenRepository {
            return instance ?: synchronized(this) {
                instance ?: FcmTokenRepository(
                    dataSource = FirebaseFcmTokenDataSource(context.applicationContext),
                ).also { instance = it }
            }
        }

        internal fun isValidInstallationId(installationId: String): Boolean {
            val clean = installationId.trim()
            return clean.isNotEmpty() && clean.length <= 128 && '/' !in clean
        }


        internal fun buildTokenDocumentPayload(
            token: String,
            enabled: Boolean,
            updatedAt: Any = FieldValue.serverTimestamp(),
        ): Map<String, Any> {
            val cleanToken = token.trim()
            require(cleanToken.isNotEmpty()) { "FCM token must not be blank" }
            return mapOf(
                "token" to cleanToken,
                "platform" to PLATFORM_ANDROID,
                "enabled" to enabled,
                "updatedAt" to updatedAt,
            )
        }
    }
}

