package com.example.lostlink.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LostLinkMessagingServiceTest {

    @Test
    fun redactTokenForLog_neverExposesRawTokenCharacters() {
        val sampleToken = "fcm_secret_registration_token_1234567890_abcdef"
        val redacted = LostLinkMessagingService.redactTokenForLog(sampleToken)

        assertFalse(redacted.contains(sampleToken))
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("123456"))
        assertTrue(redacted.contains("len=${sampleToken.length}"))
    }

    @Test
    fun redactTokenForLog_handlesBlankToken() {
        assertEquals("token(empty)", LostLinkMessagingService.redactTokenForLog("   "))
    }

    @Test
    fun buildSafeMessageSummary_logsCountsOnlyWithoutSensitiveValues() {
        val summary = LostLinkMessagingService.buildSafeMessageSummary(
            messageId = "msg-42",
            hasNotification = true,
            dataKeys = setOf("postId", "type"),
        )
        assertEquals("id=msg-42, hasNotification=true, dataKeyCount=2", summary)
    }

    @Test
    fun onNewToken_dispatchesTrimmedTokenToRegisteredCallback() {
        var captured: String? = null
        LostLinkMessagingService.tokenRefreshListener = { captured = it }
        try {
            val service = LostLinkMessagingService()
            service.onNewToken("  test_token_value  ")
            assertEquals("test_token_value", captured)
        } finally {
            LostLinkMessagingService.tokenRefreshListener = null
        }
    }
}

