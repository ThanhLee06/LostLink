package com.example.lostlink.notification

import com.example.lostlink.ui.detail.isValidPostId

/** A navigation request produced by tapping a notification. */
data class DeepLinkRequest(val postId: String, val targetUid: String? = null)

/** Result of reading the notification Intent extras. */
sealed interface DeepLinkParse {
    /** Intent carries no deep link (normal launcher start). */
    data object None : DeepLinkParse

    /** postId present but unusable (blank / malformed). */
    data object Invalid : DeepLinkParse

    data class Valid(val request: DeepLinkRequest) : DeepLinkParse
}

/** What to do with a pending request given the current signed-in account. */
sealed interface DeepLinkDecision {
    data class Open(val postId: String) : DeepLinkDecision

    /** No valid UTH-verified session yet: keep the request pending until login. */
    data object WaitForLogin : DeepLinkDecision

    /** Notification belongs to another account: drop it, never open. */
    data object WrongAccount : DeepLinkDecision
}

object NotificationDeepLink {
    const val EXTRA_TARGET_UID = "com.example.lostlink.TARGET_UID"

    fun parse(rawPostId: String?, rawTargetUid: String?): DeepLinkParse {
        if (rawPostId == null) return DeepLinkParse.None
        val postId = rawPostId.trim()
        if (!isValidPostId(postId)) return DeepLinkParse.Invalid
        val targetUid = rawTargetUid?.trim()?.takeIf { it.isNotEmpty() }
        return DeepLinkParse.Valid(DeepLinkRequest(postId, targetUid))
    }

    /**
     * [activeUid] must already be the verified @ut.edu.vn account id (null when logged out
     * or not verified), as produced by `FirebaseAccountRepository.isUserLoggedInAndVerified`.
     */
    fun decide(request: DeepLinkRequest, activeUid: String?): DeepLinkDecision {
        val uid = activeUid?.trim().orEmpty()
        if (uid.isEmpty()) return DeepLinkDecision.WaitForLogin
        val target = request.targetUid
        if (target != null && target != uid) return DeepLinkDecision.WrongAccount
        return DeepLinkDecision.Open(request.postId)
    }
}

