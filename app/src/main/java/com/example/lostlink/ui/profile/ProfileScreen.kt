package com.example.lostlink.ui.profile

import android.app.Activity
import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.lostlink.BuildConfig
import com.example.lostlink.data.FcmTokenRepository
import com.example.lostlink.notification.NotificationHelper
import com.example.lostlink.notification.NotificationPermissionRationaleDialog
import com.example.lostlink.ui.home.FeedNotice
import kotlinx.coroutines.launch
import com.example.lostlink.ui.home.HomeIcon
import com.example.lostlink.ui.home.HomePost
import com.example.lostlink.ui.home.HomeTokens
import com.example.lostlink.ui.home.LineIcon
import com.example.lostlink.ui.myposts.MyPostCard

@Composable
fun ProfileScreen(
    viewModel: ProfileViewModel,
    onPost: (String) -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    onEditPost: ((HomePost) -> Unit)? = null,
    onPostChanged: ((postId: String, action: String) -> Unit)? = null,
) {
    val state = viewModel.state
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current

    var showEditNameDialog by remember { mutableStateOf(false) }
    var showPersonalInfoDialog by remember { mutableStateOf(false) }
    var showHelpDialog by remember { mutableStateOf(false) }
    var showSignOutConfirmDialog by remember { mutableStateOf(false) }
    var showDeleteAccountDialog by remember { mutableStateOf(false) }
    var showReauthDialog by remember { mutableStateOf(false) }
    var deleteReason by remember { mutableStateOf("") }
    var reauthPassword by remember { mutableStateOf("") }
    var reauthError by remember { mutableStateOf<String?>(null) }
    var showNotificationSettingsDialog by remember { mutableStateOf(false) }
    var hasSystemNotificationPermission by remember {
        mutableStateOf(NotificationHelper.hasNotificationPermission(context))
    }
    var inAppNotificationsEnabled by remember(state.profile.userId) {
        mutableStateOf(NotificationHelper.isInAppNotificationEnabled(context, state.profile.userId))
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    DisposableEffect(lifecycleOwner, context, state.profile.userId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = NotificationHelper.hasNotificationPermission(context)
                hasSystemNotificationPermission = granted
                val uid = state.profile.userId
                inAppNotificationsEnabled = NotificationHelper.isInAppNotificationEnabled(context, uid)
                if (granted && inAppNotificationsEnabled && uid.isNotBlank()) {
                    coroutineScope.launch {
                        FcmTokenRepository.getInstance(context).syncCurrentToken(expectedUid = uid)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val profilePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { isGranted ->
        hasSystemNotificationPermission = NotificationHelper.hasNotificationPermission(context)
        if (isGranted) {
            NotificationHelper.ensureNotificationChannel(context)
            inAppNotificationsEnabled = true
            if (!state.notificationsEnabled) {
                viewModel.toggleNotifications()
            }
            val uid = state.profile.userId
            if (uid.isNotBlank()) {
                NotificationHelper.setInAppNotificationEnabled(context, uid, true)
                coroutineScope.launch {
                    FcmTokenRepository.getInstance(context).syncCurrentToken(expectedUid = uid, force = true)
                }
            }
            Toast.makeText(context, "Đã bật thông báo", Toast.LENGTH_SHORT).show()
        } else {
            showNotificationSettingsDialog = true
        }
    }

    var postToDelete by remember { mutableStateOf<HomePost?>(null) }
    var postToResolve by remember { mutableStateOf<HomePost?>(null) }
    var postToClose by remember { mutableStateOf<HomePost?>(null) }

    val googleReauthLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_CANCELED) {
            viewModel.cancelAccountDeletion()
            return@rememberLauncherForActivityResult
        }
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)
            val idToken = account?.idToken
            if (!idToken.isNullOrBlank()) {
                viewModel.reauthenticateWithGoogleAndRetryDeletion(
                    idToken = idToken,
                    reason = deleteReason.takeIf { it.isNotBlank() },
                    onSuccess = {
                        showReauthDialog = false
                        Toast.makeText(
                            context,
                            "Yêu cầu xóa tài khoản đã được tiếp nhận. Tài khoản đã bị khóa và đăng xuất.",
                            Toast.LENGTH_LONG
                        ).show()
                        onSignOut()
                    },
                    onError = { err ->
                        reauthError = err
                    }
                )
            } else {
                reauthError = "Không nhận được token xác thực từ Google."
            }
        } catch (e: Exception) {
            reauthError = "Xác thực Google thất bại: ${e.localizedMessage}"
        }
    }

    BoxWithConstraints(modifier.fillMaxSize().background(colors.background)) {
        val gutter = if (maxWidth >= 600.dp) 32.dp else HomeTokens.Gutter

        LazyColumn(
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(max = HomeTokens.MaxWidth)
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            contentPadding = PaddingValues(horizontal = gutter, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header title
            item(key = "header") {
                Text(
                    text = "Hồ sơ",
                    style = MaterialTheme.typography.headlineMedium,
                    color = colors.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
            }

            // Profile Card (Header card with info + stats)
            item(key = "profile_card") {
                ProfileHeaderCard(
                    profile = state.profile,
                    totalPosts = state.totalPostsCount,
                    openPosts = state.openPostsCount,
                    completedPosts = state.completedPostsCount,
                    onEditName = { showEditNameDialog = true }
                )
            }

            // Section: Tin của tôi (My Posts)
            item(key = "my_posts_header") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "Tin của tôi",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.onSurface,
                        modifier = Modifier.semantics { heading() }
                    )

                    // Tabs: Đang mở (X) | Hoàn tất (Y)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = state.selectedTab == ProfilePostTab.OPEN,
                            onClick = { viewModel.selectTab(ProfilePostTab.OPEN) },
                            label = { Text("Đang mở (${state.openPostsCount})") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = colors.primaryContainer,
                                selectedLabelColor = colors.onPrimaryContainer
                            )
                        )
                        FilterChip(
                            selected = state.selectedTab == ProfilePostTab.COMPLETED,
                            onClick = { viewModel.selectTab(ProfilePostTab.COMPLETED) },
                            label = { Text("Hoàn tất (${state.completedPostsCount})") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = colors.primaryContainer,
                                selectedLabelColor = colors.onPrimaryContainer
                            )
                        )
                    }
                }
            }

            // Loading / Error state or Posts List
            if (state.loading) {
                item(key = "loading") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        Text(
                            text = "Đang tải thông tin hồ sơ...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            } else if (state.error != null) {
                item(key = "error") {
                    FeedNotice(
                        title = "Chưa thể tải dữ liệu",
                        message = state.error,
                        action = "Thử lại",
                        onAction = { viewModel.loadProfileAndPosts() },
                        error = true
                    )
                }
            } else if (state.filteredPosts.isEmpty()) {
                item(key = "empty_posts") {
                    FeedNotice(
                        title = if (state.selectedTab == ProfilePostTab.OPEN) "Không có tin đang mở" else "Không có tin đã hoàn tất",
                        message = if (state.selectedTab == ProfilePostTab.OPEN)
                            "Các bài đăng tìm đồ hoặc báo nhặt được đang xử lý sẽ xuất hiện ở đây."
                        else "Các bài đăng đã tìm lại được đồ hoặc đã trao trả thành công sẽ xuất hiện ở đây.",
                        action = "Làm mới",
                        onAction = { viewModel.loadProfileAndPosts() }
                    )
                }
            } else {
                items(state.filteredPosts, key = { "user_post:${it.id}" }) { post ->
                    MyPostCard(
                        post = post,
                        moderationReason = state.moderationReasons[post.id],
                        onClick = { onPost(post.id) },
                        onEditClick = { if (!post.isHidden) onEditPost?.invoke(post) },
                        onToggleStatus = {
                            if (!post.isHidden) {
                                val isResolved = post.status.equals("RESOLVED", ignoreCase = true) ||
                                        post.status.equals("CLOSED", ignoreCase = true)
                                if (isResolved) {
                                    viewModel.markStatus(post, "OPEN") { result ->
                                        result.onSuccess {
                                            onPostChanged?.invoke(post.id, "OPEN")
                                            Toast.makeText(context, "Đã mở lại bài đăng", Toast.LENGTH_SHORT).show()
                                        }.onFailure { err ->
                                            Toast.makeText(context, err.localizedMessage ?: "Không thể cập nhật trạng thái.", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                } else {
                                    postToResolve = post
                                }
                            }
                        },
                        onCloseClick = { if (!post.isHidden) postToClose = post },
                        onDeleteClick = { postToDelete = post }
                    )
                }
            }

            // Options List Section (Thông tin cá nhân, Quyền riêng tư email, Thông báo, Trợ giúp, Đăng xuất)
            item(key = "options_section") {
                Surface(
                    color = colors.surface,
                    shape = HomeTokens.CardShape,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        OptionRow(
                            icon = HomeIcon.BADGE,
                            title = "Thông tin cá nhân",
                            onClick = { showPersonalInfoDialog = true }
                        )
                        HorizontalDivider(color = colors.outlineVariant)
                        OptionSwitchRow(
                            icon = HomeIcon.EMAIL,
                            title = "Hiển thị email trường để liên hệ",
                            subtitle = when {
                                state.isSavingEmailContact -> "Đang lưu cài đặt liên hệ…"
                                state.emailContactLoaded -> "Cho phép người khác xem email @ut.edu.vn trên bài đăng để dễ dàng liên hệ tìm đồ."
                                state.loading -> "Đang tải cài đặt liên hệ…"
                                else -> "Chưa tải được cài đặt liên hệ. Vui lòng thử lại."
                            },
                            checked = state.emailContactLoaded && state.profile.allowEmailContact,
                            enabled = state.emailContactLoaded && !state.loading && !state.isSavingEmailContact,
                            onCheckedChange = {
                                viewModel.toggleAllowEmailContact { result ->
                                    result.onSuccess { enabled ->
                                        val msg = if (enabled) "Đã bật hiển thị email liên hệ" else "Đã tắt hiển thị email liên hệ"
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }.onFailure { err ->
                                        Toast.makeText(context, err.message ?: "Không thể lưu cài đặt", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )
                        HorizontalDivider(color = colors.outlineVariant)
                        OptionRow(
                            icon = HomeIcon.BELL,
                            title = "Thông báo",
                            trailingText = if (
                                inAppNotificationsEnabled &&
                                hasSystemNotificationPermission
                            ) "Đang bật" else "Đã tắt",
                            onClick = {
                                hasSystemNotificationPermission = NotificationHelper.hasNotificationPermission(context)
                                if (!hasSystemNotificationPermission) {
                                    val uid = state.profile.userId
                                    if (
                                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        uid.isNotBlank() &&
                                        !NotificationHelper.hasBeenPromptedForUser(context, uid)
                                    ) {
                                        NotificationHelper.markPromptedForUser(context, uid)
                                        profilePermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        showNotificationSettingsDialog = true
                                    }
                                } else {
                                    val nextEnabled = !inAppNotificationsEnabled
                                    inAppNotificationsEnabled = nextEnabled
                                    if (state.notificationsEnabled != nextEnabled) {
                                        viewModel.toggleNotifications()
                                    }
                                    val uid = state.profile.userId
                                    if (uid.isNotBlank()) {
                                        NotificationHelper.setInAppNotificationEnabled(context, uid, nextEnabled)
                                        coroutineScope.launch {
                                            val repo = FcmTokenRepository.getInstance(context)
                                            if (nextEnabled) {
                                                repo.syncCurrentToken(expectedUid = uid, force = true)
                                            } else {
                                                repo.revokeCurrentInstallationToken(
                                                    expectedUid = uid,
                                                    deleteDocument = false,
                                                )
                                            }
                                        }
                                    }
                                    val msg = if (nextEnabled) "Đã bật thông báo" else "Đã tắt thông báo"
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                        HorizontalDivider(color = colors.outlineVariant)
                        OptionRow(
                            icon = HomeIcon.HELP,
                            title = "Trợ giúp & hỗ trợ",
                            onClick = { showHelpDialog = true }
                        )
                        HorizontalDivider(color = colors.outlineVariant)
                        OptionRow(
                            icon = HomeIcon.CLOSE,
                            title = "Xóa tài khoản",
                            titleColor = colors.error,
                            iconColor = colors.error,
                            onClick = {
                                deleteReason = ""
                                showDeleteAccountDialog = true
                            }
                        )
                        if (BuildConfig.DEBUG) {
                            HorizontalDivider(color = colors.outlineVariant)
                            OptionRow(
                                icon = HomeIcon.BELL,
                                title = "Gửi thông báo thử nghiệm (Debug)",
                                onClick = {
                                    if (NotificationHelper.showDebugTestNotification(context)) {
                                        Toast.makeText(
                                            context,
                                            "Đã gửi thông báo thử nghiệm (Debug)",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    } else {
                                        showNotificationSettingsDialog = true
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // Logout Action
            item(key = "logout_button") {
                Surface(
                    onClick = { showSignOutConfirmDialog = true },
                    color = colors.surface,
                    shape = HomeTokens.CardShape,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        LineIcon(HomeIcon.LOGOUT, colors.error, Modifier.size(20.dp))
                        Text(
                            text = "Đăng xuất",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.error
                        )
                    }
                }
            }

            item(key = "bottom_space") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // Dialogs
    if (showNotificationSettingsDialog) {
        NotificationPermissionRationaleDialog(
            onOpenSettings = {
                showNotificationSettingsDialog = false
                NotificationHelper.openAppNotificationSettings(context)
            },
            onDismiss = {
                showNotificationSettingsDialog = false
            },
        )
    }

    if (postToClose != null) {
        val post = postToClose!!
        AlertDialog(
            onDismissRequest = { postToClose = null },
            icon = {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(32.dp)
                )
            },
            title = { Text("Tạm đóng tin?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Bạn có chắc chắn muốn tạm đóng bài đăng \"${post.title}\" không?\n\n" +
                            "Bài đăng sẽ ẩn khỏi Trang chủ nhưng vẫn còn trong Tin của tôi. Bạn có thể mở lại bất cứ lúc nào."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.markStatus(post, "CLOSED") { result ->
                            result.onSuccess {
                                onPostChanged?.invoke(post.id, "CLOSED")
                                Toast.makeText(context, "Đã tạm đóng bài đăng", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.localizedMessage ?: "Không thể cập nhật trạng thái.", Toast.LENGTH_LONG).show()
                            }
                        }
                        postToClose = null
                    }
                ) {
                    Text("Tạm đóng tin", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { postToClose = null }) { Text("Hủy") }
            }
        )
    }

    if (postToResolve != null) {
        val post = postToResolve!!
        val actionName = if (post.isLost) "Đã tìm thấy đồ" else "Đã trao trả cho người mất"
        AlertDialog(
            onDismissRequest = { postToResolve = null },
            icon = {
                Icon(
                    Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = Color(0xFF137333),
                    modifier = Modifier.size(32.dp)
                )
            },
            title = { Text("Xác nhận hoàn thành", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Bạn có chắc chắn muốn xác nhận \"$actionName\" cho bài đăng \"${post.title}\" không?\n\n" +
                            "Bài đăng sẽ được chuyển sang mục Hoàn tất."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.markStatus(post, "RESOLVED") { result ->
                            result.onSuccess {
                                onPostChanged?.invoke(post.id, "RESOLVED")
                                Toast.makeText(context, "Đã cập nhật trạng thái hoàn tất", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.localizedMessage ?: "Không thể cập nhật trạng thái.", Toast.LENGTH_LONG).show()
                            }
                        }
                        postToResolve = null
                    }
                ) {
                    Text("Xác nhận", color = Color(0xFF137333), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { postToResolve = null }) { Text("Hủy") }
            }
        )
    }

    if (postToDelete != null) {
        val post = postToDelete!!
        AlertDialog(
            onDismissRequest = { postToDelete = null },
            title = { Text("Xoá bài đăng?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Bạn có chắc chắn muốn xoá vĩnh viễn bài đăng \"${post.title}\"? " +
                            "Hành động này không thể hoàn tác."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deletePost(post.id) { result ->
                            result.onSuccess {
                                onPostChanged?.invoke(post.id, "DELETED")
                                Toast.makeText(context, "Đã xoá bài đăng", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.localizedMessage ?: "Không thể xoá bài đăng.", Toast.LENGTH_LONG).show()
                            }
                        }
                        postToDelete = null
                    }
                ) {
                    Text("Xoá bài", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { postToDelete = null }) { Text("Hủy") }
            }
        )
    }

    if (showEditNameDialog) {
        EditNameDialog(
            currentName = state.profile.displayName,
            isSaving = state.isSavingName,
            onDismiss = { showEditNameDialog = false },
            onSave = { newName ->
                viewModel.updateDisplayName(newName) { result ->
                    result.onSuccess {
                        Toast.makeText(context, "Cập nhật tên hiển thị thành công!", Toast.LENGTH_SHORT).show()
                        showEditNameDialog = false
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "Cập nhật tên thất bại. Vui lòng thử lại.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    if (showPersonalInfoDialog) {
        PersonalInfoDialog(
            profile = state.profile,
            onDismiss = { showPersonalInfoDialog = false }
        )
    }

    if (showHelpDialog) {
        HelpSupportDialog(
            onDismiss = { showHelpDialog = false }
        )
    }

    if (showSignOutConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutConfirmDialog = false },
            title = { Text("Tài khoản") },
            text = { Text("Bạn có muốn đăng xuất khỏi LostLink?") },
            confirmButton = {
                TextButton(onClick = {
                    showSignOutConfirmDialog = false
                    onSignOut()
                }) {
                    Text("Đăng xuất", color = colors.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutConfirmDialog = false }) {
                    Text("Ở lại")
                }
            }
        )
    }

    if (showDeleteAccountDialog) {
        AlertDialog(
            onDismissRequest = {
                if (!viewModel.isDeletingAccount) showDeleteAccountDialog = false
            },
            icon = {
                Icon(
                    Icons.Outlined.Warning,
                    contentDescription = null,
                    tint = colors.error,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text(
                    "Xác nhận xóa tài khoản?",
                    fontWeight = FontWeight.Bold,
                    color = colors.error
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Khi xác nhận, tài khoản của bạn sẽ lập tức bị khóa ở trạng thái ĐANG XÓA (DELETING):",
                        fontWeight = FontWeight.SemiBold
                    )
                    Text("• Tất cả bài đăng của bạn sẽ ngay lập tức bị ẩn khỏi Trang chủ, Tìm kiếm và Ghép cặp.")
                    Text("• Phiên đăng nhập hiện tại sẽ bị thu hồi và bạn sẽ được đăng xuất.")
                    Text("• Hệ thống sẽ chặn tạo bài mới và tương tác trong lúc chờ dọn dẹp dữ liệu.")

                    OutlinedTextField(
                        value = deleteReason,
                        onValueChange = { deleteReason = it },
                        label = { Text("Lý do xóa tài khoản (tùy chọn)") },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        maxLines = 3,
                        enabled = !viewModel.isDeletingAccount
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !viewModel.isDeletingAccount,
                    onClick = {
                        viewModel.deleteAccount(
                            reason = deleteReason.takeIf { it.isNotBlank() },
                            onSuccess = {
                                showDeleteAccountDialog = false
                                Toast.makeText(
                                    context,
                                    "Yêu cầu xóa tài khoản đã được tiếp nhận. Tài khoản đã bị khóa và đăng xuất.",
                                    Toast.LENGTH_LONG
                                ).show()
                                onSignOut()
                            },
                            onRequireReauth = {
                                showDeleteAccountDialog = false
                                reauthPassword = ""
                                reauthError = null
                                showReauthDialog = true
                            },
                            onError = { err ->
                                Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                            }
                        )
                    }
                ) {
                    if (viewModel.isDeletingAccount) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("Xác nhận xóa", color = colors.error, fontWeight = FontWeight.Bold)
                    }
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !viewModel.isDeletingAccount,
                    onClick = { showDeleteAccountDialog = false }
                ) {
                    Text("Hủy")
                }
            }
        )
    }

    if (showReauthDialog) {
        val isGoogleUser = viewModel.isGoogleUser
        AlertDialog(
            onDismissRequest = {
                if (!viewModel.isDeletingAccount) showReauthDialog = false
            },
            icon = {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text("Xác thực lại danh tính", fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (isGoogleUser) {
                        Text(
                            "Để bảo mật cho thao tác xóa tài khoản, hệ thống yêu cầu bạn xác thực lại gần nhất (trong vòng 5 phút). Vì bạn đăng nhập bằng Google, vui lòng nhấn nút bên dưới để xác thực lại với tài khoản Google sinh viên của bạn:"
                        )
                    } else {
                        Text(
                            "Để bảo mật cho thao tác xóa tài khoản, hệ thống yêu cầu bạn xác thực lại gần nhất (trong vòng 5 phút). Vui lòng nhập mật khẩu của tài khoản:"
                        )
                        OutlinedTextField(
                            value = reauthPassword,
                            onValueChange = {
                                reauthPassword = it
                                reauthError = null
                            },
                            label = { Text("Mật khẩu tài khoản") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !viewModel.isDeletingAccount
                        )
                    }
                    if (reauthError != null) {
                        Text(
                            text = reauthError!!,
                            color = colors.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                if (isGoogleUser) {
                    Button(
                        enabled = !viewModel.isDeletingAccount,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.error),
                        onClick = {
                            reauthError = null
                            try {
                                val resId = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
                                val defaultWebClientId = if (resId != 0) context.resources.getString(resId) else ""
                                val gsoBuilder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestEmail()
                                if (defaultWebClientId.isNotBlank()) {
                                    gsoBuilder.requestIdToken(defaultWebClientId)
                                }
                                val googleSignInClient = GoogleSignIn.getClient(context, gsoBuilder.build())
                                googleSignInClient.signOut().addOnCompleteListener {
                                    googleReauthLauncher.launch(googleSignInClient.signInIntent)
                                }
                            } catch (e: Exception) {
                                reauthError = "Không thể mở hộp thoại xác thực Google: ${e.localizedMessage}"
                            }
                        }
                    ) {
                        if (viewModel.isDeletingAccount) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        } else {
                            Text("Xác thực Google & Xóa", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                } else {
                    TextButton(
                        enabled = reauthPassword.isNotBlank() && !viewModel.isDeletingAccount,
                        onClick = {
                            viewModel.reauthenticateAndRetryDeletion(
                                password = reauthPassword,
                                reason = deleteReason.takeIf { it.isNotBlank() },
                                onSuccess = {
                                    showReauthDialog = false
                                    Toast.makeText(
                                        context,
                                        "Yêu cầu xóa tài khoản đã được tiếp nhận. Tài khoản đã bị khóa và đăng xuất.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    onSignOut()
                                },
                                onError = { err ->
                                    reauthError = err
                                }
                            )
                        }
                    ) {
                        if (viewModel.isDeletingAccount) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Text("Xác thực & Xóa", color = colors.error, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !viewModel.isDeletingAccount,
                    onClick = { showReauthDialog = false }
                ) {
                    Text("Hủy")
                }
            }
        )
    }
}

@Composable
private fun ProfileHeaderCard(
    profile: UserProfile,
    totalPosts: Int,
    openPosts: Int,
    completedPosts: Int,
    onEditName: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    Surface(
        color = colors.surface,
        shape = HomeTokens.CardShape,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            // User identity row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Initials Circle Avatar
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .background(colors.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = profile.initials,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = colors.onPrimaryContainer
                    )
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = profile.displayName.ifBlank { "Sinh viên UTH" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            color = colors.primaryContainer,
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Text(
                                text = "MSSV: ${profile.mssv}",
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = colors.onPrimaryContainer
                            )
                        }
                    }
                    Text(
                        text = profile.email,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }

                // Chỉnh sửa button
                OutlinedButton(
                    onClick = onEditName,
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.heightIn(min = 44.dp)
                ) {
                    Text("Chỉnh sửa", style = MaterialTheme.typography.labelMedium)
                }
            }

            HorizontalDivider(color = colors.outlineVariant)

            // Stats row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatItem(count = totalPosts, label = "tin đã đăng")
                VerticalDivider(modifier = Modifier.height(32.dp), color = colors.outlineVariant)
                StatItem(count = openPosts, label = "đang mở")
                VerticalDivider(modifier = Modifier.height(32.dp), color = colors.outlineVariant)
                StatItem(count = completedPosts, label = "hoàn tất")
            }
        }
    }
}

@Composable
private fun StatItem(count: Int, label: String) {
    val colors = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "$count",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = colors.onSurface
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
        )
    }
}

@Composable
private fun OptionRow(
    icon: HomeIcon,
    title: String,
    trailingText: String? = null,
    titleColor: Color? = null,
    iconColor: Color? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        LineIcon(icon, iconColor ?: colors.onSurfaceVariant, Modifier.size(20.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = titleColor ?: colors.onSurface,
            modifier = Modifier.weight(1f)
        )
        if (trailingText != null) {
            Text(
                text = trailingText,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant
            )
        } else {
            LineIcon(HomeIcon.CHEVRON, colors.onSurfaceVariant, Modifier.size(18.dp))
        }
    }
}

@Composable
private fun OptionSwitchRow(
    icon: HomeIcon,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        LineIcon(icon, colors.onSurfaceVariant, Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

@Composable
private fun EditNameDialog(
    currentName: String,
    isSaving: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var nameText by remember { mutableStateOf(currentName) }
    val cleanName = nameText.trim().replace(Regex("""[\r\n\t]"""), " ")
    val validationError = remember(nameText) {
        when {
            cleanName.isEmpty() -> "Tên hiển thị không được để trống."
            cleanName.length < 2 -> "Tên hiển thị phải từ 2 đến 50 ký tự."
            cleanName.length > 50 -> "Tên hiển thị quá dài (tối đa 50 ký tự)."
            else -> null
        }
    }
    val isValid = validationError == null

    AlertDialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        title = { Text("Chỉnh sửa tên hiển thị", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    value = nameText,
                    onValueChange = { if (it.length <= 60) nameText = it },
                    label = { Text("Tên hiển thị") },
                    placeholder = { Text("Nhập tên hiển thị mới...") },
                    singleLine = true,
                    enabled = !isSaving,
                    isError = nameText.isNotBlank() && !isValid,
                    supportingText = {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            if (nameText.isNotBlank() && validationError != null) {
                                Text(validationError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            } else {
                                Text("Từ 2 đến 50 ký tự", style = MaterialTheme.typography.bodySmall)
                            }
                            Text("${cleanName.length}/50", style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (isValid && !isSaving) onSave(nameText) },
                enabled = isValid && !isSaving
            ) {
                if (isSaving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Đang lưu...")
                } else {
                    Text("Lưu thay đổi")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isSaving
            ) {
                Text("Hủy")
            }
        }
    )
}

@Composable
private fun PersonalInfoDialog(
    profile: UserProfile,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Thông tin cá nhân", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DetailRow("Mã số sinh viên (MSSV)", profile.mssv, isHighlight = true)
                DetailRow("Email trường (@ut.edu.vn)", profile.email)
                DetailRow("Tên hiển thị", profile.displayName)
                DetailRow("Ngày tham gia", profile.joinDateFormatted)
                DetailRow(
                    "Xác minh email",
                    if (profile.isEmailVerified) "Đã xác minh" else "Chưa xác minh",
                    isVerified = profile.isEmailVerified
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Đóng")
            }
        }
    )
}

@Composable
private fun DetailRow(
    label: String,
    value: String,
    isHighlight: Boolean = false,
    isVerified: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                value,
                style = if (isHighlight) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
                fontWeight = if (isHighlight) FontWeight.Bold else FontWeight.Medium,
                color = if (isHighlight) colors.primary else colors.onSurface
            )
            if (isVerified) {
                LineIcon(HomeIcon.CHECK, colors.primary, Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun HelpSupportDialog(
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Trợ giúp & Hỗ trợ") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "LostLink là ứng dụng hỗ trợ sinh viên UTH tìm kiếm đồ thất lạc trong khuôn viên trường.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    "• Email hỗ trợ: support@ut.edu.vn\n• Kênh tiếp nhận: Phòng Công tác Sinh viên UTH\n• Phòng làm việc: Văn phòng Đoàn Thanh niên UTH",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Đóng")
            }
        }
    )
}
