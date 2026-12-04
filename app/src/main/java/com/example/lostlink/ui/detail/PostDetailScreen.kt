package com.example.lostlink.ui.detail

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.example.lostlink.data.FirebaseAccountRepository
import com.example.lostlink.data.PostReportValidator
import com.example.lostlink.data.PostRepository
import com.example.lostlink.data.ReportReason
import com.example.lostlink.ui.home.*
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PostDetailScreen(
    state: PostDetailState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onEditPost: ((HomePost) -> Unit)? = null,
    currentUserId: String? = null,
    onPostChanged: ((postId: String, action: String) -> Unit)? = null,
    onOpenPost: ((String) -> Unit)? = null,
    onToggleSave: (() -> Unit)? = null,
    snackbarHostState: SnackbarHostState? = null,
    onOpenReport: (() -> Unit)? = null,
    onDismissReport: (() -> Unit)? = null,
    onSelectReportReason: ((ReportReason) -> Unit)? = null,
    onUpdateReportDescription: ((String) -> Unit)? = null,
    onSubmitReport: (() -> Unit)? = null,
    onDismissReportNotice: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val activeUserId = currentUserId ?: remember { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid }
    val isOwner = state.detail != null && state.detail.post.authorId.isNotBlank() && state.detail.post.authorId == activeUserId
    val canShowReport = state.canShowReportOption(activeUserId)

    if (state.isReportDialogOpen && canShowReport) {
        PostReportDialog(
            state = state,
            onDismiss = { onDismissReport?.invoke() },
            onSelectReason = { onSelectReportReason?.invoke(it) },
            onUpdateDescription = { onUpdateReportDescription?.invoke(it) },
            onSubmit = { onSubmitReport?.invoke() },
        )
    }

    Box(Modifier.fillMaxSize().background(colors.background).testTag("post-detail")) {
        Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(HomeTokens.Target)
                .semantics { contentDescription = "Quay lại trang chủ" }) {
                LineIcon(HomeIcon.BACK, colors.onSurface, Modifier.size(24.dp))
            }
            Text("Chi tiết tin", style = MaterialTheme.typography.titleMedium, color = colors.onSurface,
                textAlign = TextAlign.Center, modifier = Modifier.weight(1f).semantics { heading() })
            if (isOwner && onEditPost != null && state.detail?.post?.isHidden != true) {
                TextButton(onClick = { state.detail?.post?.let { onEditPost(it) } }) {
                    Text("Chỉnh sửa", color = colors.primary, fontWeight = FontWeight.Bold)
                }
            }
            if (onToggleSave != null && state.status == DetailStatus.READY && state.detail != null) {
                IconButton(
                    onClick = onToggleSave,
                    enabled = !state.isSavePending,
                    modifier = Modifier
                        .size(HomeTokens.Target)
                        .testTag("detail-save-button")
                        .semantics {
                            contentDescription = if (state.isSaved) "Bỏ thích bài đăng" else "Thích bài đăng"
                        },
                ) {
                    Icon(
                        imageVector = if (state.isSaved) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder,
                        contentDescription = null,
                        tint = if (state.isSaved) Color(0xFFE53935) else colors.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            if (canShowReport && onOpenReport != null) {
                IconButton(
                    onClick = onOpenReport,
                    enabled = !state.isReportPending,
                    modifier = Modifier
                        .size(HomeTokens.Target)
                        .testTag("detail-report-top-button")
                        .semantics {
                            contentDescription = if (state.isReported) "Đã báo cáo bài viết" else "Báo cáo bài viết"
                        },
                ) {
                    Icon(
                        imageVector = if (state.isReported) Icons.Rounded.Flag else Icons.Outlined.Flag,
                        contentDescription = null,
                        tint = if (state.isReported) colors.error else colors.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            } else if (onToggleSave == null && !(isOwner && onEditPost != null && state.detail?.post?.isHidden != true)) {
                Spacer(Modifier.width(HomeTokens.Target))
            }
        }
        Box(Modifier.weight(1f)) {
            Crossfade(targetState = state.status, label = "postDetailStatus") { status ->
            when (status) {
                DetailStatus.IDLE, DetailStatus.LOADING -> Column(Modifier.fillMaxSize().padding(24.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }, horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                    Text("Đang tải bài đăng…", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
                DetailStatus.READY -> state.detail?.let { detail ->
                    key(detail.post.id) {
                        DetailContent(
                            detail = detail,
                            state = state,
                            currentUserId = activeUserId,
                            onEditPost = onEditPost,
                            onPostChanged = onPostChanged,
                            onOpenPost = onOpenPost,
                            onBack = onBack,
                            onRetry = onRetry,
                            onOpenReport = onOpenReport,
                            onDismissReportNotice = onDismissReportNotice,
                        )
                    }
                }
                else -> DetailFailure(state, onBack, onRetry)
            }
            }
        }
        }
        if (snackbarHostState != null) {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Composable
private fun DetailContent(
    detail: PostDetail,
    state: PostDetailState,
    currentUserId: String? = null,
    onEditPost: ((HomePost) -> Unit)? = null,
    onPostChanged: ((postId: String, action: String) -> Unit)? = null,
    onOpenPost: ((String) -> Unit)? = null,
    onBack: () -> Unit = {},
    onRetry: () -> Unit = {},
    onOpenReport: (() -> Unit)? = null,
    onDismissReportNotice: (() -> Unit)? = null,
) {
    val post = detail.post
    val context = LocalContext.current
    val isAuthor = !currentUserId.isNullOrBlank() && post.authorId.isNotBlank() && currentUserId == post.authorId
    val canShowReport = state.canShowReportOption(currentUserId)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 700.dp && LocalDensity.current.fontScale <= 1.3f
        val gutter = if (maxWidth >= 600.dp) 32.dp else HomeTokens.Gutter
        LazyColumn(state = rememberLazyListState(), modifier = Modifier.fillMaxHeight().widthIn(max = 1040.dp)
            .fillMaxWidth().align(Alignment.TopCenter).testTag("detail-list"),
            contentPadding = PaddingValues(start = gutter, end = gutter, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)) {
            item(key = "overview") {
                if (wide) Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    PostDetailGallery(post.images, post.title, Modifier.weight(1f), wide = true)
                    DetailSummary(post, Modifier.weight(1f), isAuthor, onEditPost, onPostChanged, onBack, onRetry)
                } else Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    PostDetailGallery(post.images, post.title)
                    DetailSummary(post, isOwner = isAuthor, onEditPost = onEditPost, onPostChanged = onPostChanged, onBack = onBack, onRetry = onRetry)
                }
            }
            item(key = "facts") { DetailFacts(detail) }
            if (isAuthor && post.isHidden) item(key = "moderation") {
                DetailSection("Tin đang bị ẩn") {
                    Text(detail.moderationReason ?: "Người quản trị đã ẩn bài đăng này.")
                }
            }
            item(key = "description") {
                DetailSection("Mô tả") {
                    Text(post.description.ifBlank { "Người đăng chưa thêm mô tả." },
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("detail-description"))
                }
            }
            item(key = "author") {
                DetailSection("Liên hệ người đăng") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(44.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                                LineIcon(HomeIcon.PERSON, MaterialTheme.colorScheme.onPrimaryContainer, Modifier.size(24.dp))
                            }
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = post.authorName.ifBlank { "Sinh viên UTH" },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.testTag("detail-author")
                                    )
                                    if (isAuthor) {
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                            modifier = Modifier.testTag("author-self-badge")
                                        ) {
                                            Text(
                                                text = "Bài của bạn",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }

                                if (isAuthor) {
                                    Text(
                                        text = "Bạn là tác giả bài viết này",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag("author-self-notice")
                                    )
                                } else if (post.allowContact && post.contactEmail.isNotBlank()) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        LineIcon(HomeIcon.EMAIL, MaterialTheme.colorScheme.primary, Modifier.size(16.dp))
                                        Text(
                                            text = post.contactEmail,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.testTag("author-email-text")
                                        )
                                    }
                                } else {
                                    Text(
                                        text = "Người đăng không công khai email liên hệ",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.testTag("author-email-hidden")
                                    )
                                }
                            }
                        }

                        // Ẩn khu vực nút liên hệ nếu người xem chính là tác giả bài viết
                        if (!isAuthor && post.allowContact && post.contactEmail.isNotBlank()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Button(
                                    onClick = {
                                        try {
                                            val emailIntent = Intent(Intent.ACTION_SENDTO).apply {
                                                data = Uri.parse("mailto:${post.contactEmail}")
                                                putExtra(Intent.EXTRA_SUBJECT, "LostLink - Liên hệ về bài đăng: ${post.title}")
                                            }
                                            context.startActivity(Intent.createChooser(emailIntent, "Gửi email cho người đăng"))
                                        } catch (e: Exception) {
                                            Toast.makeText(context, "Không tìm thấy ứng dụng email", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp)
                                        .testTag("btn-send-email"),
                                    shape = HomeTokens.ImageShape
                                ) {
                                    LineIcon(HomeIcon.EMAIL, MaterialTheme.colorScheme.onPrimary, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Gửi Email")
                                }

                                OutlinedButton(
                                    onClick = {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        val clip = ClipData.newPlainText("Email người đăng", post.contactEmail)
                                        clipboard.setPrimaryClip(clip)
                                        Toast.makeText(context, "Đã sao chép địa chỉ email", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp)
                                        .testTag("btn-copy-email"),
                                    shape = HomeTokens.ImageShape
                                ) {
                                    Text("Sao chép")
                                }
                            }
                        }
                    }
                }
            }
            // Khu vực Gợi ý ghép cặp: chỉ hiển thị cho chủ bài đang OPEN và chưa bị ẩn
            if (isAuthor && !post.isHidden && post.status == "OPEN" && !currentUserId.isNullOrBlank()) {
                item(key = "matches") {
                    PostDetailMatchesSection(
                        post = post,
                        currentUserId = currentUserId,
                        onOpenCounterpartPost = onOpenPost,
                        onPostChanged = onPostChanged,
                    )
                }
            }
            // Khu vực Báo cáo bài viết: ẩn hoàn toàn đối với bài đăng của chính bản thân
            if (canShowReport) {
                item(key = "report") {
                    DetailReportSection(
                        state = state,
                        onOpenReport = { onOpenReport?.invoke() },
                        onDismissNotice = { onDismissReportNotice?.invoke() },
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailReportSection(
    state: PostDetailState,
    onOpenReport: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().testTag("detail-report-section"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.reportNoticeMessage.isNullOrBlank()) {
            Surface(
                color = colors.secondaryContainer,
                shape = HomeTokens.CardShape,
                border = BorderStroke(1.dp, colors.outlineVariant),
                modifier = Modifier.fillMaxWidth().testTag("detail-report-notice"),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = state.reportNoticeMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSecondaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismissNotice) {
                        Text("Đóng", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        Surface(
            color = colors.surface,
            shape = HomeTokens.CardShape,
            border = BorderStroke(1.dp, colors.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            val reportInfo = state.reportInfo
            val statusLabel = reportInfo?.statusBadgeText ?: "Đang chờ duyệt"
            val isProcessed = reportInfo?.status?.isProcessed == true
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (state.isReported) "Bạn đã báo cáo bài viết này" else "Phát hiện nội dung bất thường?",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.onSurface,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (state.isReported) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = if (isProcessed) colors.primaryContainer else Color(0xFFFFF3E0),
                                    modifier = Modifier.testTag("report-status-badge"),
                                ) {
                                    Text(
                                        text = statusLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isProcessed) colors.onPrimaryContainer else Color(0xFFE65100),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text = when {
                                !state.isReported ->
                                    "Báo cáo cho quản trị viên nếu bài viết vi phạm quy định hoặc sai sự thật."
                                isProcessed ->
                                    "Quản trị viên đã hoàn tất xử lý báo cáo của bạn ($statusLabel)."
                                else ->
                                    "Báo cáo của bạn đã được lưu vào hàng chờ và đang chờ quản trị viên xét duyệt."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }

                    OutlinedButton(
                        onClick = onOpenReport,
                        enabled = !state.isReportPending,
                        shape = HomeTokens.ImageShape,
                        border = BorderStroke(
                            1.dp,
                            if (state.isReported) colors.outlineVariant else colors.error.copy(alpha = 0.6f),
                        ),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = if (state.isReported) colors.onSurfaceVariant else colors.error,
                        ),
                        modifier = Modifier
                            .heightIn(min = 42.dp)
                            .testTag("btn-report-post"),
                    ) {
                        Icon(
                            imageVector = if (state.isReported) Icons.Rounded.Flag else Icons.Outlined.Flag,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (state.isReported) "Đã báo cáo" else "Báo cáo bài viết",
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (state.isReported && (reportInfo?.reason != null || !reportInfo?.publicNote.isNullOrBlank())) {
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        reportInfo?.reason?.let { r ->
                            Text(
                                text = "Lý do đã gửi: ${r.label}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        if (!reportInfo?.publicNote.isNullOrBlank()) {
                            Text(
                                text = "Phản hồi từ Quản trị viên: ${reportInfo?.publicNote}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary,
                                modifier = Modifier.testTag("report-admin-note"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PostReportDialog(
    state: PostDetailState,
    onDismiss: () -> Unit,
    onSelectReason: (ReportReason) -> Unit,
    onUpdateDescription: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val maxChars = PostReportValidator.MAX_DESCRIPTION_LENGTH
    val currentChars = state.reportDescriptionLength
    val isOverLimit = state.isReportDescriptionTooLong
    val errorText = state.reportValidationError ?: state.reportSubmitError

    AlertDialog(
        onDismissRequest = {
            if (!state.isReportPending) onDismiss()
        },
        properties = DialogProperties(
            dismissOnBackPress = !state.isReportPending,
            dismissOnClickOutside = !state.isReportPending,
        ),
        modifier = Modifier.testTag("report-dialog"),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Flag,
                    contentDescription = null,
                    tint = colors.error,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = "Báo cáo bài viết",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Vui lòng chọn lý do báo cáo phù hợp để quản trị viên kiểm tra và xử lý:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ReportReason.entries.forEach { reason ->
                        val selected = state.selectedReportReason == reason
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) colors.primaryContainer.copy(alpha = 0.45f) else colors.surface,
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) colors.primary else colors.outlineVariant,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("report-reason-${reason.code}")
                                .clickable(enabled = !state.isReportPending) {
                                    onSelectReason(reason)
                                },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = null,
                                    enabled = !state.isReportPending,
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = reason.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface,
                                    )
                                    Text(
                                        text = reason.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(
                        value = state.reportDescription,
                        onValueChange = onUpdateDescription,
                        enabled = !state.isReportPending,
                        isError = isOverLimit,
                        label = { Text("Mô tả ngắn (không bắt buộc)") },
                        placeholder = { Text("Cung cấp thêm chi tiết nếu cần...") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("report-description-input"),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (isOverLimit) "Vượt quá giới hạn ký tự cho phép" else "Tối đa $maxChars ký tự",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isOverLimit) colors.error else colors.onSurfaceVariant,
                        )
                        Text(
                            text = "$currentChars/$maxChars",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isOverLimit) colors.error else colors.onSurfaceVariant,
                            fontWeight = if (isOverLimit) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.testTag("report-description-counter"),
                        )
                    }
                }

                if (!errorText.isNullOrBlank()) {
                    Surface(
                        color = colors.errorContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth().testTag("report-error-box"),
                    ) {
                        Text(
                            text = errorText,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onErrorContainer,
                            modifier = Modifier
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .testTag("report-error-text"),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onSubmit,
                enabled = !state.isReportPending && !isOverLimit,
                colors = ButtonDefaults.buttonColors(containerColor = colors.error),
                modifier = Modifier.testTag("report-submit-button"),
            ) {
                if (state.isReportPending) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = colors.onError,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Đang gửi...", fontWeight = FontWeight.Bold)
                } else {
                    Text("Gửi báo cáo", fontWeight = FontWeight.Bold)
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !state.isReportPending,
                modifier = Modifier.testTag("report-cancel-button"),
            ) {
                Text("Hủy")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailSummary(
    post: HomePost,
    modifier: Modifier = Modifier,
    isOwner: Boolean = false,
    onEditPost: ((HomePost) -> Unit)? = null,
    onPostChanged: ((postId: String, action: String) -> Unit)? = null,
    onBack: () -> Unit = {},
    onRetry: () -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember(context) { PostRepository(context.applicationContext) }
    val accounts = remember { FirebaseAccountRepository() }
    var mutating by remember(post.id) { mutableStateOf(false) }
    fun mutate(action: String) {
        val uid = accounts.currentUserId ?: return
        if (mutating || uid != post.authorId || !accounts.isUserLoggedInAndVerified) return
        mutating = true
        scope.launch {
            try {
                if (action == "DELETED") repository.deletePost(uid, post.id)
                else repository.updatePostStatus(uid, post.id, action)
                if (accounts.currentUserId != uid || !accounts.isUserLoggedInAndVerified) return@launch
                onPostChanged?.invoke(post.id, action)
                if (action == "DELETED") onBack() else onRetry()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (accounts.currentUserId == uid) Toast.makeText(context,
                    error.localizedMessage ?: "Thao tác thất bại.", Toast.LENGTH_LONG).show()
            } finally { mutating = false }
        }
    }
    var showResolveDialog by remember { mutableStateOf(false) }
    var showCloseDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    val isResolvedOrClosed = post.status.equals("RESOLVED", ignoreCase = true) ||
            post.status.equals("CLOSED", ignoreCase = true)
    val resolveActionLabel = if (post.isLost) "Đã tìm thấy đồ" else "Đã trao trả cho người mất"

    if (showResolveDialog) {
        AlertDialog(
            onDismissRequest = { showResolveDialog = false },
            icon = {
                Icon(
                    Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = Color(0xFF137333),
                    modifier = Modifier.size(32.dp)
                )
            },
            title = { Text("Xác nhận hoàn thành", fontWeight = FontWeight.Bold) },
            text = { Text("Bạn có chắc chắn muốn xác nhận \"$resolveActionLabel\" cho bài đăng này không?\n\nBài đăng sẽ được chuyển sang mục Hoàn tất.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResolveDialog = false
                        mutate("RESOLVED")
                    }
                ) {
                    Text("Xác nhận", color = Color(0xFF137333), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResolveDialog = false }) { Text("Hủy") }
            }
        )
    }

    if (showCloseDialog) {
        AlertDialog(
            onDismissRequest = { showCloseDialog = false },
            icon = {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(32.dp)
                )
            },
            title = { Text("Tạm đóng tin?", fontWeight = FontWeight.Bold) },
            text = { Text("Bài đăng sẽ ẩn khỏi Trang chủ và Tìm kiếm. Bạn có thể mở lại bất cứ lúc nào.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCloseDialog = false
                        mutate("CLOSED")
                    }
                ) {
                    Text("Tạm đóng", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCloseDialog = false }) { Text("Hủy") }
            }
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Xóa bài viết?", fontWeight = FontWeight.Bold) },
            text = { Text("Hành động này không thể hoàn tác. Bạn có chắc chắn muốn xóa bài viết này không?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        mutate("DELETED")
                    }
                ) {
                    Text("Xóa bài", color = colors.error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) { Text("Hủy") }
            }
        )
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            TypeBadge(post)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                LineIcon(HomeIcon.CLOCK, colors.onSurfaceVariant, Modifier.size(16.dp))
                Text(postedTime(post.createdAt), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        Text(post.title, style = MaterialTheme.typography.headlineMedium, color = colors.onSurface,
            modifier = Modifier.testTag("detail-title").semantics { heading() })
        Text("Mã tin: ${post.id}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        val status = when (post.status.uppercase(Locale.ROOT)) {
            "OPEN" -> null
            "RESOLVED" -> "Đã tìm được hoặc trả lại đồ"
            "CLOSED" -> "Tin đã đóng"
            else -> "Trạng thái: ${post.status}"
        }
        if (status != null) Text(status, color = colors.primary, style = MaterialTheme.typography.labelLarge)

        if (isOwner) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                if (!isResolvedOrClosed) {
                    Button(
                        onClick = { showResolveDialog = true },
                        enabled = !mutating && !post.isHidden,
                        shape = HomeTokens.ImageShape,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF137333)),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    ) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(resolveActionLabel, fontWeight = FontWeight.Bold)
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            mutate("OPEN")
                        },
                        enabled = !mutating && !post.isHidden,
                        shape = HomeTokens.ImageShape,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    ) {
                        Text("Mở lại bài đăng", fontWeight = FontWeight.Bold)
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onEditPost != null && !post.isHidden) {
                        OutlinedButton(
                            onClick = { onEditPost(post) },
                            shape = HomeTokens.ImageShape,
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                        ) {
                            Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Chỉnh sửa", fontWeight = FontWeight.Bold)
                        }
                    }

                    if (!isResolvedOrClosed) {
                        OutlinedButton(
                            onClick = { showCloseDialog = true },
                            enabled = !mutating && !post.isHidden,
                            shape = HomeTokens.ImageShape,
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                        ) {
                            Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Tạm đóng", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                TextButton(
                    onClick = { showDeleteDialog = true },
                    enabled = !mutating,
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Xóa bài viết", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun DetailFacts(detail: PostDetail) {
    val post = detail.post
    DetailSection("Thông tin món đồ") {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            DetailField(HomeIcon.BOX, "Danh mục", detail.category.ifBlank { "Chưa cập nhật danh mục" })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            DetailField(HomeIcon.PIN, "Khu vực", post.location)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            DetailField(HomeIcon.CALENDAR, if (post.isLost) "Thời gian mất" else "Thời gian nhặt",
                post.occurredAt.ifBlank { "Người đăng chưa ghi thời gian" })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            DetailField(HomeIcon.CLOCK, "Đăng lúc", SimpleDateFormat("dd/MM/yyyy · HH:mm", Locale.forLanguageTag("vi-VN"))
                .format(Date(post.createdAt)))
        }
    }
}

@Composable
internal fun DetailSection(title: String, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, color = colors.onSurface, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Surface(color = colors.surface, shape = HomeTokens.CardShape, border = BorderStroke(1.dp, colors.outlineVariant)) {
            Box(Modifier.fillMaxWidth().padding(20.dp)) { content() }
        }
    }
}

@Composable
private fun DetailField(icon: HomeIcon, label: String, value: String) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top,
        modifier = Modifier.semantics(mergeDescendants = true) {}) {
        LineIcon(icon, colors.primary, Modifier.padding(top = 2.dp).size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            Text(value, color = colors.onSurface, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun DetailFailure(state: PostDetailState, onBack: () -> Unit, onRetry: () -> Unit) {
    val icon = when (state.status) {
        DetailStatus.NOT_FOUND, DetailStatus.INVALID_ID -> HomeIcon.SEARCH
        DetailStatus.ACCESS_DENIED -> HomeIcon.LOCK
        else -> HomeIcon.REFRESH
    }
    val (title, message) = when (state.status) {
        DetailStatus.NOT_FOUND -> {
            val customMsg = state.unavailableMessage?.takeIf { it.isNotBlank() }
            if (customMsg != null) {
                "Bài đăng không còn khả dụng" to customMsg
            } else {
                "Bài đăng không còn khả dụng" to "Bài đăng đã bị xóa hoặc không còn tồn tại. Bạn có thể quay lại để xem tin khác."
            }
        }
        DetailStatus.ACCESS_DENIED -> "Bài đăng không còn khả dụng" to "Bài đăng đã bị ẩn hoặc bạn không còn quyền xem. Hãy quay lại để xem tin khác."
        DetailStatus.NETWORK_ERROR -> "Chưa kết nối được" to "Không tải được bài đăng. Kiểm tra kết nối mạng rồi thử lại."
        DetailStatus.INVALID_ID -> "Mã bài đăng không hợp lệ" to "Hãy quay lại trang chủ và chọn bài đăng khác."
        DetailStatus.INVALID_DATA -> "Chưa đọc được nội dung" to "Bài đăng thiếu thông tin cần thiết. Bạn có thể thử tải lại sau."
        else -> "Chưa tải được bài đăng" to "Có lỗi khi đọc nội dung. Vui lòng thử lại."
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        LazyColumn(Modifier.widthIn(max = 480.dp).fillMaxWidth().testTag("detail-error"), contentPadding = PaddingValues(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { LineIcon(icon,
                MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(40.dp)) }
            item { Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center, modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite }) }
            item { Text(message, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.testTag("detail-error-message")) }
            if (state.canRetry) item { Button(onClick = onRetry, shape = HomeTokens.ImageShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = HomeTokens.Target)) { Text("Thử lại") } }
            item { TextButton(onClick = onBack, modifier = Modifier.heightIn(min = HomeTokens.Target)) { Text("Về trang chủ") } }
        }
    }
}
