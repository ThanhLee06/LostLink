package com.example.lostlink.ui.myposts

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.PostAdd
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.lostlink.ui.home.HomeIcon
import com.example.lostlink.ui.home.HomePost
import com.example.lostlink.ui.home.LineIcon
import com.example.lostlink.ui.home.postedTime
import androidx.compose.material.icons.rounded.CheckCircle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyPostsScreen(
    currentUserId: String?,
    onBack: () -> Unit,
    onPostClick: (String) -> Unit,
    onCreatePostClick: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: MyPostsViewModel = viewModel(factory = MyPostsViewModel.factory(LocalContext.current)),
    onEditPostClick: ((HomePost) -> Unit)? = null,
    onPostChanged: ((postId: String, action: String) -> Unit)? = null
) {
    val observedState by viewModel.state.collectAsState()
    val state = if (viewModel.isBoundTo(currentUserId)) observedState else MyPostsState()
    val context = LocalContext.current
    var postToDelete by remember {
        mutableStateOf<HomePost?>(null)
    }
    var postToResolve by remember {
        mutableStateOf<HomePost?>(null)
    }
    var postToClose by remember {
        mutableStateOf<HomePost?>(null)
    }

    DisposableEffect(currentUserId) {
        viewModel.bindUser(currentUserId)
        onDispose { viewModel.bindUser(null) }
    }

    LaunchedEffect(state.userMessage) {
        state.userMessage?.let { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            viewModel.clearUserMessage()
        }
    }


    BackHandler(onBack = onBack)


    if (postToClose != null) {
        val post = postToClose!!

        AlertDialog(
            onDismissRequest = {
                postToClose = null
            },
            icon = {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(32.dp)
                )
            },
            title = {
                Text(
                    "Tạm đóng tin?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    "Bạn có chắc chắn muốn tạm đóng bài đăng " +
                            "\"${post.title}\" không?\n\n" +
                            "Bài đăng sẽ ẩn khỏi Trang chủ nhưng " +
                            "vẫn còn trong Tin của tôi. " +
                            "Bạn có thể mở lại bất cứ lúc nào."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.markStatus(post, "CLOSED") {
                            onPostChanged?.invoke(post.id, "CLOSED")
                        }
                        postToClose = null
                    },
                    enabled = !state.actionLoading
                ) {
                    Text(
                        "Tạm đóng tin",
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        postToClose = null
                    }
                ) {
                    Text("Hủy")
                }
            }
        )
    }


    if (postToResolve != null) {
        val post = postToResolve!!

        val actionName = if (post.isLost) {
            "Đã tìm thấy đồ"
        } else {
            "Đã trao trả cho người mất"
        }

        AlertDialog(
            onDismissRequest = {
                postToResolve = null
            },

            icon = {
                Icon(
                    Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = Color(0xFF137333),
                    modifier = Modifier.size(32.dp)
                )
            },

            title = {
                Text(
                    "Xác nhận hoàn thành",
                    fontWeight = FontWeight.Bold
                )
            },

            text = {
                Text(
                    "Bạn có chắc chắn muốn xác nhận " +
                            "\"$actionName\" cho bài đăng " +
                            "\"${post.title}\" không?\n\n" +
                            "Bài đăng sẽ được chuyển sang mục Đã giải quyết."
                )
            },

            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.markStatus(
                            post,
                            "RESOLVED"
                        ) {
                            onPostChanged?.invoke(post.id, "RESOLVED")
                        }
                        postToResolve = null
                    },
                    enabled = !state.actionLoading
                ) {
                    Text(
                        "Xác nhận",
                        color = Color(0xFF137333),
                        fontWeight = FontWeight.Bold
                    )
                }
            },

            dismissButton = {
                TextButton(
                    onClick = {
                        postToResolve = null
                    }
                ) {
                    Text("Hủy")
                }
            }
        )
    }

    if (postToDelete != null) {
        AlertDialog(
            onDismissRequest = {
                postToDelete = null
            },

            icon = {
                Icon(
                    Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(32.dp)
                )
            },

            title = {
                Text(
                    "Xoá bài đăng này?",
                    fontWeight = FontWeight.Bold
                )
            },

            text = {
                Text(
                    "Bài đăng \"${postToDelete?.title}\" " +
                            "sẽ bị xoá vĩnh viễn khỏi LostLink " +
                            "và không thể hoàn tác."
                )
            },

            confirmButton = {
                TextButton(
                    onClick = {
                        val p = postToDelete
                        postToDelete = null

                        p?.let {
                            viewModel.deletePost(it.id) {
                                onPostChanged?.invoke(it.id, "DELETED")
                            }
                        }
                    }
                ) {
                    Text(
                        "Xoá bài",
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold
                    )
                }
            },

            dismissButton = {
                TextButton(
                    onClick = {
                        postToDelete = null
                    }
                ) {
                    Text("Hủy")
                }
            }
        )
    }


    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Tin của tôi",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Theo dõi và quản lý các bài đăng của bạn",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Quay lại"
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onCreatePostClick) {
                        Icon(
                            Icons.Rounded.Add,
                            contentDescription = "Tạo tin mới",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            PrimaryTabRow(
                selectedTabIndex = state.selectedTab.ordinal,
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.primary,
                indicator = {
                    TabRowDefaults.PrimaryIndicator(
                        modifier = Modifier.tabIndicatorOffset(state.selectedTab.ordinal),
                        width = 48.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            ) {
                MyPostsTab.entries.forEach { tab ->
                    val isSelected = state.selectedTab == tab
                    val count = when (tab) {
                        MyPostsTab.OPEN -> state.openPosts.size
                        MyPostsTab.RESOLVED -> state.resolvedPosts.size
                    }

                    Tab(
                        selected = isSelected,
                        onClick = { viewModel.selectTab(tab) },
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = if (tab == MyPostsTab.OPEN) "Đang tìm" else "Đã giải quyết",
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 14.sp
                                )
                                Spacer(Modifier.width(6.dp))
                                Surface(
                                    shape = CircleShape,
                                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerHighest
                                ) {
                                    Text(
                                        text = "$count",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    )
                }
            }

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                thickness = 1.dp
            )

            // Nội dung danh sách
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f)
            ) {
                when {
                    state.loading && state.posts.isEmpty() -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(36.dp))
                                Text(
                                    "Đang tải bài viết của bạn...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    state.error != null && state.posts.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.SearchOff,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(48.dp)
                                )
                                Text(
                                    state.error.orEmpty(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                OutlinedButton(onClick = { viewModel.retry() }) {
                                    Text("Thử lại")
                                }
                            }
                        }
                    }

                    state.currentList.isEmpty() -> {
                        EmptyMyPostsView(
                            tab = state.selectedTab,
                            hasAnyPosts = state.posts.isNotEmpty(),
                            onCreatePostClick = onCreatePostClick
                        )
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(
                                items = state.currentList,
                                key = { it.id }
                            ) { post ->
                                MyPostCard(
                                    post = post,
                                    modifier = Modifier.animateItem(),
                                    moderationReason = state.moderationReasons[post.id],
                                    onClick = { onPostClick(post.id) },
                                    onEditClick = { if (!post.isHidden) onEditPostClick?.invoke(post) },

                                    onToggleStatus = {
                                        if (!state.actionLoading && !post.isHidden) {
                                            val isResolved =
                                                post.status.equals("RESOLVED", ignoreCase = true) ||
                                                        post.status.equals("CLOSED", ignoreCase = true)

                                            if (isResolved) {
                                                viewModel.markStatus(post, "OPEN") {
                                                    onPostChanged?.invoke(post.id, "OPEN")
                                                }
                                            } else {
                                                postToResolve = post
                                            }
                                        }
                                    },
                                    onCloseClick = {
                                        if (!post.isHidden) postToClose = post
                                    },
                                    onDeleteClick = {
                                        postToDelete = post
                                    }

                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MyPostCard(
    post: HomePost,
    onClick: () -> Unit,
    onEditClick: () -> Unit,
    onToggleStatus: () -> Unit,
    onCloseClick: () -> Unit,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier,
    moderationReason: String? = null,
) {
    val isResolved = post.status.equals("RESOLVED", ignoreCase = true) ||
            post.status.equals("CLOSED", ignoreCase = true)
    val isHidden = post.isHidden

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Ảnh thu nhỏ
                val imageUrl = post.images.firstOrNull()
                Box(
                    modifier = Modifier
                        .size(88.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center
                ) {
                    if (!imageUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = ImageRequest.Builder(LocalContext.current)
                                .data(imageUrl)
                                .crossfade(true)
                                .build(),
                            contentDescription = "Ảnh bài đăng",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                Icons.Outlined.Image,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Không ảnh",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                }

                // Thông tin chính: Loại tin, Tiêu đề, Thời gian đăng, Khu vực
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (post.isLost) Color(0xFFFFEBE8) else Color(0xFFE6F4EA)
                        ) {
                            Text(
                                text = if (post.isLost) "Mất đồ" else "Nhặt được",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (post.isLost) Color(0xFFD9381E) else Color(0xFF137333),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }

                        // Nhãn trạng thái (ưu tiên cảnh báo Đã bị ẩn khi Admin ẩn bài từ báo cáo)
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = when {
                                isHidden -> Color(0xFFFCE8E6)
                                isResolved -> MaterialTheme.colorScheme.surfaceVariant
                                else -> Color(0xFFE8F0FE)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                isHidden -> Color(0xFFC5221F)
                                                isResolved -> Color(0xFF5F6368)
                                                else -> Color(0xFF1A73E8)
                                            }
                                        )
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = when {
                                        isHidden -> "Đang bị ẩn"
                                        isResolved -> "Đã giải quyết"
                                        else -> "Đang mở"
                                    },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = when {
                                        isHidden -> Color(0xFFC5221F)
                                        isResolved -> Color(0xFF5F6368)
                                        else -> Color(0xFF1A73E8)
                                    }
                                )
                            }
                        }
                    }

                    Text(
                        text = post.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (post.location.isNotBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.Outlined.Place,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = post.location,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        LineIcon(
                            HomeIcon.CLOCK,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Đăng ${postedTime(post.createdAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                thickness = 1.dp
            )
            Spacer(Modifier.height(8.dp))

            if (isHidden) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp).padding(top = 2.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Tin đã bị ẩn bởi Quản trị viên",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                text = "Lý do: ${moderationReason?.takeIf { it.isNotBlank() } ?: "Người quản trị đã ẩn bài đăng này từ báo cáo vi phạm. Bạn không thể tự khôi phục hiển thị."}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }

            if (!isResolved && !isHidden) {
                TextButton(
                    onClick = onCloseClick,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )

                    Spacer(Modifier.width(8.dp))

                    Text(
                        text = "Tạm đóng tin",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!isHidden) {
                    TextButton(
                        onClick = onToggleStatus,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            if (isResolved) Icons.Outlined.Replay else Icons.Outlined.TaskAlt,
                            contentDescription = null,
                            tint = if (isResolved) MaterialTheme.colorScheme.primary else Color(0xFF137333),
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))

                        Text(
                            text = when {
                                isResolved -> "Mở lại bài đăng"
                                post.isLost -> "Đã tìm thấy đồ"
                                else -> "Đã trao trả cho người mất"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isResolved) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                Color(0xFF137333)
                            }
                        )
                    }
                } else {
                    Text(
                        text = "Không thể tự khôi phục hiển thị",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!isHidden) {
                        IconButton(
                            onClick = onEditClick,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(
                                Icons.Outlined.Edit,
                                contentDescription = "Chỉnh sửa bài đăng",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    IconButton(
                        onClick = onDeleteClick,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = "Xoá bài đăng",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyMyPostsView(
    tab: MyPostsTab,
    hasAnyPosts: Boolean,
    onCreatePostClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Icon minh hoạ
            Box(
                modifier = Modifier
                    .size(90.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (tab == MyPostsTab.OPEN) Icons.Outlined.SearchOff else Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(44.dp)
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (tab == MyPostsTab.OPEN) {
                        if (!hasAnyPosts) "Bạn chưa có bài đăng nào"
                        else "Chưa có tin nào đang tìm kiếm"
                    } else {
                        "Chưa có tin nào đã giải quyết"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = if (tab == MyPostsTab.OPEN) {
                        "Đăng tin ngay để bạn bè và cộng đồng sinh viên trường cùng hỗ trợ tìm lại hoặc trao trả đồ nhé."
                    } else {
                        "Khi tìm lại được đồ hoặc đã trao trả người mất, hãy đánh dấu \"Đã giải quyết\" để chuyển bài viết vào đây."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }

            Spacer(Modifier.height(4.dp))

            Button(
                onClick = onCreatePostClick,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                ),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Icon(
                    Icons.Outlined.PostAdd,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Tạo tin mới",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
        }
    }
}

