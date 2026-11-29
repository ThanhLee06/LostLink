package com.example.lostlink.notification

import android.Manifest
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.lostlink.data.FcmTokenRepository
import kotlinx.coroutines.launch


@Composable
fun NotificationPermissionEffect(
    currentUserId: String?,
    isUserVerifiedAndAllowed: Boolean,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    var showDeniedRationaleDialog by rememberSaveable { mutableStateOf(false) }

    fun syncTokenIfEligible() {
        val uid = currentUserId?.trim().orEmpty()
        if (isUserVerifiedAndAllowed && uid.isNotEmpty() && NotificationHelper.hasNotificationPermission(context)) {
            coroutineScope.launch {
                FcmTokenRepository.getInstance(context).syncCurrentToken(expectedUid = uid)
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { isGranted ->
        if (isGranted) {
            NotificationHelper.ensureNotificationChannel(context)
            runCatching { Log.d("LostLinkNotif", "POST_NOTIFICATIONS permission granted by user") }
            Toast.makeText(context, "Đã bật thông báo LostLink", Toast.LENGTH_SHORT).show()
            syncTokenIfEligible()
        } else {
            runCatching { Log.d("LostLinkNotif", "POST_NOTIFICATIONS permission denied by user") }
            showDeniedRationaleDialog = true
        }
    }

    DisposableEffect(lifecycleOwner, currentUserId, isUserVerifiedAndAllowed) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                syncTokenIfEligible()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(currentUserId, isUserVerifiedAndAllowed) {
        NotificationHelper.ensureNotificationChannel(context)
        val uid = currentUserId?.trim().orEmpty()
        val shouldRequest = NotificationHelper.shouldAutoRequestPermission(
            sdkInt = Build.VERSION.SDK_INT,
            isLoggedInAndVerified = isUserVerifiedAndAllowed,
            uid = uid,
            alreadyGranted = NotificationHelper.hasNotificationPermission(context),
            alreadyPromptedForUid = if (uid.isNotEmpty()) {
                NotificationHelper.hasBeenPromptedForUser(context, uid)
            } else {
                false
            },
        )
        if (shouldRequest && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            NotificationHelper.markPromptedForUser(context, uid)
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    if (showDeniedRationaleDialog) {
        NotificationPermissionRationaleDialog(
            onOpenSettings = {
                showDeniedRationaleDialog = false
                NotificationHelper.openAppNotificationSettings(context)
            },
            onDismiss = {
                showDeniedRationaleDialog = false
            },
        )
    }
}

@Composable
fun NotificationPermissionRationaleDialog(
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Quyền thông báo đang tắt",
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Text(
                text = "Bạn vẫn có thể sử dụng đầy đủ các chức năng của LostLink. " +
                    "Để nhận thông báo khi có cập nhật về bài đăng tìm đồ thất lạc, " +
                    "bạn có thể bật lại quyền Thông báo trong Cài đặt ứng dụng.",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onOpenSettings) {
                Text("Mở Cài đặt", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Để sau")
            }
        },
    )
}

