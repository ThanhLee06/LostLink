package com.example.lostlink.notification

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.lostlink.BuildConfig
import com.example.lostlink.MainActivity
import com.example.lostlink.R
import com.example.lostlink.ui.detail.PostDetailNavigation
import java.util.concurrent.atomic.AtomicInteger

object NotificationHelper {
    const val CHANNEL_ID = "lostlink_general_notifications"
    const val CHANNEL_NAME = "Thông báo LostLink"
    const val CHANNEL_DESCRIPTION = "Thông báo cập nhật bài đăng tìm đồ và hoạt động tài khoản trên LostLink."

    private const val PREFS_NAME = "lostlink_notification_prefs"
    private const val KEY_PROMPTED_PREFIX = "permission_prompted_"
    private const val KEY_IN_APP_ENABLED_PREFIX = "in_app_notif_enabled_"
    private const val TAG = "LostLinkNotif"
    private val notificationIdCounter = AtomicInteger(1001)

    internal fun requiresRuntimeNotificationPermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        return sdkInt >= Build.VERSION_CODES.TIRAMISU
    }

    internal fun shouldAutoRequestPermission(
        sdkInt: Int,
        isLoggedInAndVerified: Boolean,
        uid: String?,
        alreadyGranted: Boolean,
        alreadyPromptedForUid: Boolean,
    ): Boolean {
        return requiresRuntimeNotificationPermission(sdkInt) &&
            isLoggedInAndVerified &&
            !uid.isNullOrBlank() &&
            !alreadyGranted &&
            !alreadyPromptedForUid
    }

    internal fun canSendDebugTestNotification(
        isDebugBuild: Boolean,
        hasPermission: Boolean,
    ): Boolean {
        return isDebugBuild && hasPermission
    }


    internal fun shouldDisplayIncomingMessage(
        currentVerifiedUid: String?,
        messageTargetUid: String?,
        inAppNotificationEnabled: Boolean = true,
    ): Boolean {
        if (!inAppNotificationEnabled) return false
        val activeUid = currentVerifiedUid?.trim().orEmpty()
        if (activeUid.isEmpty()) return false
        val targetUid = messageTargetUid?.trim().orEmpty()
        return targetUid.isEmpty() || targetUid == activeUid
    }

    fun cancelAllNotifications(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context.applicationContext).cancelAll()
            Log.d(TAG, "Cleared all displayed notifications")
        }
    }

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = CHANNEL_DESCRIPTION
                }
                manager.createNotificationChannel(channel)
                runCatching { Log.d(TAG, "Created NotificationChannel id=$CHANNEL_ID") }
            }
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        val runtimeGranted = if (requiresRuntimeNotificationPermission()) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return runtimeGranted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun hasBeenPromptedForUser(context: Context, uid: String): Boolean {
        val cleanUid = uid.trim()
        if (cleanUid.isEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean("$KEY_PROMPTED_PREFIX$cleanUid", false)
    }

    fun markPromptedForUser(context: Context, uid: String) {
        val cleanUid = uid.trim()
        if (cleanUid.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("$KEY_PROMPTED_PREFIX$cleanUid", true).apply()
    }

    fun isInAppNotificationEnabled(context: Context, uid: String?): Boolean {
        val cleanUid = uid?.trim().orEmpty()
        if (cleanUid.isEmpty()) return true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean("$KEY_IN_APP_ENABLED_PREFIX$cleanUid", true)
    }

    fun setInAppNotificationEnabled(context: Context, uid: String?, enabled: Boolean) {
        val cleanUid = uid?.trim().orEmpty()
        if (cleanUid.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("$KEY_IN_APP_ENABLED_PREFIX$cleanUid", enabled).apply()
    }

    /**
     * Tap target for a notification. Works for foreground (onNewIntent), background and
     * killed-process starts (onCreate); MainActivity is singleTop and also uses CLEAR_TOP.
     */
    internal fun buildOpenPostIntent(context: Context, postId: String?, targetUid: String?): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            val cleanPostId = postId?.trim().orEmpty()
            if (cleanPostId.isNotEmpty()) {
                putExtra(PostDetailNavigation.EXTRA_POST_ID, cleanPostId)
                targetUid?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    putExtra(NotificationDeepLink.EXTRA_TARGET_UID, it)
                }
            }
        }

    @SuppressLint("MissingPermission")
    fun showLocalNotification(
        context: Context,
        title: String,
        body: String,
        postId: String? = null,
        notificationId: Int = notificationIdCounter.getAndIncrement(),
        targetUid: String? = null,
    ): Boolean {
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        if (!hasNotificationPermission(appContext)) {
            runCatching { Log.d(TAG, "Notification skipped: permission not granted") }
            return false
        }

        val intent = buildOpenPostIntent(appContext, postId, targetUid)
        // Distinct request code per (post, account) so a PendingIntent from an earlier
        // process (counter restarts at 1001) can never be recycled with stale extras.
        val requestCode = "${postId?.trim().orEmpty()}|${targetUid?.trim().orEmpty()}|$notificationId".hashCode()
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lostlink)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        return runCatching {
            NotificationManagerCompat.from(appContext).notify(notificationId, notification)
            Log.d(TAG, "Displayed local notification id=$notificationId")
            true
        }.getOrElse { error ->
            runCatching { Log.w(TAG, "Failed to display notification: ${error::class.java.simpleName}") }
            false
        }
    }

    fun showDebugTestNotification(context: Context): Boolean {
        val allowed = canSendDebugTestNotification(
            isDebugBuild = BuildConfig.DEBUG,
            hasPermission = hasNotificationPermission(context),
        )
        if (!allowed) return false
        return showLocalNotification(
            context = context,
            title = "Thông báo thử nghiệm LostLink (Debug)",
            body = "Notification Channel và quyền POST_NOTIFICATIONS đang hoạt động bình thường.",
        )
    }

    fun openAppNotificationSettings(context: Context) {
        val appContext = context.applicationContext
        val settingsIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", appContext.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching {
            context.startActivity(settingsIntent)
        }.onFailure {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", appContext.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }
}

