package com.example.lostlink.notification

import android.util.Log
import com.example.lostlink.data.FcmTokenRepository
import com.example.lostlink.data.FirebaseAccountRepository
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch


class LostLinkMessagingService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            runCatching { Log.w(TAG, "onNewToken received blank token") }
            return
        }
        runCatching {
            Log.d(TAG, "onNewToken received: ${redactTokenForLog(trimmed)}")
        }
        tokenRefreshListener?.invoke(trimmed)
        val appCtx = runCatching { applicationContext }.getOrNull()
        if (appCtx != null) {
            serviceScope.launch {
                FcmTokenRepository.getInstance(appCtx).syncCurrentToken(providedToken = trimmed)
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val summary = buildSafeMessageSummary(
            messageId = message.messageId,
            hasNotification = message.notification != null,
            dataKeys = message.data.keys,
        )
        runCatching {
            Log.d(TAG, "onMessageReceived: $summary")
        }
        val currentVerifiedUid = runCatching {
            val accounts = FirebaseAccountRepository()
            accounts.currentUserId?.takeIf { accounts.isUserLoggedInAndVerified }
        }.getOrNull()
        val targetUid = message.data["targetUid"]
            ?: message.data["recipientUid"]
            ?: message.data["userId"]
            ?: message.data["uid"]

        val inAppEnabled = runCatching {
            NotificationHelper.isInAppNotificationEnabled(applicationContext, currentVerifiedUid)
        }.getOrDefault(true)

        if (!NotificationHelper.shouldDisplayIncomingMessage(currentVerifiedUid, targetUid, inAppEnabled)) {
            runCatching {
                Log.d(TAG, "onMessageReceived ignored: no matching active verified session or notifications disabled")
            }
            return
        }

        val title = message.notification?.title?.trim().takeUnless { it.isNullOrEmpty() }
            ?: message.data["title"]?.trim().takeUnless { it.isNullOrEmpty() }
        val body = message.notification?.body?.trim().takeUnless { it.isNullOrEmpty() }
            ?: message.data["body"]?.trim().takeUnless { it.isNullOrEmpty() }
        if (title != null && body != null) {
            NotificationHelper.showLocalNotification(
                context = applicationContext,
                title = title,
                body = body,
                postId = message.data["postId"],
                targetUid = targetUid?.trim()?.takeIf { it.isNotEmpty() } ?: currentVerifiedUid,
            )
        }
        messageReceivedListener?.invoke(message)
    }

    companion object {
        internal const val TAG = "LostLinkFCM"

        @Volatile
        var tokenRefreshListener: ((String) -> Unit)? = null

        @Volatile
        var messageReceivedListener: ((RemoteMessage) -> Unit)? = null


        internal fun redactTokenForLog(token: String): String {
            val clean = token.trim()
            if (clean.isEmpty()) return "token(empty)"
            return "token(present, len=${clean.length})"
        }


        internal fun buildSafeMessageSummary(
            messageId: String?,
            hasNotification: Boolean,
            dataKeys: Set<String>,
        ): String {
            val safeId = messageId?.takeIf { it.isNotBlank() } ?: "none"
            return "id=$safeId, hasNotification=$hasNotification, dataKeyCount=${dataKeys.size}"
        }

        fun checkMessagingAndFetchToken(onResult: ((Result<String>) -> Unit)? = null) {
            runCatching {
                FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                    if (!task.isSuccessful) {
                        val error = task.exception
                            ?: IllegalStateException("Unable to fetch FCM registration token")
                        runCatching {
                            Log.w(TAG, "FCM token check failed: ${error::class.java.simpleName}")
                        }
                        onResult?.invoke(Result.failure(error))
                        return@addOnCompleteListener
                    }
                    val token = task.result?.trim().orEmpty()
                    if (token.isEmpty()) {
                        val emptyError = IllegalStateException("FCM registration token is blank")
                        runCatching { Log.w(TAG, "FCM token check returned blank token") }
                        onResult?.invoke(Result.failure(emptyError))
                        return@addOnCompleteListener
                    }
                    runCatching {
                        Log.d(TAG, "FCM initialized successfully: ${redactTokenForLog(token)}")
                    }
                    onResult?.invoke(Result.success(token))
                }
            }.onFailure { error ->
                runCatching {
                    Log.w(TAG, "FirebaseMessaging initialization failed: ${error::class.java.simpleName}")
                }
                onResult?.invoke(Result.failure(error))
            }
        }
    }
}

