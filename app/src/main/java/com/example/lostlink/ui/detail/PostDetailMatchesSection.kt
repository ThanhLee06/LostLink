package com.example.lostlink.ui.detail

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.lostlink.data.BackendApiClient
import com.example.lostlink.data.MatchSuggestion
import com.example.lostlink.data.PostRepository
import com.example.lostlink.ui.home.HomeIcon
import com.example.lostlink.ui.home.HomePost
import com.example.lostlink.ui.home.HomeTokens
import com.example.lostlink.ui.home.LineIcon
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun PostDetailMatchesSection(
    post: HomePost,
    currentUserId: String,
    onOpenCounterpartPost: ((String) -> Unit)?,
    onPostChanged: ((postId: String, action: String) -> Unit)?,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val apiClient = remember { BackendApiClient() }
    val postRepo = remember(context) { PostRepository(context.applicationContext) }

    var loading by remember(post.id) { mutableStateOf(true) }
    var error by remember(post.id) { mutableStateOf<String?>(null) }
    var items by remember(post.id) { mutableStateOf<List<MatchSuggestion>>(emptyList()) }
    var busyId by remember(post.id) { mutableStateOf<String?>(null) }
    var resolving by remember(post.id) { mutableStateOf(false) }

    fun loadMatches(refresh: Boolean = false) {
        scope.launch {
            loading = true; error = null
            apiClient.getPostMatches(post.id, refresh = refresh).fold(
                onSuccess = { items = it; loading = false },
                onFailure = { error = it.message ?: "Không tải được gợi ý ghép cặp."; loading = false },
            )
        }
    }

    fun sendFeedback(match: MatchSuggestion, action: String) {
        scope.launch {
            busyId = match.matchId
            apiClient.submitMatchFeedback(match.matchId, post.id, action).fold(
                onSuccess = { res ->
                    items = if (action == "DISMISS") {
                        items.filterNot { it.matchId == match.matchId }
                    } else {
                        items.map {
                            if (it.matchId == match.matchId) it.copy(
                                status = res.status, myResponse = res.myResponse,
                                counterpart = it.counterpart.copy(
                                    allowContact = res.allowContact,
                                    contactEmail = res.contactEmail ?: it.counterpart.contactEmail,
                                ),
                            ) else it
                        }
                    }
                    Toast.makeText(context, if (action == "DISMISS") "Đã bỏ qua gợi ý." else "Đã xác nhận quan tâm cặp này.", Toast.LENGTH_SHORT).show()
                },
                onFailure = { err ->
                    Toast.makeText(context, err.message ?: "Thao tác thất bại.", Toast.LENGTH_LONG).show()
                    if (action == "CONFIRM") loadMatches(refresh = false)
                },
            )
            busyId = null
        }
    }

    LaunchedEffect(post.id, post.status) { loadMatches() }

    DetailSection("Gợi ý ghép cặp phù hợp") {
        Column(Modifier.fillMaxWidth().testTag("detail-matches-section"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = when {
                        loading -> "Đang tìm bài đăng ngược chiều phù hợp…"
                        items.isEmpty() -> "Chưa có gợi ý phù hợp cho tin này."
                        else -> "Tìm thấy ${items.size} gợi ý phù hợp nhất"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { loadMatches(refresh = true) }, enabled = !loading && busyId == null) { Text("Quét lại") }
            }
            if (loading && items.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("Đang đối chiếu bài đăng…", style = MaterialTheme.typography.bodySmall)
                }
            } else if (!error.isNullOrBlank() && items.isEmpty()) {
                Text(error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = colors.error)
            } else {
                items.forEach { match ->
                    MatchSuggestionCard(
                        match = match,
                        ownPost = post,
                        busy = busyId == match.matchId || resolving,
                        onOpenPost = {
                            if (match.counterpartActive) onOpenCounterpartPost?.invoke(match.counterpart.postId)
                            else Toast.makeText(context, match.counterpartUnavailableReason ?: "Bài đăng đối ứng không còn khả dụng.", Toast.LENGTH_SHORT).show()
                        },
                        onConfirm = { sendFeedback(match, "CONFIRM") },
                        onDismiss = { sendFeedback(match, "DISMISS") },
                        onResolvePost = {
                            scope.launch {
                                resolving = true
                                runCatching { postRepo.updatePostStatus(currentUserId, post.id, "RESOLVED") }.onSuccess {
                                    Toast.makeText(context, "Đã cập nhật bài đăng hoàn tất.", Toast.LENGTH_SHORT).show()
                                    onPostChanged?.invoke(post.id, "RESOLVED")
                                }.onFailure {
                                    Toast.makeText(context, it.localizedMessage ?: "Không thể cập nhật trạng thái.", Toast.LENGTH_SHORT).show()
                                }
                                resolving = false
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MatchSuggestionCard(
    match: MatchSuggestion,
    ownPost: HomePost,
    busy: Boolean,
    onOpenPost: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onResolvePost: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val cp = match.counterpart
    val percent = (match.score * 100.0).roundToInt().coerceIn(0, 100)
    val confirmed = match.myResponse == "CONFIRMED"

    Surface(
        shape = HomeTokens.ImageShape,
        color = if (confirmed) colors.primaryContainer.copy(alpha = 0.25f) else colors.surfaceContainerLow,
        border = BorderStroke(1.dp, if (confirmed) colors.primary else colors.outlineVariant),
        modifier = Modifier.fillMaxWidth().alpha(if (match.counterpartActive) 1f else 0.65f).clickable(enabled = !busy, onClick = onOpenPost),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!cp.imageUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context).data(cp.imageUrl).crossfade(true).build(),
                        contentDescription = cp.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)).background(colors.surfaceVariant),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(color = colors.primaryContainer, shape = RoundedCornerShape(6.dp)) {
                            Text("$percent% phù hợp", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                                color = colors.onPrimaryContainer, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                        }
                        Text(if (cp.type == "FOUND") "Nhặt được" else "Cần tìm", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    Text(cp.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (cp.location.isNotBlank()) {
                        Text(cp.location, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (!match.counterpartActive && !match.counterpartUnavailableReason.isNullOrBlank()) {
                Text(match.counterpartUnavailableReason, style = MaterialTheme.typography.bodySmall, color = colors.error)
            }
            if (confirmed) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (match.counterpartActive && cp.allowContact && !cp.contactEmail.isNullOrBlank()) {
                        Button(
                            onClick = {
                                val email = cp.contactEmail
                                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Email", email))
                                runCatching {
                                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$email")).apply {
                                        putExtra(Intent.EXTRA_SUBJECT, "LostLink - Đối chiếu bài đăng: ${cp.title}")
                                    }, "Liên hệ người đăng"))
                                }.onFailure { Toast.makeText(context, "Đã sao chép email: $email", Toast.LENGTH_SHORT).show() }
                            },
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) {
                            LineIcon(HomeIcon.EMAIL, colors.onPrimary, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Liên hệ")
                        }
                    }
                    if (ownPost.status == "OPEN") {
                        OutlinedButton(onClick = onResolvePost, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text(if (ownPost.type == "FOUND") "Đã trao trả" else "Đã tìm thấy")
                        }
                    }
                }
            } else if (match.counterpartActive && match.status != "STALE" && ownPost.status == "OPEN") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onConfirm, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Xác nhận khớp") }
                    OutlinedButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.weight(1f)) { Text("Bỏ qua") }
                }
            }
        }
    }
}
