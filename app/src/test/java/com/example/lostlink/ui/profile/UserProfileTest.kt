package com.example.lostlink.ui.profile

import com.example.lostlink.ui.home.HomePost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UserProfileTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }
    @Test fun closedPostsStayInCompletedTabRatherThanOpen() {
        val closed = HomePost("closed", "Ví", "LOST", "Thư viện", 1, status = "CLOSED")
        val state = ProfileState(userPosts = listOf(closed), selectedTab = ProfilePostTab.COMPLETED)
        assertEquals(0, state.openPostsCount)
        assertEquals(1, state.completedPostsCount)
        assertEquals(listOf(closed), state.filteredPosts)
    }


    @Test
    fun extractMssv_returnsDigitsFromEmailPrefix() {
        assertEquals("2151050001", UserProfile.extractMssv("2151050001@ut.edu.vn"))
        assertEquals("2151050123", UserProfile.extractMssv("2151050123.sv@ut.edu.vn"))
        assertEquals("sinhvien", UserProfile.extractMssv("sinhvien@ut.edu.vn"))
    }

    @Test
    fun initials_returnsCorrectInitials() {
        val p1 = UserProfile(displayName = "Minh Anh")
        assertEquals("MA", p1.initials)

        val p2 = UserProfile(displayName = "Thành Lê")
        assertEquals("TL", p2.initials)

        val p3 = UserProfile(displayName = "Minh")
        assertEquals("MI", p3.initials)

        val p4 = UserProfile(displayName = "", email = "2151050001@ut.edu.vn")
        assertEquals("21", p4.initials)
    }

    @Test
    fun profileState_filtersPostsCorrectly() {
        val post1 = HomePost("1", "Ví da", "LOST", "Thư viện", System.currentTimeMillis(), status = "OPEN")
        val post2 = HomePost("2", "Thẻ SV", "LOST", "Căn tin", System.currentTimeMillis(), status = "RESOLVED")
        val post3 = HomePost("3", "Chìa khóa", "FOUND", "Sân thể thao", System.currentTimeMillis(), status = "OPEN")

        val state = ProfileState(
            userPosts = listOf(post1, post2, post3),
            selectedTab = ProfilePostTab.OPEN
        )

        assertEquals(3, state.totalPostsCount)
        assertEquals(2, state.openPostsCount)
        assertEquals(1, state.completedPostsCount)
        assertEquals(2, state.filteredPosts.size)
        assertTrue(state.filteredPosts.all { !it.isResolved })

        val stateCompleted = state.copy(selectedTab = ProfilePostTab.COMPLETED)
        assertEquals(1, stateCompleted.filteredPosts.size)
        assertEquals("2", stateCompleted.filteredPosts.first().id)
        assertTrue(stateCompleted.filteredPosts.first().isResolved)
    }

    @Test
    fun validateDisplayName_checksLengthAndWhitespace() {
        // Empty / Whitespace
        assertEquals("Tên hiển thị không được để trống.", UserProfile.validateDisplayName(""))
        assertEquals("Tên hiển thị không được để trống.", UserProfile.validateDisplayName("   "))

        // Too short (< 2 chars)
        assertEquals("Tên hiển thị phải từ 2 đến 50 ký tự.", UserProfile.validateDisplayName("A"))
        assertEquals("Tên hiển thị phải từ 2 đến 50 ký tự.", UserProfile.validateDisplayName(" B "))

        // Too long (> 50 chars)
        val longName = "A".repeat(51)
        assertEquals("Tên hiển thị quá dài (tối đa 50 ký tự).", UserProfile.validateDisplayName(longName))

        // Valid name (2 to 50 chars)
        assertEquals(null, UserProfile.validateDisplayName("Minh Anh"))
        assertEquals(null, UserProfile.validateDisplayName("  Nguyễn Văn A  "))
        assertEquals(null, UserProfile.validateDisplayName("A".repeat(50)))
    }

    @Test
    fun allowEmailContact_defaultsToTrue() {
        val defaultProfile = UserProfile()
        assertTrue("Mặc định cho phép xem email liên hệ phải là true", defaultProfile.allowEmailContact)
    }

    @Test
    fun profileViewModel_realtimePostsFlow_updatesPostsAndCountsOnCreateEditStatusAndDelete() = runTest(dispatcher) {
        val postsFlow = MutableSharedFlow<List<HomePost>>(replay = 1)
        val vm = ProfileViewModel(autoInitAuth = false)
        vm.bindUserPostsFlowForTesting("uid-student-1", postsFlow)

        // 1. Initial state: 1 OPEN post
        val postA = HomePost("post-a", "Mất ví đen", "LOST", "Thư viện", 1000L, status = "OPEN")
        postsFlow.emit(listOf(postA))
        advanceUntilIdle()

        assertFalse(vm.state.loading)
        assertEquals(1, vm.state.totalPostsCount)
        assertEquals(1, vm.state.openPostsCount)
        assertEquals(0, vm.state.completedPostsCount)
        assertEquals(listOf(postA), vm.stateFlow.value.userPosts)

        // 2. User creates a new post on PostFormScreen -> realtime flow emits 2 OPEN posts
        val postB = HomePost("post-b", "Nhặt thẻ SV", "FOUND", "Căn tin", 2000L, status = "OPEN")
        postsFlow.emit(listOf(postB, postA))
        advanceUntilIdle()

        assertEquals(2, vm.state.totalPostsCount)
        assertEquals(2, vm.state.openPostsCount)
        assertEquals(0, vm.state.completedPostsCount)
        assertEquals(listOf("post-b", "post-a"), vm.state.filteredPosts.map { it.id })

        // 3. User edits postA title & transitions postB to RESOLVED -> realtime flow emits updated list
        val postAEdited = postA.copy(title = "Mất ví da màu đen (đã sửa)")
        val postBResolved = postB.copy(status = "RESOLVED")
        postsFlow.emit(listOf(postBResolved, postAEdited))
        advanceUntilIdle()

        assertEquals(2, vm.state.totalPostsCount)
        assertEquals(1, vm.state.openPostsCount)
        assertEquals(1, vm.state.completedPostsCount)
        assertEquals("Mất ví da màu đen (đã sửa)", vm.state.filteredPosts.single().title)

        // Switch to COMPLETED tab -> sees postBResolved
        vm.selectTab(ProfilePostTab.COMPLETED)
        assertEquals(listOf("post-b"), vm.state.filteredPosts.map { it.id })

        // 4. User temporarily closes postAEdited (CLOSED) -> moves to COMPLETED count
        val postAClosed = postAEdited.copy(status = "CLOSED")
        postsFlow.emit(listOf(postBResolved, postAClosed))
        advanceUntilIdle()

        assertEquals(2, vm.state.totalPostsCount)
        assertEquals(0, vm.state.openPostsCount)
        assertEquals(2, vm.state.completedPostsCount)

        // 5. User deletes postBResolved -> realtime flow emits remaining 1 post
        postsFlow.emit(listOf(postAClosed))
        advanceUntilIdle()

        assertEquals(1, vm.state.totalPostsCount)
        assertEquals(0, vm.state.openPostsCount)
        assertEquals(1, vm.state.completedPostsCount)
    }
}
