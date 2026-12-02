package com.example.lostlink.ui.detail

import com.example.lostlink.data.PostReportBackend
import com.example.lostlink.data.PostReportRepository
import com.example.lostlink.data.ReportReason
import com.example.lostlink.data.SavedPostEntry
import com.example.lostlink.data.SavedPostResolution
import com.example.lostlink.data.SavedPostsBackend
import com.example.lostlink.data.SavedPostsRepository
import com.example.lostlink.ui.home.HomePost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Detail screen behaviour that notification deep links depend on (hidden / deleted / errors). */
@OptIn(ExperimentalCoroutinesApi::class)
class PostDetailDeepLinkTest {

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private class NoopBackend : SavedPostsBackend {
        override fun observeSavedEntries(
            uid: String,
            onUpdate: (List<SavedPostEntry>) -> Unit,
            onError: (Throwable) -> Unit,
        ): () -> Unit = {}
        override fun observePost(postId: String, onResult: (SavedPostResolution) -> Unit): () -> Unit = {}
        override suspend fun checkPostAvailableForSave(postId: String): Result<HomePost> =
            Result.failure(IllegalStateException("unused"))
        override suspend fun savePost(uid: String, post: HomePost) = Result.success(Unit)
        override suspend fun unsavePost(uid: String, postId: String) = Result.success(Unit)
    }

    private class NoopReportBackend : PostReportBackend {
        override suspend fun hasUserReportedPost(uid: String, postId: String) = Result.success(false)
        override suspend fun checkPostReportable(uid: String, postId: String) = Result.success(Unit)
        override suspend fun createReport(
            uid: String,
            postId: String,
            reason: ReportReason,
            description: String?,
        ) = Result.success(Unit)
    }

    private class FakeSource(var uid: String?) : PostDetailSource {
        override val activeUserId: String? get() = uid
        private var accountCallback: ((String?) -> Unit)? = null
        val pendingReads = mutableListOf<Pair<String, (Result<PostDetail?>) -> Unit>>()
        var autoResult: Result<PostDetail?>? = null

        override fun observeAccount(onChanged: (String?) -> Unit): () -> Unit {
            accountCallback = onChanged
            return {}
        }

        fun signIn(newUid: String?) { uid = newUid; accountCallback?.invoke(newUid) }

        override fun read(id: String, onComplete: (Result<PostDetail?>) -> Unit) {
            val auto = autoResult
            if (auto != null) onComplete(auto) else pendingReads += id to onComplete
        }
    }

    private fun post(id: String, authorId: String = "owner", hidden: Boolean = false) = PostDetail(
        post = HomePost(
            id = id, title = "Tai nghe", type = "LOST", location = "Thư viện", createdAt = 1L,
            authorId = authorId, moderationStatus = if (hidden) "HIDDEN" else "VISIBLE",
        ),
    )

    private fun newModel(source: FakeSource) = PostDetailViewModel(
        source,
        SavedPostsRepository(NoopBackend(), { source.uid }),
        PostReportRepository(NoopReportBackend(), { source.uid }),
    )

    private fun signedIn(uid: String = "viewer", result: Result<PostDetail?>? = null): Pair<FakeSource, PostDetailViewModel> {
        val source = FakeSource(null).apply { autoResult = result }
        val vm = newModel(source)
        source.signIn(uid)
        return source to vm
    }

    @Test
    fun visiblePost_opensReady() {
        val (_, vm) = signedIn(result = Result.success(post("p1")))
        vm.open("p1")
        assertEquals(DetailStatus.READY, vm.state.status)
        assertEquals("p1", vm.state.detail?.post?.id)
    }

    @Test
    fun hiddenPost_forNonOwner_isNeverShown() {
        val (_, vm) = signedIn("viewer", Result.success(post("p1", authorId = "owner", hidden = true)))
        vm.open("p1")
        assertEquals(DetailStatus.ACCESS_DENIED, vm.state.status)
        assertNull(vm.state.detail)
    }

    @Test
    fun hiddenPost_forOwner_stillOpensSoTheyCanReadModerationReason() {
        val (_, vm) = signedIn("owner", Result.success(post("p1", authorId = "owner", hidden = true)))
        vm.open("p1")
        assertEquals(DetailStatus.READY, vm.state.status)
    }

    @Test
    fun deletedPost_isNotFoundWithoutCrash() {
        val (_, vm) = signedIn(result = Result.success(null))
        vm.open("gone")
        assertEquals(DetailStatus.NOT_FOUND, vm.state.status)
        assertNull(vm.state.detail)
        assertFalse(vm.state.canRetry)
    }

    @Test
    fun permissionDenied_isAccessDeniedWithoutData() {
        val (_, vm) = signedIn(result = Result.failure(PostReadException(PostReadFailure.ACCESS_DENIED)))
        vm.open("p1")
        assertEquals(DetailStatus.ACCESS_DENIED, vm.state.status)
        assertNull(vm.state.detail)
    }

    @Test
    fun offlineAndFirestoreErrors_areRecoverableNotCrashes() {
        val (_, offline) = signedIn(result = Result.failure(PostReadException(PostReadFailure.NETWORK)))
        offline.open("p1")
        assertEquals(DetailStatus.NETWORK_ERROR, offline.state.status)
        assertTrue(offline.state.canRetry)

        val (_, other) = signedIn(result = Result.failure(IllegalStateException("boom")))
        other.open("p1")
        assertEquals(DetailStatus.ERROR, other.state.status)
        assertTrue(other.state.canRetry)
    }

    @Test
    fun malformedPostId_isRejectedBeforeAnyRead() {
        val (source, vm) = signedIn()
        vm.open("a/b")
        assertEquals(DetailStatus.INVALID_ID, vm.state.status)
        assertTrue(source.pendingReads.isEmpty())
    }

    @Test
    fun loggedOut_doesNotReadAndIsAccessDenied() {
        val source = FakeSource(null)
        val vm = newModel(source)
        source.signIn(null)
        vm.open("p1")
        assertEquals(DetailStatus.ACCESS_DENIED, vm.state.status)
        assertTrue(source.pendingReads.isEmpty())
    }

    @Test
    fun consecutiveNotifications_lateResultOfEarlierPostIsIgnored() {
        val (source, vm) = signedIn()
        vm.open("p1")
        vm.open("p2")
        assertEquals(2, source.pendingReads.size)
        // p2 answers first, then the stale p1 answer arrives.
        source.pendingReads[1].second(Result.success(post("p2")))
        source.pendingReads[0].second(Result.success(post("p1")))
        assertEquals("p2", vm.state.id)
        assertEquals("p2", vm.state.detail?.post?.id)
    }

    @Test
    fun accountSwitch_dropsResultFromPreviousAccount() {
        val (source, vm) = signedIn("uid-a")
        vm.open("p1")
        source.signIn("uid-b")
        source.pendingReads.first().second(Result.success(post("p1")))
        // The stale answer of uid-a is ignored; the post is re-requested for uid-b and still loading.
        assertEquals(2, source.pendingReads.size)
        assertEquals(DetailStatus.LOADING, vm.state.status)
        assertNull(vm.state.detail)
    }
}
