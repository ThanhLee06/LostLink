package com.example.lostlink.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeFcmTokenDataSource : FcmTokenDataSource {
    var session: FcmSessionSnapshot? = FcmSessionSnapshot(
        uid = "uid-student-1",
        email = "student1@ut.edu.vn",
        isEmailVerified = true,
    )
    var notificationPermissionGranted: Boolean = true
    var accountActive: Boolean = true
    var installationId: String = "fid_device_01"
    var fcmToken: String = "fcm_token_initial_123"
    var onBeforeAccountActiveCheck: (() -> Unit)? = null
    var failWriteWith: Throwable? = null
    var failDeleteWith: Throwable? = null
    var localTokenInvalidatedCount: Int = 0

    val writtenDocs = mutableMapOf<String, Map<String, Any>>()

    override fun currentSession(): FcmSessionSnapshot? = session

    override fun hasNotificationPermission(): Boolean = notificationPermissionGranted

    override suspend fun isAccountActive(uid: String): Boolean {
        onBeforeAccountActiveCheck?.invoke()
        return accountActive
    }

    override suspend fun fetchInstallationId(): String = installationId

    override suspend fun fetchFcmToken(): String = fcmToken

    override suspend fun writeTokenDocument(
        uid: String,
        installationId: String,
        payload: Map<String, Any>,
    ) {
        failWriteWith?.let { err ->
            failWriteWith = null
            throw err
        }
        writtenDocs["users/$uid/fcmTokens/$installationId"] = payload
    }

    override suspend fun deleteTokenDocument(uid: String, installationId: String) {
        failDeleteWith?.let { err ->
            failDeleteWith = null
            throw err
        }
        writtenDocs.remove("users/$uid/fcmTokens/$installationId")
    }

    override suspend fun invalidateLocalMessagingToken() {
        localTokenInvalidatedCount++
    }
}

class FcmTokenRepositoryTest {

    @Test
    fun syncCurrentToken_writesExactFourFieldsWhenVerifiedActiveAndPermitted() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        val markerTimestamp = "SERVER_TIMESTAMP_MARKER"
        val repo = FcmTokenRepository(
            dataSource = fakeSource,
            timestampFactory = { markerTimestamp },
        )

        val result = repo.syncCurrentToken(expectedUid = "uid-student-1")
        assertTrue(result.isSuccess)
        assertEquals(true, result.getOrNull())

        val doc = fakeSource.writtenDocs["users/uid-student-1/fcmTokens/fid_device_01"]
        assertNotNull(doc)
        assertEquals(setOf("token", "platform", "enabled", "updatedAt"), doc!!.keys)
        assertEquals("fcm_token_initial_123", doc["token"])
        assertEquals("android", doc["platform"])
        assertEquals(true, doc["enabled"])
        assertEquals(markerTimestamp, doc["updatedAt"])
    }

    @Test
    fun syncCurrentToken_updatesSameInstallationDocumentOnTokenRefreshWithoutDuplicates() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        val repo = FcmTokenRepository(
            dataSource = fakeSource,
            timestampFactory = { "TS" },
        )

        assertTrue(repo.syncCurrentToken().getOrThrow())
        assertTrue(repo.syncCurrentToken(providedToken = "fcm_token_rotated_456").getOrThrow())

        assertEquals(1, fakeSource.writtenDocs.size)
        val doc = fakeSource.writtenDocs["users/uid-student-1/fcmTokens/fid_device_01"]
        assertEquals("fcm_token_rotated_456", doc?.get("token"))
    }

    @Test
    fun syncCurrentToken_skipsWhenUnverifiedNonUthInactiveOrPermissionDenied() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        val repo = FcmTokenRepository(dataSource = fakeSource, timestampFactory = { "TS" })

        // 1. Permission not granted
        fakeSource.notificationPermissionGranted = false
        assertEquals(false, repo.syncCurrentToken().getOrNull())
        assertTrue(fakeSource.writtenDocs.isEmpty())

        // 2. Email not verified
        fakeSource.notificationPermissionGranted = true
        fakeSource.session = FcmSessionSnapshot("uid-1", "sv@ut.edu.vn", isEmailVerified = false)
        assertEquals(false, repo.syncCurrentToken().getOrNull())
        assertTrue(fakeSource.writtenDocs.isEmpty())

        // 3. Non-UTH email
        fakeSource.session = FcmSessionSnapshot("uid-1", "sv@gmail.com", isEmailVerified = true)
        assertEquals(false, repo.syncCurrentToken().getOrNull())
        assertTrue(fakeSource.writtenDocs.isEmpty())

        // 4. Account status not ACTIVE (e.g. DELETING / DELETED)
        fakeSource.session = FcmSessionSnapshot("uid-1", "sv@ut.edu.vn", isEmailVerified = true)
        fakeSource.accountActive = false
        assertEquals(false, repo.syncCurrentToken().getOrNull())
        assertTrue(fakeSource.writtenDocs.isEmpty())
    }

    @Test
    fun syncCurrentToken_abortsWriteIfAccountChangesMidFlight() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        fakeSource.onBeforeAccountActiveCheck = {
            // Simulate user signing out or switching to another account while async tasks are running
            fakeSource.session = FcmSessionSnapshot(
                uid = "uid-student-2",
                email = "student2@ut.edu.vn",
                isEmailVerified = true,
            )
        }
        val repo = FcmTokenRepository(dataSource = fakeSource, timestampFactory = { "TS" })

        val result = repo.syncCurrentToken(expectedUid = "uid-student-1")
        assertTrue(result.isSuccess)
        assertEquals(false, result.getOrNull())
        assertNull(fakeSource.writtenDocs["users/uid-student-1/fcmTokens/fid_device_01"])
        assertNull(fakeSource.writtenDocs["users/uid-student-2/fcmTokens/fid_device_01"])
    }

    @Test
    fun syncCurrentToken_handlesFirestoreFailureSafelyWithoutCrash() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        fakeSource.failWriteWith = IllegalStateException("PERMISSION_DENIED")
        val repo = FcmTokenRepository(dataSource = fakeSource, timestampFactory = { "TS" })

        val result = repo.syncCurrentToken()
        assertTrue(result.isFailure)
        assertFalse(fakeSource.writtenDocs.containsKey("users/uid-student-1/fcmTokens/fid_device_01"))
    }

    @Test
    fun revokeCurrentInstallationToken_deletesOrDisablesTokenForCurrentOwner() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        val repo = FcmTokenRepository(dataSource = fakeSource, timestampFactory = { "TS" })

        assertTrue(repo.syncCurrentToken().getOrThrow())
        assertTrue(fakeSource.writtenDocs.containsKey("users/uid-student-1/fcmTokens/fid_device_01"))

        // Disable without deleting (e.g. toggling notifications off in Profile)
        assertTrue(repo.revokeCurrentInstallationToken("uid-student-1", deleteDocument = false).getOrThrow())
        assertEquals(false, fakeSource.writtenDocs["users/uid-student-1/fcmTokens/fid_device_01"]?.get("enabled"))

        // Delete on sign-out
        assertTrue(repo.revokeCurrentInstallationToken("uid-student-1", deleteDocument = true).getOrThrow())
        assertFalse(fakeSource.writtenDocs.containsKey("users/uid-student-1/fcmTokens/fid_device_01"))
    }

    @Test
    fun signOutWithTokenCleanup_revokesTokenClearsNotificationsAndAlwaysSignsOutAuth() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        val repo = FcmTokenRepository(dataSource = fakeSource, timestampFactory = { "TS" })
        assertTrue(repo.syncCurrentToken().getOrThrow())

        var notificationsCleared = false
        var authSignedOut = false

        repo.signOutWithTokenCleanup(
            expectedUid = "uid-student-1",
            onClearLocalNotifications = { notificationsCleared = true },
            onSignOutAuth = {
                fakeSource.session = null
                authSignedOut = true
            },
        )

        assertFalse(fakeSource.writtenDocs.containsKey("users/uid-student-1/fcmTokens/fid_device_01"))
        assertEquals(1, fakeSource.localTokenInvalidatedCount)
        assertTrue(notificationsCleared)
        assertTrue(authSignedOut)
    }

    @Test
    fun offlineSignOutThenAccountSwitch_invalidatesLocalTokenAndRegistersNewAccountCleanly() = runTest {
        val fakeSource = FakeFcmTokenDataSource()
        val repo = FcmTokenRepository(dataSource = fakeSource, timestampFactory = { "TS" })

        // 1. Account A logs in and registers token
        assertTrue(repo.syncCurrentToken(expectedUid = "uid-student-1").getOrThrow())

        // 2. Device goes offline when Account A signs out -> Firestore delete fails
        fakeSource.failDeleteWith = IllegalStateException("UNAVAILABLE: Offline")
        var authSignedOut = false
        repo.signOutWithTokenCleanup(
            expectedUid = "uid-student-1",
            onSignOutAuth = {
                fakeSource.session = null
                authSignedOut = true
            },
        )
        // Even though Firestore delete failed offline, local token is invalidated and sign-out completes
        assertTrue(authSignedOut)
        assertEquals(1, fakeSource.localTokenInvalidatedCount)

        // 3. Account B logs in when network returns with a rotated FCM token
        fakeSource.session = FcmSessionSnapshot(
            uid = "uid-student-2",
            email = "student2@ut.edu.vn",
            isEmailVerified = true,
        )
        fakeSource.fcmToken = "fcm_token_new_for_student_2"
        assertTrue(repo.syncCurrentToken(expectedUid = "uid-student-2").getOrThrow())

        val docB = fakeSource.writtenDocs["users/uid-student-2/fcmTokens/fid_device_01"]
        assertNotNull(docB)
        assertEquals("fcm_token_new_for_student_2", docB?.get("token"))
    }
}

