package com.example.lostlink.ui.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.lostlink.data.AppNotification
import com.example.lostlink.data.NotificationsRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class NotificationsState(
    val items: List<AppNotification> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
) {
    val unreadCount: Int get() = items.count { !it.read }
}

class NotificationsViewModel(
    private val repository: NotificationsRepository = NotificationsRepository(),
) : ViewModel() {
    private val _state = MutableStateFlow(NotificationsState())
    val state: StateFlow<NotificationsState> = _state.asStateFlow()

    private var boundUid: String? = null
    private var observeJob: Job? = null

    fun bindUser(uid: String?) {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanUid == boundUid && observeJob != null) return
        boundUid = cleanUid
        observeJob?.cancel()
        if (cleanUid == null) {
            _state.value = NotificationsState(items = emptyList(), loading = false, error = null)
            return
        }
        _state.update { it.copy(loading = true, error = null) }
        observeJob = viewModelScope.launch {
            repository.observeNotifications(cleanUid)
                .catch { err ->
                    _state.update {
                        it.copy(
                            loading = false,
                            error = err.localizedMessage ?: "Không tải được danh sách thông báo.",
                        )
                    }
                }
                .collect { items ->
                    _state.value = NotificationsState(
                        items = items,
                        loading = false,
                        error = null,
                    )
                }
        }
    }

    fun markAsRead(notification: AppNotification) {
        val uid = boundUid ?: return
        if (notification.read) return
        _state.update { current ->
            current.copy(items = current.items.map { if (it.id == notification.id) it.copy(read = true) else it })
        }
        viewModelScope.launch {
            runCatching { repository.markAsRead(uid, notification.id) }
        }
    }

    fun markAllAsRead() {
        val uid = boundUid ?: return
        val unreadIds = _state.value.items.filterNot { it.read }.map { it.id }
        if (unreadIds.isEmpty()) return
        _state.update { current ->
            current.copy(items = current.items.map { it.copy(read = true) })
        }
        viewModelScope.launch {
            runCatching { repository.markAllAsRead(uid, unreadIds) }
        }
    }

    fun deleteNotification(notificationId: String) {
        val uid = boundUid ?: return
        _state.update { current ->
            current.copy(items = current.items.filterNot { it.id == notificationId })
        }
        viewModelScope.launch {
            runCatching { repository.deleteNotification(uid, notificationId) }
        }
    }
}
