package com.example.lostlink.notification

import android.os.Build
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationHelperTest {

    @Test
    fun requiresRuntimeNotificationPermission_onlyTrueOnAndroid13AndAbove() {
        assertFalse(NotificationHelper.requiresRuntimeNotificationPermission(Build.VERSION_CODES.O))
        assertFalse(NotificationHelper.requiresRuntimeNotificationPermission(Build.VERSION_CODES.S_V2))
        assertTrue(NotificationHelper.requiresRuntimeNotificationPermission(Build.VERSION_CODES.TIRAMISU))
        assertTrue(NotificationHelper.requiresRuntimeNotificationPermission(34))
    }

    @Test
    fun shouldAutoRequestPermission_requiresVerifiedAccountAndNotPreviouslyPrompted() {
        // Valid verified account on Android 13+, not granted, not prompted -> should request
        assertTrue(
            NotificationHelper.shouldAutoRequestPermission(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                isLoggedInAndVerified = true,
                uid = "uid-123",
                alreadyGranted = false,
                alreadyPromptedForUid = false,
            )
        )

        // Unverified or logged out -> do not request
        assertFalse(
            NotificationHelper.shouldAutoRequestPermission(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                isLoggedInAndVerified = false,
                uid = "uid-123",
                alreadyGranted = false,
                alreadyPromptedForUid = false,
            )
        )
        assertFalse(
            NotificationHelper.shouldAutoRequestPermission(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                isLoggedInAndVerified = true,
                uid = "",
                alreadyGranted = false,
                alreadyPromptedForUid = false,
            )
        )

        // Already prompted for this user -> do not request repeatedly
        assertFalse(
            NotificationHelper.shouldAutoRequestPermission(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                isLoggedInAndVerified = true,
                uid = "uid-123",
                alreadyGranted = false,
                alreadyPromptedForUid = true,
            )
        )

        // Already granted -> do not request
        assertFalse(
            NotificationHelper.shouldAutoRequestPermission(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                isLoggedInAndVerified = true,
                uid = "uid-123",
                alreadyGranted = true,
                alreadyPromptedForUid = false,
            )
        )

        // Android 12 or lower -> no runtime permission prompt needed
        assertFalse(
            NotificationHelper.shouldAutoRequestPermission(
                sdkInt = Build.VERSION_CODES.S_V2,
                isLoggedInAndVerified = true,
                uid = "uid-123",
                alreadyGranted = false,
                alreadyPromptedForUid = false,
            )
        )
    }

    @Test
    fun canSendDebugTestNotification_onlyAllowedInDebugWithPermission() {
        assertTrue(NotificationHelper.canSendDebugTestNotification(isDebugBuild = true, hasPermission = true))
        assertFalse(NotificationHelper.canSendDebugTestNotification(isDebugBuild = true, hasPermission = false))
        assertFalse(NotificationHelper.canSendDebugTestNotification(isDebugBuild = false, hasPermission = true))
        assertFalse(NotificationHelper.canSendDebugTestNotification(isDebugBuild = false, hasPermission = false))
    }

    @Test
    fun shouldDisplayIncomingMessage_blocksLoggedOutDisabledAndCrossAccountNotifications() {
        assertFalse(NotificationHelper.shouldDisplayIncomingMessage(currentVerifiedUid = null, messageTargetUid = null))
        assertFalse(NotificationHelper.shouldDisplayIncomingMessage(currentVerifiedUid = "uid-b", messageTargetUid = "uid-a"))
        assertFalse(
            NotificationHelper.shouldDisplayIncomingMessage(
                currentVerifiedUid = "uid-a",
                messageTargetUid = "uid-a",
                inAppNotificationEnabled = false,
            )
        )
        assertTrue(NotificationHelper.shouldDisplayIncomingMessage(currentVerifiedUid = "uid-a", messageTargetUid = "uid-a"))
        assertTrue(NotificationHelper.shouldDisplayIncomingMessage(currentVerifiedUid = "uid-a", messageTargetUid = null))
    }
}

