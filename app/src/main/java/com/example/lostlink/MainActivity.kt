package com.example.lostlink

import android.graphics.Color
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.example.lostlink.data.FcmTokenRepository
import com.example.lostlink.data.FirebaseAccountRepository
import com.example.lostlink.notification.DeepLinkDecision
import com.example.lostlink.notification.DeepLinkParse
import com.example.lostlink.notification.DeepLinkRequest
import com.example.lostlink.notification.LostLinkMessagingService
import com.example.lostlink.notification.NotificationDeepLink
import com.example.lostlink.notification.NotificationHelper
import com.example.lostlink.ui.auth.AuthScreen
import kotlinx.coroutines.launch
import com.example.lostlink.ui.home.HomeRoute
import com.example.lostlink.ui.home.HomeViewModel
import com.example.lostlink.ui.home.HomeTheme
import com.example.lostlink.ui.detail.PostDetailNavigation
import com.example.lostlink.ui.detail.PostDetailRoute
import com.example.lostlink.ui.detail.PostDetailViewModel
import com.example.lostlink.ui.home.HomePost
import com.example.lostlink.ui.post.EditPostScreen
import com.example.lostlink.ui.post.PostFormScreen
import com.example.lostlink.ui.post.PostFormViewModel
import com.google.firebase.auth.FirebaseAuth

class MainActivity : ComponentActivity() {
    private var pendingLink by mutableStateOf<DeepLinkRequest?>(null)
    private val deepLinkAccounts by lazy { FirebaseAccountRepository() }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        LostLinkMessagingService.checkMessagingAndFetchToken()
        if (savedInstanceState != null) {
            savedInstanceState.getString(STATE_PENDING_POST_ID)?.let { id ->
                pendingLink = DeepLinkRequest(id, savedInstanceState.getString(STATE_PENDING_TARGET_UID))
            }
        } else {
            handleNotificationIntent(intent)
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.BLACK),
        )
        val model = ViewModelProvider(this)[HomeViewModel::class.java]
        val detailModel = ViewModelProvider(this)[PostDetailViewModel::class.java]
        val postFormModel = ViewModelProvider(this, PostFormViewModel.factory(applicationContext))[PostFormViewModel::class.java]
        setContent {
            val accounts = remember { FirebaseAccountRepository() }
            val auth = remember { FirebaseAuth.getInstance() }
            fun activeAccount() = accounts.currentUserId.takeIf { accounts.isUserLoggedInAndVerified }
            var accountId by remember { mutableStateOf(activeAccount()) }
            var signingOut by remember { mutableStateOf(false) }
            DisposableEffect(auth) {
                fun updateAccount() {
                    val next = activeAccount()
                    if (next != accountId) {
                        NotificationHelper.cancelAllNotifications(applicationContext)
                    }
                    postFormModel.bindUser(next)
                    accountId = next
                }
                val accountListener = FirebaseAuth.AuthStateListener { updateAccount() }
                val tokenListener = FirebaseAuth.IdTokenListener { updateAccount() }
                auth.addAuthStateListener(accountListener)
                auth.addIdTokenListener(tokenListener)
                onDispose { auth.removeAuthStateListener(accountListener); auth.removeIdTokenListener(tokenListener) }
            }

            AnimatedContent(
                targetState = accountId != null,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "rootAuthTransition",
            ) { isSignedIn ->
            if (isSignedIn && accountId != null) key(accountId) {
                var selectedPostId by rememberSaveable { mutableStateOf<String?>(null) }
                var isCreatingPost by rememberSaveable { mutableStateOf(false) }
                var editingPost by remember { mutableStateOf<HomePost?>(null) }

                fun closeDetail() { selectedPostId = null; detailModel.clearSelection() }
                LaunchedEffect(pendingLink, accountId) {
                    val request = pendingLink ?: return@LaunchedEffect
                    when (val decision = NotificationDeepLink.decide(request, accountId)) {
                        is DeepLinkDecision.Open -> {
                            pendingLink = null
                            isCreatingPost = false
                            editingPost = null
                            selectedPostId = decision.postId
                        }
                        DeepLinkDecision.WrongAccount -> {
                            pendingLink = null
                            Toast.makeText(
                                applicationContext,
                                "Thông báo này không dành cho tài khoản hiện tại.",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        DeepLinkDecision.WaitForLogin -> Unit
                    }
                }

                val subRoute = when {
                    isCreatingPost -> "create"
                    editingPost != null -> "edit"
                    else -> "home"
                }
                AnimatedContent(
                    targetState = subRoute,
                    transitionSpec = {
                        if (targetState == "home") {
                            (fadeIn() + slideInHorizontally { -it / 6 }) togetherWith (fadeOut() + slideOutHorizontally { it / 6 })
                        } else {
                            (fadeIn() + slideInHorizontally { it / 6 }) togetherWith (fadeOut() + slideOutHorizontally { -it / 6 })
                        }
                    },
                    label = "rootSubRouteTransition",
                ) { route ->
                when (route) {
                    "create" -> HomeTheme {
                        PostFormScreen(
                            uid = accountId,
                            onLeave = { isCreatingPost = false },
                            vm = postFormModel,
                            modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
                            onPostCreated = { postId ->
                                isCreatingPost = false
                                selectedPostId = postId
                                model.refreshAfterPostCreated()
                            }
                        )
                    }
                    "edit" -> HomeTheme {
                        editingPost?.let { postToEdit ->
                            EditPostScreen(
                                post = postToEdit,
                                onBack = { editingPost = null },
                                onSaveSuccess = {
                                    editingPost = null
                                    model.refreshAfterPostModified()
                                    detailModel.retry()
                                },
                                modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding()
                            )
                        }
                    }
                    else -> HomeRoute(
                        model = model,
                        onPost = { selectedPostId = it },
                        onCreatePost = { lost ->
                            accountId?.let { uid ->
                                closeDetail()
                                postFormModel.openForUser(uid, lost)
                                isCreatingPost = true
                            }
                        },
                        onEditPost = { post ->
                            editingPost = post
                        },
                        detailContent = selectedPostId?.let { id ->
                            ({
                                PostDetailRoute(
                                    detailModel,
                                    id,
                                    ::closeDetail,
                                    currentUserId = accountId,
                                    onEditPost = { post ->
                                        editingPost = post
                                    },
                                    onPostChanged = { postId, action ->
                                        if (action == "DELETED") {
                                            model.removePost(postId)
                                            closeDetail()
                                        } else {
                                            model.updatePostStatus(postId, action)
                                            detailModel.retry()
                                        }
                                        model.refreshAfterPostModified()
                                    },
                                    onPostUnavailable = { unavailablePostId ->
                                        model.removePost(unavailablePostId)
                                        model.refreshAfterPostModified()
                                    },
                                    onOpenPost = { targetPostId ->
                                        selectedPostId = targetPostId
                                    }
                                )
                            })
                        },
                        onReturnHome = ::closeDetail,
                        onSignOut = {
                            if (!signingOut) {
                                signingOut = true
                                val uidToRevoke = accountId ?: accounts.currentUserId
                                closeDetail()
                                isCreatingPost = false
                                editingPost = null
                                pendingLink = null
                                intent.removeExtra(PostDetailNavigation.EXTRA_POST_ID)
                                intent.removeExtra(NotificationDeepLink.EXTRA_TARGET_UID)
                                lifecycleScope.launch {
                                    try {
                                        FcmTokenRepository.getInstance(applicationContext)
                                            .signOutWithTokenCleanup(
                                                expectedUid = uidToRevoke,
                                                onClearLocalNotifications = {
                                                    NotificationHelper.cancelAllNotifications(applicationContext)
                                                },
                                                onSignOutAuth = {
                                                    accounts.signOut()
                                                    accountId = null
                                                },
                                            )
                                    } finally {
                                        signingOut = false
                                    }
                                }
                            }
                        }
                    )
                }
                }
            } else {
                AuthScreen(
                    accounts = accounts,
                    onAuthSuccess = {
                        accountId = activeAccount()
                    }
                )
            }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingLink?.let {
            outState.putString(STATE_PENDING_POST_ID, it.postId)
            outState.putString(STATE_PENDING_TARGET_UID, it.targetUid)
        }
    }


    private fun handleNotificationIntent(source: Intent?) {
        if (source == null) return
        if (source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
            // Re-delivered historical Intent (recents): never re-navigate.
            source.removeExtra(PostDetailNavigation.EXTRA_POST_ID)
            source.removeExtra(NotificationDeepLink.EXTRA_TARGET_UID)
            return
        }
        val parsed = NotificationDeepLink.parse(
            source.getStringExtra(PostDetailNavigation.EXTRA_POST_ID),
            source.getStringExtra(NotificationDeepLink.EXTRA_TARGET_UID),
        )
        source.removeExtra(PostDetailNavigation.EXTRA_POST_ID)
        source.removeExtra(NotificationDeepLink.EXTRA_TARGET_UID)
        when (parsed) {
            DeepLinkParse.None -> Unit
            DeepLinkParse.Invalid -> Toast.makeText(
                applicationContext,
                "Bài đăng không còn khả dụng",
                Toast.LENGTH_LONG,
            ).show()
            is DeepLinkParse.Valid -> {
                // Latest tap wins when several notifications are opened in succession.
                pendingLink = parsed.request
                val signedIn = deepLinkAccounts.currentUserId.takeIf { deepLinkAccounts.isUserLoggedInAndVerified }
                if (signedIn == null) {
                    Toast.makeText(
                        applicationContext,
                        "Vui lòng đăng nhập để xem bài đăng từ thông báo.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private companion object {
        const val STATE_PENDING_POST_ID = "pending_deeplink_post_id"
        const val STATE_PENDING_TARGET_UID = "pending_deeplink_target_uid"
    }
}
