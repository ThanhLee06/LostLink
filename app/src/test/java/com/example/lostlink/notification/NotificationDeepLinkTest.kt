package com.example.lostlink.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationDeepLinkTest {

    // ── parse: empty / missing / invalid Intent ───────────────────────────────────

    @Test
    fun parse_missingPostId_isNoneSoNormalLaunchIsUntouched() {
        assertSame(DeepLinkParse.None, NotificationDeepLink.parse(null, null))
        assertSame(DeepLinkParse.None, NotificationDeepLink.parse(null, "uid-1"))
    }

    @Test
    fun parse_blankOrMalformedPostId_isInvalid() {
        listOf("", "   ", ".", "..", "a/b", "__reserved__", "x".repeat(1_501)).forEach { bad ->
            assertSame("postId=<$bad>", DeepLinkParse.Invalid, NotificationDeepLink.parse(bad, "uid-1"))
        }
    }

    @Test
    fun parse_validPostId_trimsAndNormalisesTargetUid() {
        val parsed = NotificationDeepLink.parse("  post-1  ", "  uid-1 ")
        assertEquals(DeepLinkParse.Valid(DeepLinkRequest("post-1", "uid-1")), parsed)
        val noTarget = NotificationDeepLink.parse("post-2", "   ")
        assertEquals(DeepLinkParse.Valid(DeepLinkRequest("post-2", null)), noTarget)
    }

    // ── decide: authentication & targetUid ────────────────────────────────────────

    @Test
    fun decide_loggedOutOrUnverified_waitsForLoginInsteadOfNavigating() {
        val request = DeepLinkRequest("post-1", "uid-1")
        assertSame(DeepLinkDecision.WaitForLogin, NotificationDeepLink.decide(request, null))
        assertSame(DeepLinkDecision.WaitForLogin, NotificationDeepLink.decide(request, "  "))
    }

    @Test
    fun decide_targetUidMismatch_isRejectedForOtherAccount() {
        val request = DeepLinkRequest("post-1", "uid-owner")
        assertSame(DeepLinkDecision.WrongAccount, NotificationDeepLink.decide(request, "uid-other"))
    }

    @Test
    fun decide_matchingTargetUid_opensExactPost() {
        val request = DeepLinkRequest("post-1", "uid-owner")
        assertEquals(DeepLinkDecision.Open("post-1"), NotificationDeepLink.decide(request, "uid-owner"))
    }

    @Test
    fun decide_withoutTargetUid_opensForAnyVerifiedAccount() {
        val request = DeepLinkRequest("post-9", null)
        assertEquals(DeepLinkDecision.Open("post-9"), NotificationDeepLink.decide(request, "uid-any"))
    }

    // ── lifecycle simulation (killed start, login gate, rotation, bursts) ─────────

    /** Mirrors MainActivity: parse+strip once, keep pending until a decision is final. */
    private class Host {
        var pending: DeepLinkRequest? = null
        var openedPostId: String? = null
        var rejected = 0
        val opens = mutableListOf<String>()

        fun deliver(postId: String?, targetUid: String?) {
            when (val parsed = NotificationDeepLink.parse(postId, targetUid)) {
                DeepLinkParse.None -> Unit
                DeepLinkParse.Invalid -> rejected++
                is DeepLinkParse.Valid -> pending = parsed.request
            }
        }

        fun settle(activeUid: String?) {
            val request = pending ?: return
            when (val d = NotificationDeepLink.decide(request, activeUid)) {
                is DeepLinkDecision.Open -> { pending = null; openedPostId = d.postId; opens += d.postId }
                DeepLinkDecision.WrongAccount -> { pending = null; rejected++ }
                DeepLinkDecision.WaitForLogin -> Unit
            }
        }
    }

    @Test
    fun killedProcess_loggedOut_keepsRequestUntilCorrectAccountSignsIn() {
        val host = Host()
        host.deliver("post-1", "uid-1")      // onCreate of a fresh process
        host.settle(null)                    // login screen shown
        assertEquals(DeepLinkRequest("post-1", "uid-1"), host.pending)
        assertEquals(emptyList<String>(), host.opens)
        host.settle("uid-1")                 // correct account signs in
        assertEquals(listOf("post-1"), host.opens)
        assertEquals(null, host.pending)
    }

    @Test
    fun killedProcess_wrongAccountSignsIn_neverOpensAndDropsRequest() {
        val host = Host()
        host.deliver("post-1", "uid-1")
        host.settle(null)
        host.settle("uid-2")
        assertTrue(host.opens.isEmpty())
        assertEquals(1, host.rejected)
        assertEquals(null, host.pending)
    }

    @Test
    fun rotation_afterConsumption_doesNotNavigateAgain() {
        val host = Host()
        host.deliver("post-1", "uid-1")
        host.settle("uid-1")
        // Rotation: Activity is recreated, extras were stripped and pending is empty.
        host.settle("uid-1")
        host.settle("uid-1")
        assertEquals(listOf("post-1"), host.opens)
    }

    @Test
    fun foregroundAndBackground_consecutiveNotifications_latestWins() {
        val host = Host()
        host.deliver("post-1", "uid-1")
        host.deliver("post-2", "uid-1")      // second tap before the first is settled
        host.settle("uid-1")
        assertEquals(listOf("post-2"), host.opens)
        host.deliver("post-3", "uid-1")      // onNewIntent while detail is open
        host.settle("uid-1")
        assertEquals(listOf("post-2", "post-3"), host.opens)
    }

    @Test
    fun emptyOrInvalidIntent_doesNotNavigate() {
        val host = Host()
        host.deliver(null, null)
        host.settle("uid-1")
        assertTrue(host.opens.isEmpty())
        assertEquals(0, host.rejected)
        host.deliver("a/b", "uid-1")
        host.settle("uid-1")
        assertTrue(host.opens.isEmpty())
        assertEquals(1, host.rejected)
    }
}

