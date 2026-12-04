
package com.example.lostlink.ui.home

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.lostlink.notification.NotificationPermissionEffect
import com.example.lostlink.ui.myposts.MyPostsScreen
import com.example.lostlink.ui.notifications.NotificationsScreen
import com.example.lostlink.ui.notifications.NotificationsViewModel
import com.example.lostlink.ui.profile.ProfileScreen
import com.example.lostlink.ui.profile.ProfileViewModel
import com.example.lostlink.ui.saved.SavedPostsScreen
import kotlinx.coroutines.launch

@Composable
fun HomeRoute(
    model: HomeViewModel,
    onSignOut: (() -> Unit)? = null,
    onPost: ((String) -> Unit)? = null,
    onCreatePost: ((Boolean) -> Unit)? = null,
    onEditPost: ((HomePost) -> Unit)? = null,
    detailContent: (@Composable () -> Unit)? = null,
    onReturnHome: () -> Unit = {},
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var showMyPosts by rememberSaveable { mutableStateOf(false) }
    var showSavedPosts by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var searchRequest by rememberSaveable { mutableIntStateOf(0) }
    var homeRequest by rememberSaveable { mutableIntStateOf(0) }
    var resetSearchRequest by rememberSaveable { mutableIntStateOf(0) }

    val savedScreens = rememberSaveableStateHolder()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val notificationsModel: NotificationsViewModel = viewModel()
    val notificationsState by notificationsModel.state.collectAsState()
    val activeVerifiedUid = model.accounts.currentUserId.takeIf {
        model.state.allowed && model.accounts.isUserLoggedInAndVerified
    }
    LaunchedEffect(activeVerifiedUid) {
        notificationsModel.bindUser(activeVerifiedUid)
    }

    NotificationPermissionEffect(
        currentUserId = model.accounts.currentUserId,
        isUserVerifiedAndAllowed = model.state.allowed && model.accounts.isUserLoggedInAndVerified,
    )

    fun showSaveRetrySnackbar(message: String, onRetry: () -> Unit) {
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = "Thử lại",
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                onRetry()
            }
        }
    }

    fun createPost(lost: Boolean) {
        if (
            model.state.allowed &&
            model.accounts.isUserLoggedInAndVerified
        ) {
            onCreatePost?.invoke(lost)
        }
    }

    BackHandler(
        enabled = detailContent == null &&
                (showMyPosts || showSavedPosts || selected == 3 || selected == 4)
    ) {
        when {
            showMyPosts -> {
                showMyPosts = false
                model.refreshAfterPostModified()
            }
            showSavedPosts -> {
                showSavedPosts = false
            }
            else -> {
                selected = 0
                homeRequest++
            }
        }
    }

    DisposableEffect(lifecycleOwner, activity, model) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && activity != null) {
                val accountId = model.accounts.currentUserId.takeIf {
                    model.accounts.isUserLoggedInAndVerified
                }

                if (HomePostCreation.consume(activity.intent, accountId)) {
                    selected = 0
                    showMyPosts = false
                    showSavedPosts = false
                    homeRequest++
                    resetSearchRequest++
                    model.refreshAfterPostCreated()
                }
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun select(index: Int) {
        when (index) {
            0 -> {
                onReturnHome()
                showMyPosts = false
                showSavedPosts = false
                selected = 0
                homeRequest++
            }

            1 -> {
                onReturnHome()
                showMyPosts = false
                showSavedPosts = false
                selected = 1
                searchRequest++
            }

            2 -> {
                if (onCreatePost != null) {
                    createPost(true)
                } else {
                    Toast.makeText(
                        context,
                        "Chức năng đăng tin sẽ được bổ sung sau.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            3 -> {
                onReturnHome()
                showMyPosts = false
                showSavedPosts = false
                selected = 3
            }

            4 -> {
                onReturnHome()
                showMyPosts = false
                showSavedPosts = false
                selected = 4
            }
        }
    }

    val isAccountTab = selected == 4 || showMyPosts || showSavedPosts

    HomeTheme {
        HomeSystemBars()

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                HomeNavigation(
                    selected = selected,
                    accountOpen = isAccountTab,
                    signedIn = model.state.allowed,
                    accountAvailable = onSignOut != null,
                    unreadNotifications = notificationsState.unreadCount,
                    onSelect = ::select
                )
            }
        ) { padding ->

            Box(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding()
            ) {
                val activePane = when {
                    detailContent != null -> "detail"
                    showMyPosts -> "myposts"
                    showSavedPosts -> "saved"
                    selected == 3 -> "notifications"
                    selected == 4 && onSignOut != null -> "profile"
                    else -> "home"
                }
                AnimatedContent(
                    targetState = activePane,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "homePaneTransition",
                ) { pane ->
                when (pane) {
                    "detail" -> {
                        detailContent?.invoke()
                    }

                    "myposts" -> {
                        MyPostsScreen(
                            currentUserId = model.accounts.currentUserId,
                            onBack = {
                                showMyPosts = false
                                model.refreshAfterPostModified()
                            },
                            onPostClick = { onPost?.invoke(it) },
                            onCreatePostClick = { createPost(true) },
                            onEditPostClick = { post -> onEditPost?.invoke(post) },
                            onPostChanged = { postId, action ->
                                if (action == "DELETED") {
                                    model.removePost(postId)
                                } else {
                                    model.updatePostStatus(postId, action)
                                }
                                model.refreshAfterPostModified()
                            }
                        )
                    }

                    "saved" -> {
                        SavedPostsScreen(
                            currentUserId = model.accounts.currentUserId,
                            onBack = { showSavedPosts = false },
                            onPostClick = { onPost?.invoke(it) },
                        )
                    }

                    "notifications" -> {
                        NotificationsScreen(
                            state = notificationsState,
                            onOpenNotification = { item ->
                                notificationsModel.markAsRead(item)
                                onPost?.invoke(item.postId)
                            },
                            onMarkAllRead = notificationsModel::markAllAsRead,
                            onDelete = notificationsModel::deleteNotification,
                        )
                    }

                    "profile" -> {
                        savedScreens.SaveableStateProvider("profile") {
                            val profileViewModel =
                                viewModel<ProfileViewModel>(factory = ProfileViewModel.factory(context))

                            Column(Modifier.fillMaxSize()) {
                                Row(
                                    modifier = Modifier.padding(
                                        horizontal = 12.dp,
                                        vertical = 4.dp
                                    ),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TextButton(onClick = { showSavedPosts = true }) {
                                        Text("Tin đã lưu")
                                    }
                                }

                                Box(Modifier.weight(1f)) {
                                    ProfileScreen(
                                        viewModel = profileViewModel,
                                        onPost = { onPost?.invoke(it) },
                                        onSignOut = { onSignOut?.invoke() },
                                        onEditPost = onEditPost,
                                        onPostChanged = { postId, action ->
                                            if (action == "DELETED") {
                                                model.removePost(postId)
                                            } else {
                                                model.updatePostStatus(postId, action)
                                            }
                                            model.refreshAfterPostModified()
                                        }
                                    )
                                }
                            }
                        }
                    }

                    else -> {
                        savedScreens.SaveableStateProvider("home") {
                            HomeScreen(
                                state = model.state,
                                onPost = { onPost?.invoke(it) },
                                onRefresh = {
                                    if (!model.state.loading) {
                                        model.load()
                                    }
                                },
                                onMore = {
                                    if (!model.state.loading) {
                                        model.load(true)
                                    }
                                },
                                onSignIn = {
                                    onSignOut?.invoke()
                                },
                                onReport = ::createPost,
                                canOpenPosts = onPost != null,
                                reportAvailable = onCreatePost != null,
                                onAccount = if (onSignOut != null) {
                                    { select(4) }
                                } else null,
                                searchRequest = searchRequest,
                                homeRequest = homeRequest,
                                resetSearchRequest = resetSearchRequest,
                                onSearchActive = { active ->
                                    if (active) selected = 1
                                },
                                onSearchCriteriaChanged = model::updateSearchCriteria,
                                onSearchRetry = model::retrySearch,
                                onSearchMore = model::loadMoreSearch,
                                onToggleSave = { post ->
                                    fun attemptSave() {
                                        model.toggleSavePost(post.id, post.title) { msg ->
                                            showSaveRetrySnackbar(msg, ::attemptSave)
                                        }
                                    }
                                    attemptSave()
                                },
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
internal fun HomeNavigation(
    selected: Int,
    accountOpen: Boolean,
    signedIn: Boolean,
    accountAvailable: Boolean,
    unreadNotifications: Int = 0,
    onSelect: (Int) -> Unit
) {
    val items = listOf(
        HomeIcon.HOME to "Trang chủ",
        HomeIcon.SEARCH to "Tìm tin",
        HomeIcon.ADD to "Đăng tin",
        HomeIcon.BELL to "Thông báo",
        HomeIcon.PERSON to "Tài khoản"
    )

    NavigationBar(
        containerColor = Color.Black,
        contentColor = Color.White,
        tonalElevation = 0.dp,
        windowInsets = WindowInsets.navigationBars
    ) {
        items.forEachIndexed { index, (icon, label) ->
            val isSelected = if (index == 4) {
                accountOpen
            } else {
                selected == index && !accountOpen
            }
            val iconScale by animateFloatAsState(
                targetValue = if (isSelected) 1.08f else 1f,
                label = "navIconScale",
            )
            NavigationBarItem(
                selected = isSelected,
                onClick = { onSelect(index) },
                enabled = when (index) {
                    1, 2, 3 -> signedIn
                    4 -> accountAvailable
                    else -> true
                },
                modifier = Modifier.semantics {
                    contentDescription = label
                },
                icon = {
                    val glyph: @Composable () -> Unit = {
                        LineIcon(
                            icon,
                            LocalContentColor.current,
                            Modifier.size(24.dp).scale(iconScale)
                        )
                    }
                    if (index == 3 && unreadNotifications > 0) {
                        BadgedBox(
                            badge = {
                                Badge {
                                    Text(
                                        text = if (unreadNotifications > 99) "99+" else unreadNotifications.toString()
                                    )
                                }
                            }
                        ) {
                            glyph()
                        }
                    } else {
                        glyph()
                    }
                },
                label = {
                    Text(
                        text = label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                },
                alwaysShowLabel = true,
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = Color.White,
                    selectedTextColor = Color.White,
                    indicatorColor = Color.White.copy(alpha = 0.16f),
                    unselectedIconColor = Color.White.copy(alpha = 0.55f),
                    unselectedTextColor = Color.White.copy(alpha = 0.55f),
                    disabledIconColor = Color.White.copy(alpha = 0.3f),
                    disabledTextColor = Color.White.copy(alpha = 0.3f),
                )
            )
        }
    }
}
