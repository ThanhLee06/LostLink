package com.example.lostlink.ui.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import com.example.lostlink.data.BackendApiClient
import com.example.lostlink.data.BackendApiException
import com.example.lostlink.data.MyPostsDataSource
import com.example.lostlink.data.MyPostsRepository
import com.example.lostlink.data.PostRepository
import androidx.lifecycle.ViewModel
import com.example.lostlink.data.FirebaseAccountRepository
import com.example.lostlink.ui.home.HomePost
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import java.util.Date

class ProfileViewModel(
    private val mutations: PostRepository? = null,
    private val myPostsDataSource: MyPostsDataSource? = null,
    private val autoInitAuth: Boolean = true,
) : ViewModel() {
    private var actionLoading = false
    private val auth by lazy { FirebaseAuth.getInstance() }
    private val firestore by lazy { FirebaseFirestore.getInstance() }
    private val accounts by lazy { FirebaseAccountRepository() }
    private val apiClient by lazy { BackendApiClient(auth = auth) }
    private var identity: String? = null
    private var session = 0L
    private var profileRequest = 0L
    private var closed = false

    private var observedUid: String? = null
    private var postsObserveJob: Job? = null
    private var postsListenerRegistration: ListenerRegistration? = null
    private var profileListenerRegistration: ListenerRegistration? = null
    private var profileErrorText: String? = null

    private val _stateFlow = MutableStateFlow(ProfileState())
    val stateFlow: StateFlow<ProfileState> = _stateFlow.asStateFlow()

    var isDeletingAccount by mutableStateOf(false)
        private set

    fun cancelAccountDeletion() {
        isDeletingAccount = false
    }

    var state by mutableStateOf(ProfileState())
        private set

    private fun updateState(transform: (ProfileState) -> ProfileState) {
        val next = transform(state)
        state = next
        _stateFlow.value = next
    }

    private fun setStateValue(next: ProfileState) {
        state = next
        _stateFlow.value = next
    }

    private val authListener = FirebaseAuth.AuthStateListener {
        val next = accounts.currentUserId.takeIf { accounts.isUserLoggedInAndVerified }
        if (!closed && next != identity) {
            identity = next
            actionLoading = false
            session++
            profileRequest++
            stopRealtimeObservers()
            setStateValue(ProfileState(loading = next != null))
            if (next != null) loadProfileAndPosts(force = true)
        }
    }

    init {
        if (autoInitAuth) {
            auth.addAuthStateListener(authListener)
        }
    }

    private fun stopPostsObserver() {
        postsObserveJob?.cancel()
        postsObserveJob = null
        postsListenerRegistration?.remove()
        postsListenerRegistration = null
    }

    private fun stopProfileObserver() {
        profileListenerRegistration?.remove()
        profileListenerRegistration = null
    }

    private fun stopRealtimeObservers() {
        observedUid = null
        profileErrorText = null
        stopPostsObserver()
        stopProfileObserver()
    }

    internal fun bindUserPostsFlowForTesting(uid: String, postsFlow: Flow<List<HomePost>>) {
        identity = uid
        observedUid = uid
        val accountSession = ++session
        val request = ++profileRequest
        stopPostsObserver()
        updateState { it.copy(loading = true, error = null, profile = it.profile.copy(userId = uid)) }
        postsObserveJob = viewModelScope.launch {
            postsFlow
                .catch { err ->
                    if (closed || session != accountSession || request != profileRequest) return@catch
                    updateState {
                        it.copy(
                            loading = false,
                            error = profileErrorText ?: err.localizedMessage
                                ?: "Chưa thể tải bài đăng của bạn. Vui lòng kiểm tra kết nối mạng và thử lại."
                        )
                    }
                }
                .collect { posts ->
                    if (closed || session != accountSession || request != profileRequest) return@collect
                    updateState {
                        it.copy(
                            loading = false,
                            error = profileErrorText,
                            userPosts = posts,
                        )
                    }
                }
        }
    }

    fun loadProfileAndPosts(force: Boolean = false) {
        if (closed || state.isSavingName || state.isSavingEmailContact) return
        val currentUser = auth.currentUser
        if (currentUser == null || !accounts.isUserLoggedInAndVerified) {
            profileRequest++
            stopRealtimeObservers()
            setStateValue(ProfileState(loading = false, error = "Bạn chưa đăng nhập."))
            return
        }

        val uid = currentUser.uid
        if (uid != identity) return

        val hasActivePostsObserver = (postsObserveJob?.isActive == true) || (postsListenerRegistration != null)
        val hasActiveProfileObserver = profileListenerRegistration != null
        if (!force && observedUid == uid && hasActivePostsObserver && hasActiveProfileObserver && state.error == null) {
            return
        }

        stopRealtimeObservers()
        observedUid = uid
        val accountSession = session
        val request = ++profileRequest
        val authEmail = currentUser.email.orEmpty()
        val authDisplayName = currentUser.displayName.orEmpty()
        val authMssv = UserProfile.extractMssv(authEmail)
        val authCreationTime = currentUser.metadata?.creationTimestamp ?: System.currentTimeMillis()
        val isVerified = currentUser.isEmailVerified

        val initialFallbackProfile = state.profile.takeIf { it.userId == uid } ?: UserProfile(
            userId = uid,
            displayName = authDisplayName.ifBlank { authEmail.substringBefore('@') },
            email = authEmail,
            mssv = authMssv,
            joinTimestamp = authCreationTime,
            isEmailVerified = isVerified,
            allowEmailContact = true,
        )

        updateState {
            it.copy(
                loading = it.userPosts.isEmpty(),
                error = null,
                profile = initialFallbackProfile,
            )
        }

        startProfileDocumentObserver(
            uid = uid,
            authEmail = authEmail,
            authDisplayName = authDisplayName,
            authMssv = authMssv,
            authCreationTime = authCreationTime,
            isVerified = isVerified,
            accountSession = accountSession,
            request = request,
        )
        startUserPostsObserver(
            uid = uid,
            accountSession = accountSession,
            request = request,
        )
    }

    private fun startProfileDocumentObserver(
        uid: String,
        authEmail: String,
        authDisplayName: String,
        authMssv: String,
        authCreationTime: Long,
        isVerified: Boolean,
        accountSession: Long,
        request: Long,
    ) {
        stopProfileObserver()
        profileListenerRegistration = firestore.collection("users").document(uid)
            .addSnapshotListener { doc, error ->
                if (!isCurrentSession(uid, accountSession) || request != profileRequest) return@addSnapshotListener
                if (error != null) {
                    val fallbackProfile = state.profile.takeIf { it.userId == uid } ?: UserProfile(
                        userId = uid,
                        displayName = authDisplayName.ifBlank { authEmail.substringBefore('@') },
                        email = authEmail,
                        mssv = authMssv,
                        joinTimestamp = authCreationTime,
                        isEmailVerified = isVerified,
                        allowEmailContact = false,
                    )
                    profileErrorText = "Chưa tải được thông tin hồ sơ và cài đặt liên hệ. Vui lòng thử lại."
                    updateState {
                        it.copy(
                            profile = fallbackProfile,
                            error = profileErrorText,
                        )
                    }
                    return@addSnapshotListener
                }

                if (doc == null) return@addSnapshotListener

                val nameFromDoc = doc.getString("displayName")?.trim()
                val mssvFromDoc = doc.getString("mssv")?.trim()
                val createdAtTimestamp = doc.getTimestamp("createdAt")?.toDate()?.time
                val allowEmailContactFromDoc = doc.getBoolean("allowEmailContact") ?: true

                val finalName = nameFromDoc.takeUnless { it.isNullOrEmpty() }
                    ?: authDisplayName.ifBlank { authEmail.substringBefore('@') }
                val finalMssv = mssvFromDoc.takeUnless { it.isNullOrEmpty() } ?: authMssv
                val finalJoinTime = createdAtTimestamp ?: authCreationTime

                val profile = UserProfile(
                    userId = uid,
                    displayName = finalName,
                    email = authEmail,
                    mssv = finalMssv,
                    joinTimestamp = finalJoinTime,
                    isEmailVerified = isVerified,
                    allowEmailContact = allowEmailContactFromDoc,
                )
                profileErrorText = null
                updateState {
                    it.copy(
                        profile = profile,
                        emailContactLoaded = true,
                        error = if (it.error == "Chưa tải được thông tin hồ sơ và cài đặt liên hệ. Vui lòng thử lại.") null else it.error,
                    )
                }

                if (!doc.exists()) {
                    val userDoc = mapOf(
                        "displayName" to finalName,
                        "email" to authEmail,
                        "mssv" to finalMssv,
                        "createdAt" to Timestamp(Date(finalJoinTime)),
                        "isEmailVerified" to isVerified,
                        "allowEmailContact" to true,
                    )
                    firestore.collection("users").document(uid).set(userDoc, SetOptions.merge())
                }
            }
    }

    private fun startUserPostsObserver(
        uid: String,
        accountSession: Long,
        request: Long,
    ) {
        stopPostsObserver()
        val dataSource = myPostsDataSource
        if (dataSource != null) {
            postsObserveJob = viewModelScope.launch {
                dataSource.observeMyPosts(uid)
                    .catch {
                        if (!isCurrentSession(uid, accountSession) || request != profileRequest) return@catch
                        updateState {
                            it.copy(
                                loading = false,
                                error = profileErrorText ?: "Chưa thể tải bài đăng của bạn. Vui lòng kiểm tra kết nối mạng và thử lại.",
                            )
                        }
                    }
                    .collect { posts ->
                        if (!isCurrentSession(uid, accountSession) || request != profileRequest) return@collect
                        updateState {
                            it.copy(
                                loading = false,
                                error = profileErrorText,
                                userPosts = posts,
                            )
                        }
                        loadHiddenModerationReasons(uid, posts, accountSession, request)
                    }
            }
        } else {
            postsListenerRegistration = firestore.collection("posts")
                .whereEqualTo("authorId", uid)
                .addSnapshotListener { querySnapshot, error ->
                    if (!isCurrentSession(uid, accountSession) || request != profileRequest) return@addSnapshotListener
                    if (error != null) {
                        updateState {
                            it.copy(
                                loading = false,
                                error = profileErrorText ?: "Chưa thể tải bài đăng của bạn. Vui lòng kiểm tra kết nối mạng và thử lại.",
                            )
                        }
                        return@addSnapshotListener
                    }
                    if (querySnapshot != null) {
                        val posts = querySnapshot.documents.mapNotNull { doc ->
                            runCatching { HomePost.fromDocument(doc.id, doc.data.orEmpty()) }.getOrNull()
                        }.sortedByDescending { it.createdAt }

                        updateState {
                            it.copy(
                                loading = false,
                                error = profileErrorText,
                                userPosts = posts,
                            )
                        }
                        loadHiddenModerationReasons(uid, posts, accountSession, request)
                    }
                }
        }
    }

    private fun loadHiddenModerationReasons(
        uid: String,
        posts: List<HomePost>,
        accountSession: Long,
        request: Long,
    ) {
        val hiddenIds = posts.filter { it.isHidden }.map { it.id }
        val repo = mutations ?: return
        if (hiddenIds.isEmpty()) return
        viewModelScope.launch {
            val fetched = mutableMapOf<String, String>()
            for (postId in hiddenIds) {
                val reason = repo.readPostModeration(uid, postId)?.reason?.trim()
                if (!reason.isNullOrEmpty()) {
                    fetched[postId] = reason
                }
            }
            if (isCurrentSession(uid, accountSession) && request == profileRequest && fetched.isNotEmpty()) {
                updateState { it.copy(moderationReasons = it.moderationReasons + fetched) }
            }
        }
    }

    fun selectTab(tab: ProfilePostTab) {
        updateState { it.copy(selectedTab = tab) }
    }

    fun markStatus(post: HomePost, newStatus: String, onDone: ((Result<Unit>) -> Unit)? = null) {
        if (post.isHidden) {
            val err = IllegalStateException("Bài đăng đang bị ẩn bởi quản trị viên nên không thể tự khôi phục hoặc đổi trạng thái.")
            updateState { it.copy(error = err.message) }
            onDone?.invoke(Result.failure(err))
            return
        }
        mutate({ repo, uid -> repo.updatePostStatus(uid, post.id, newStatus) }, {
            updateState { current ->
                current.copy(userPosts = current.userPosts.map {
                    if (it.id == post.id) it.copy(status = newStatus) else it
                })
            }
        }, onDone)
    }

    fun deletePost(postId: String, onDone: ((Result<Unit>) -> Unit)? = null) {
        mutate({ repo, uid -> repo.deletePost(uid, postId) }, {
            updateState { current ->
                current.copy(userPosts = current.userPosts.filterNot { it.id == postId })
            }
        }, onDone)
    }

    private fun mutate(operation: suspend (PostRepository, String) -> Unit,
        onSuccess: () -> Unit, onDone: ((Result<Unit>) -> Unit)?) {
        val uid = identity ?: return
        val repo = mutations ?: return
        if (actionLoading || !accounts.isUserLoggedInAndVerified) return
        val version = session
        actionLoading = true
        viewModelScope.launch {
            val result = try { operation(repo, uid); Result.success(Unit) } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Result.failure(error)
            }
            if (!isCurrentSession(uid, version)) return@launch
            actionLoading = false
            if (result.isSuccess) onSuccess()
            else updateState { it.copy(error = result.exceptionOrNull()?.localizedMessage ?: "Thao tác thất bại.") }
            onDone?.invoke(result)
        }
    }

    companion object {
        fun factory(context: Context) = viewModelFactory {
            initializer {
                val appContext = context.applicationContext
                ProfileViewModel(
                    mutations = PostRepository(appContext),
                    myPostsDataSource = MyPostsRepository(appContext),
                )
            }
        }
    }

    fun toggleNotifications() {
        updateState { it.copy(notificationsEnabled = !it.notificationsEnabled) }
    }

    fun deleteAccount(
        reason: String? = null,
        onSuccess: () -> Unit,
        onRequireReauth: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (isDeletingAccount) return
        isDeletingAccount = true
        viewModelScope.launch {
            val result = apiClient.requestAccountDeletion(confirm = true, reason = reason)
            isDeletingAccount = false
            result.onSuccess {
                accounts.signOut()
                onSuccess()
            }.onFailure { err ->
                if (err is BackendApiException && err.code == "RECENT_AUTH_REQUIRED") {
                    onRequireReauth()
                } else {
                    onError(err.message ?: "Không thể khởi tạo yêu cầu xóa tài khoản.")
                }
            }
        }
    }

    val isGoogleUser: Boolean
        get() = accounts.isGoogleUser()

    fun reauthenticateAndRetryDeletion(
        password: String,
        reason: String? = null,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (isDeletingAccount) return
        isDeletingAccount = true
        accounts.reauthenticateWithPassword(password) { reauthResult ->
            if (reauthResult.isFailure) {
                isDeletingAccount = false
                val msg = reauthResult.exceptionOrNull()?.message ?: "Mật khẩu không chính xác."
                onError("Xác thực lại không thành công: $msg")
                return@reauthenticateWithPassword
            }
            viewModelScope.launch {
                val result = apiClient.requestAccountDeletion(confirm = true, reason = reason)
                isDeletingAccount = false
                result.onSuccess {
                    accounts.signOut()
                    onSuccess()
                }.onFailure { err ->
                    onError(err.message ?: "Không thể khởi tạo yêu cầu xóa tài khoản.")
                }
            }
        }
    }

    fun reauthenticateWithGoogleAndRetryDeletion(
        idToken: String,
        reason: String? = null,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (isDeletingAccount) return
        isDeletingAccount = true
        accounts.reauthenticateWithGoogle(idToken) { reauthResult ->
            if (reauthResult.isFailure) {
                isDeletingAccount = false
                val msg = reauthResult.exceptionOrNull()?.message ?: "Xác thực Google không thành công."
                onError("Xác thực lại không thành công: $msg")
                return@reauthenticateWithGoogle
            }
            viewModelScope.launch {
                val result = apiClient.requestAccountDeletion(confirm = true, reason = reason)
                isDeletingAccount = false
                result.onSuccess {
                    accounts.signOut()
                    onSuccess()
                }.onFailure { err ->
                    onError(err.message ?: "Không thể khởi tạo yêu cầu xóa tài khoản.")
                }
            }
        }
    }

    fun toggleAllowEmailContact(onResult: ((Result<Boolean>) -> Unit)? = null) {
        if (state.loading || !state.emailContactLoaded || state.isSavingEmailContact) return
        val currentUser = auth.currentUser ?: return
        val accountSession = session
        if (!isCurrentSession(currentUser.uid, accountSession) || state.profile.userId != currentUser.uid) return
        val previousValue = state.profile.allowEmailContact
        val newValue = !previousValue
        updateState {
            it.copy(
                profile = it.profile.copy(allowEmailContact = newValue),
                isSavingEmailContact = true,
            )
        }

        firestore.collection("users").document(currentUser.uid)
            .set(mapOf("allowEmailContact" to newValue), SetOptions.merge())
            .addOnSuccessListener {
                if (!isCurrentSession(currentUser.uid, accountSession)) return@addOnSuccessListener
                updateState { it.copy(isSavingEmailContact = false) }
                onResult?.invoke(Result.success(newValue))
            }
            .addOnFailureListener { error ->
                if (!isCurrentSession(currentUser.uid, accountSession)) return@addOnFailureListener
                updateState {
                    it.copy(
                        profile = it.profile.copy(allowEmailContact = previousValue),
                        isSavingEmailContact = false,
                    )
                }
                onResult?.invoke(Result.failure(error))
            }
    }

    fun validateDisplayName(name: String): String? = UserProfile.validateDisplayName(name)

    fun updateDisplayName(newName: String, onResult: (Result<Unit>) -> Unit) {
        if (state.isSavingName) return
        val validationError = validateDisplayName(newName)
        if (validationError != null) {
            onResult(Result.failure(IllegalArgumentException(validationError)))
            return
        }

        val cleanName = newName.trim().replace(Regex("""[\r\n\t]"""), " ")
        val user = auth.currentUser
        val accountSession = session
        if (user == null || !isCurrentSession(user.uid, accountSession) || state.profile.userId != user.uid) {
            onResult(Result.failure(IllegalStateException("Bạn chưa đăng nhập.")))
            return
        }
        if (state.loading) {
            onResult(Result.failure(IllegalStateException("Đang tải hồ sơ. Vui lòng thử lại sau.")))
            return
        }

        updateState { it.copy(isSavingName = true) }
        val profileUpdates = UserProfileChangeRequest.Builder().setDisplayName(cleanName).build()

        user.updateProfile(profileUpdates)
            .addOnSuccessListener {
                if (!isCurrentSession(user.uid, accountSession)) return@addOnSuccessListener
                val uid = user.uid
                firestore.collection("users").document(uid)
                    .set(mapOf("displayName" to cleanName), SetOptions.merge())
                    .addOnSuccessListener {
                        if (!isCurrentSession(uid, accountSession)) return@addOnSuccessListener
                        updateState {
                            it.copy(
                                profile = it.profile.copy(displayName = cleanName),
                                isSavingName = false,
                            )
                        }
                        onResult(Result.success(Unit))
                    }
                    .addOnFailureListener { error ->
                        if (!isCurrentSession(uid, accountSession)) return@addOnFailureListener
                        updateState { it.copy(isSavingName = false) }
                        onResult(Result.failure(IllegalStateException("Chưa đồng bộ được tên vào hồ sơ. Vui lòng thử lại.", error)))
                    }
            }
            .addOnFailureListener { err ->
                if (!isCurrentSession(user.uid, accountSession)) return@addOnFailureListener
                updateState { it.copy(isSavingName = false) }
                onResult(Result.failure(err))
            }
    }

    private fun isCurrentSession(uid: String, accountSession: Long): Boolean =
        !closed && session == accountSession && identity == uid &&
            accounts.currentUserId == uid && accounts.isUserLoggedInAndVerified

    override fun onCleared() {
        closed = true
        session++
        profileRequest++
        stopRealtimeObservers()
        if (autoInitAuth) {
            auth.removeAuthStateListener(authListener)
        }
    }
}
