
package com.example.lostlink.ui.detail

import androidx.activity.compose.BackHandler
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.*
import com.example.lostlink.ui.home.HomePost
import kotlinx.coroutines.launch

@Composable
fun PostDetailRoute(
    model: PostDetailViewModel,
    postId: String,
    onBack: () -> Unit,
    onEditPost: ((HomePost) -> Unit)? = null,
    currentUserId: String? = null,
    onPostChanged: ((postId: String, action: String) -> Unit)? = null
) {
    BackHandler(onBack = onBack)

    LaunchedEffect(postId) {
        model.open(postId)
    }

    DisposableEffect(postId) {
        onDispose {
            model.clearSelection()
        }
    }

    val visible = model.state.takeIf {
        it.id == postId
    } ?: PostDetailState(postId, DetailStatus.LOADING)

    val activeUid = currentUserId ?: model.currentUserId
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    fun attemptToggleSave() {
        model.toggleSave { msg ->
            coroutineScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val result = snackbarHostState.showSnackbar(
                    message = msg,
                    actionLabel = "Thử lại",
                    duration = SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    attemptToggleSave()
                }
            }
        }
    }

    PostDetailScreen(
        state = visible,
        onBack = onBack,
        onRetry = model::retry,
        onEditPost = onEditPost,
        currentUserId = activeUid,
        onPostChanged = onPostChanged,
        onToggleSave = ::attemptToggleSave,
        snackbarHostState = snackbarHostState,
    )
}

