package com.example.lostlink.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: HomeState,
    onPost: (String) -> Unit,
    onRefresh: () -> Unit,
    onMore: () -> Unit,
    onSignIn: () -> Unit,
    onReport: (Boolean) -> Unit,
    canOpenPosts: Boolean = true,
    reportAvailable: Boolean = true,
    onAccount: (() -> Unit)? = null,
    searchRequest: Int = 0,
    homeRequest: Int = 0,
    resetSearchRequest: Int = 0,
    onSearchActive: (Boolean) -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    onSearchCriteriaChanged: ((String, HomePostFilter, List<String>, List<String>, HomeTimeFilter, Boolean) -> Unit)? = null,
    onSearchRetry: (() -> Unit)? = null,
    onSearchMore: (() -> Unit)? = null,
    onToggleSave: ((HomePost) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    var search by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var filter by rememberSaveable { mutableStateOf(HomePostFilter.ALL) }
    var timeFilter by rememberSaveable { mutableStateOf(HomeTimeFilter.ALL) }
    var categories by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var areas by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var filtersExpanded by rememberSaveable { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    var lastLoadWasMore by rememberSaveable { mutableStateOf(false) }
    var consumedSearchRequest by rememberSaveable { mutableIntStateOf(0) }
    var consumedHomeRequest by rememberSaveable { mutableIntStateOf(0) }
    var consumedResetSearchRequest by rememberSaveable { mutableIntStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val largeText = LocalDensity.current.fontScale > 1.3f
    val timeTick = rememberHomeFilterTime(timeFilter)

    // 1. Kết hợp đồng thời 5 tiêu chí lọc: Loại tin + Danh mục + Khu vực + Thời gian đăng + Từ khóa
    val visible = remember(state.posts, search.text, filter, categories, areas, timeFilter, timeTick) {
        filterLoadedHomePosts(
            posts = state.posts,
            query = search.text,
            filter = filter,
            categories = categories,
            areas = areas,
            timeFilter = timeFilter,
        )
    }

    // 2. Tính toán số lượng bộ lọc đang kích hoạt & trạng thái tìm kiếm/lọc
    val advancedFilterCount = categories.size + areas.size + (if (timeFilter != HomeTimeFilter.ALL) 1 else 0)
    val activeFilterCount = (if (filter != HomePostFilter.ALL) 1 else 0) + advancedFilterCount
    val searching = search.text.isNotBlank() || activeFilterCount > 0
    val remoteSearch = onSearchCriteriaChanged != null && state.search.active
    val displayPosts = if (remoteSearch) state.search.posts else visible

    LaunchedEffect(state.allowed, search.text, filter, categories, areas, timeFilter) {
        if (state.allowed) {
            onSearchCriteriaChanged?.invoke(search.text, filter, categories, areas, timeFilter, false)
        }
    }

    // 3. Đặt lại toàn bộ 5 tiêu chí lọc và từ khóa về mặc định chỉ với 1 chạm
    fun resetFilters() {
        search = TextFieldValue()
        filter = HomePostFilter.ALL
        timeFilter = HomeTimeFilter.ALL
        categories = emptyList()
        areas = emptyList()
        filtersExpanded = false
        lastLoadWasMore = false
        focusManager.clearFocus()
        keyboard?.hide()
    }

    fun refresh() {
        if (!state.loading) {
            lastLoadWasMore = false
            onRefresh()
        }
    }

    fun more() {
        if (!state.loading) {
            lastLoadWasMore = true
            onMore()
        }
    }

    LaunchedEffect(searchRequest, state.allowed) {
        if (searchRequest > consumedSearchRequest && state.allowed) {
            consumedSearchRequest = searchRequest
            withFrameNanos { }
            listState.animateScrollToItem(1)
            withFrameNanos { }
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }

    LaunchedEffect(homeRequest, resetSearchRequest) {
        if (resetSearchRequest > consumedResetSearchRequest) {
            resetFilters()
            consumedResetSearchRequest = resetSearchRequest
        }
        if (homeRequest > consumedHomeRequest) {
            focusManager.clearFocus()
            keyboard?.hide()
            withFrameNanos { }
            listState.animateScrollToItem(0)
            consumedHomeRequest = homeRequest
        }
    }

    LaunchedEffect(searchFocused) { onSearchActive(searchFocused) }

    BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
        val gutter = if (maxWidth >= 600.dp) 32.dp else HomeTokens.Gutter
        val shortWindow = maxHeight < 480.dp && maxWidth >= 480.dp && !largeText
        val deferUnavailableActions = shortWindow && !reportAvailable
        val reportContent: @Composable () -> Unit = {
            Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { onReport(true) },
                    enabled = reportAvailable && state.allowed,
                    contentPadding = PaddingValues(0.dp),
                    modifier = Modifier
                        .heightIn(min = HomeTokens.Target)
                        .testTag("create-post")
                        .semantics { heading() }
                ) {
                    LineIcon(HomeIcon.ADD, LocalContentColor.current, Modifier.size(24.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Đăng tin", style = MaterialTheme.typography.titleMedium)
                }
                BoxWithConstraints {
                    if (largeText || maxWidth < 300.dp) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ReportAction(true, reportAvailable && state.allowed, Modifier.fillMaxWidth(), shortWindow) { onReport(true) }
                            ReportAction(false, reportAvailable && state.allowed, Modifier.fillMaxWidth(), shortWindow) { onReport(false) }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            ReportAction(true, reportAvailable && state.allowed, Modifier.weight(1f), shortWindow) { onReport(true) }
                            ReportAction(false, reportAvailable && state.allowed, Modifier.weight(1f), shortWindow) { onReport(false) }
                        }
                    }
                }
                if (!reportAvailable) {
                    Text(
                        text = "Đăng tin chưa khả dụng",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }
        }

        PullToRefreshBox(
            isRefreshing = state.loading && state.posts.isNotEmpty() && !lastLoadWasMore,
            onRefresh = { refresh() },
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(max = HomeTokens.MaxWidth)
                .fillMaxWidth()
                .align(Alignment.TopCenter),
        ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .testTag("home-list"),
            contentPadding = PaddingValues(horizontal = gutter, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "brand") { HomeHeader(onAccount, largeText) }
            item(key = "search") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .onFocusChanged { searchFocused = it.isFocused }
                            .testTag("home-search"),
                        enabled = state.allowed,
                        singleLine = true,
                        label = { Text("Tìm đồ hoặc khu vực") },
                        placeholder = { Text("Ví nâu, thư viện…") },
                        leadingIcon = { LineIcon(HomeIcon.SEARCH, colors.onSurfaceVariant, Modifier.size(22.dp)) },
                        trailingIcon = if (search.text.isNotEmpty()) {
                            {
                                IconButton(
                                    onClick = { search = TextFieldValue() },
                                    modifier = Modifier
                                        .sizeIn(minWidth = HomeTokens.Target, minHeight = HomeTokens.Target)
                                        .semantics { contentDescription = "Xóa từ khóa tìm kiếm" },
                                ) {
                                    LineIcon(HomeIcon.CLOSE, colors.onSurfaceVariant, Modifier.size(20.dp))
                                }
                            }
                        } else null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            keyboard?.hide()
                            focusManager.clearFocus()
                            if (state.allowed) {
                                onSearchCriteriaChanged?.invoke(search.text, filter, categories, areas, timeFilter, true)
                            }
                        }),
                        textStyle = MaterialTheme.typography.bodyLarge,
                        shape = HomeTokens.CardShape,
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedContainerColor = colors.surface,
                            focusedContainerColor = colors.surface,
                            unfocusedBorderColor = colors.outline,
                            focusedBorderColor = colors.primary,
                            unfocusedLabelColor = colors.onSurfaceVariant,
                            focusedLabelColor = colors.primary,
                            unfocusedPlaceholderColor = colors.onSurfaceVariant,
                            focusedPlaceholderColor = colors.onSurfaceVariant
                        ),
                    )
                    val suggestions = remember(search.text, state.posts, state.search.posts) {
                        suggestHomeSearchChips(search.text, state.search.posts.ifEmpty { state.posts })
                    }
                    if (state.allowed && suggestions.isNotEmpty()) {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth().testTag("search-suggestions"),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(suggestions, key = { it }) { item ->
                                SuggestionChip(
                                    onClick = {
                                        search = TextFieldValue(item, TextRange(item.length))
                                        onSearchCriteriaChanged?.invoke(item, filter, categories, areas, timeFilter, true)
                                    },
                                    label = { Text(item, style = MaterialTheme.typography.labelMedium) }
                                )
                            }
                        }
                    }
                    val modeLabel = if (state.search.searchMode == "HYBRID") "Ngữ nghĩa" else "Từ khóa"
                    val searchBusy = state.search.loading || state.search.loadingMore
                    if (!searchBusy) {
                        Text(
                            text = when {
                                !state.allowed -> "Đăng nhập để tìm và xem tin"
                                remoteSearch -> "Tìm kiếm thông minh ($modeLabel) · ${state.search.posts.size} kết quả"
                                else -> "Phạm vi: ${state.posts.size} tin đã tải${if (state.hasMore) " · Có thể tải thêm" else ""}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.testTag("search-scope")
                        )
                    }
                }
            }
            if (!deferUnavailableActions && !searching) item(key = "report") { reportContent() }
            item(key = "heading") {
                val canResetAll = searching
                val headingLoading = if (remoteSearch) (state.search.loading || state.search.loadingMore) else state.loading
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FeedHeading(
                        searching = searching,
                        count = displayPosts.size,
                        allowed = state.allowed,
                        loading = headingLoading,
                        filter = filter,
                        compact = shortWindow,
                        activeFilterCount = activeFilterCount,
                        advancedFilterCount = advancedFilterCount,
                        filtersExpanded = filtersExpanded,
                        onToggleAdvancedFilters = { filtersExpanded = !filtersExpanded },
                        onRefresh = { if (remoteSearch) onSearchRetry?.invoke() else refresh() },
                        onFilter = { filter = it },
                        onResetFilters = if (canResetAll) (::resetFilters) else null
                    )
                    AnimatedVisibility(visible = !searching || filtersExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            HomeAdvancedFilters(
                                categories = categories,
                                areas = areas,
                                enabled = state.allowed,
                                resultCount = displayPosts.size,
                                onCategories = { categories = it },
                                onAreas = { areas = it },
                                onResetAll = if (canResetAll) (::resetFilters) else null
                            )
                            HomeTimeFilters(timeFilter, state.allowed) { timeFilter = it }
                        }
                    }
                }
            }
            if (!state.allowed) {
                item(key = "auth") {
                    FeedNotice(
                        title = "Cùng tìm lại đồ thất lạc",
                        message = "Đăng nhập bằng tài khoản UTH đã xác minh để xem bài đăng trong cộng đồng.",
                        action = "Đăng nhập",
                        onAction = onSignIn
                    )
                }
            } else if (remoteSearch) {
                if (state.search.loading && !state.search.loadingMore) {
                    item(key = "search-loading") {
                        LoadingNotice(
                            if (state.search.slowLoading) "Máy chủ đang khởi động (cold start), vui lòng đợi thêm giây lát…"
                            else "Đang tìm kiếm…"
                        )
                    }
                }
                if (state.search.error != null) {
                    item(key = "search-error") {
                        FeedNotice(
                            title = if (state.search.posts.isEmpty()) "Chưa tìm kiếm được" else "Chưa tải thêm được kết quả",
                            message = state.search.error,
                            action = "Thử lại",
                            onAction = { onSearchRetry?.invoke() },
                            error = true,
                            enabled = !state.search.loading && !state.search.loadingMore
                        )
                    }
                }
                if (!state.search.loading && !state.search.loadingMore && state.search.error == null && state.search.posts.isEmpty()) {
                    item(key = "search-empty") {
                        FeedNotice(
                            title = "Không tìm thấy tin nào phù hợp",
                            message = "Thử thay đổi từ khóa mô tả hoặc xóa bớt tiêu chí lọc.",
                            action = "Xóa bộ lọc",
                            onAction = ::resetFilters
                        )
                    }
                }
                items(state.search.posts, key = { "search:${it.id}" }, contentType = { "post-card" }) { post ->
                    HomePostCard(
                        post = post,
                        onClick = if (canOpenPosts) ({ onPost(post.id) }) else null,
                        isSaved = post.id in state.savedPostIds,
                        isSavePending = post.id in state.pendingSavePostIds,
                        onToggleSave = if (onToggleSave != null && state.allowed) {
                            { onToggleSave(post) }
                        } else null,
                        modifier = Modifier.animateItem(),
                    )
                }
                if (state.search.hasMore) {
                    item(key = "search-more") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (state.search.loadingMore && state.search.slowLoading) {
                                Text(
                                    text = "Máy chủ đang phản hồi chậm, vui lòng đợi thêm giây lát…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = { onSearchMore?.invoke() },
                                enabled = !state.search.loading && !state.search.loadingMore,
                                shape = HomeTokens.ImageShape,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("load-more-search")
                            ) {
                                if (state.search.loadingMore) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(if (state.search.loadingMore) "Đang tải thêm…" else "Xem thêm kết quả")
                            }
                        }
                    }
                }
            } else {
                if (state.loading && state.posts.isEmpty()) {
                    item(key = "loading") {
                        LoadingNotice("Đang tải tin…")
                    }
                }
                if (state.loading && state.posts.isNotEmpty() && !lastLoadWasMore) {
                    item(key = "refreshing") {
                        LoadingNotice("Đang cập nhật. Các tin bên dưới đã tải trước đó.")
                    }
                }
                if (state.error != null) {
                    item(key = "error") {
                        FeedNotice(
                            title = if (state.posts.isEmpty()) "Chưa tải được tin" else "Chưa cập nhật được danh sách",
                            message = if (state.posts.isEmpty()) state.error else "${state.error}\nBạn đang xem các tin đã tải trước đó.",
                            action = "Thử lại",
                            onAction = { if (lastLoadWasMore && state.hasMore) more() else refresh() },
                            error = true,
                            enabled = !state.loading
                        )
                    }
                }
                if (!state.loading && state.error == null && state.posts.isEmpty() && !state.hasMore) {
                    item(key = "empty") {
                        FeedNotice(
                            title = "Chưa có tin",
                            message = "Khi có bài đăng mới, bạn sẽ thấy ở đây.",
                            action = "Đăng tin",
                            onAction = { onReport(true) },
                            enabled = reportAvailable
                        )
                    }
                }
                // 4. Empty State chuẩn câu chữ ST29 khi không có tin nào khớp bộ lọc trong các tin đã tải
                if (!state.loading && state.error == null && state.posts.isNotEmpty() && visible.isEmpty()) {
                    item(key = "no-match") {
                        FeedNotice(
                            title = "Không tìm thấy tin nào phù hợp với bộ lọc",
                            message = "Không có kết quả trong ${state.posts.size} tin đã tải. Thử thay đổi từ khóa hoặc xóa bớt tiêu chí lọc.",
                            action = "Xóa bộ lọc",
                            onAction = ::resetFilters
                        )
                    }
                }
                items(visible, key = { "post:${it.id}" }, contentType = { "post-card" }) { post ->
                    HomePostCard(
                        post = post,
                        onClick = if (canOpenPosts) ({ onPost(post.id) }) else null,
                        isSaved = post.id in state.savedPostIds,
                        isSavePending = post.id in state.pendingSavePostIds,
                        onToggleSave = if (onToggleSave != null && state.allowed) {
                            { onToggleSave(post) }
                        } else null,
                        modifier = Modifier.animateItem(),
                    )
                }
                if (state.posts.isNotEmpty() || state.hasMore) {
                    item(key = "pagination") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (state.hasMore) {
                                Text(
                                    text = "Đã tải ${state.posts.size} tin · Còn tin để xem",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = ::more,
                                    enabled = !state.loading && state.error == null,
                                    shape = HomeTokens.ImageShape,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("load-more")
                                ) {
                                    if (state.loading && lastLoadWasMore) {
                                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Text(
                                        if (state.loading && lastLoadWasMore) "Đang tải thêm…"
                                        else if (searching) "Tải thêm tin để tìm tiếp"
                                        else "Xem thêm tin"
                                    )
                                }
                            } else if (!state.loading && state.error == null) {
                                Text(
                                    text = "Bạn đã xem hết các tin đã tải",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
            if (deferUnavailableActions) item(key = "report") { reportContent() }
            item(key = "tip") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    LineIcon(HomeIcon.CHECK, colors.primary, Modifier.size(20.dp))
                    Text(
                        text = "Mẹo nhỏ: thêm đặc điểm riêng của món đồ để mọi người dễ nhận ra hơn.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant
                    )
                }
            }
        }
        }
    }
}

@Composable
private fun HomeHeader(onAccount: (() -> Unit)?, largeText: Boolean) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier.size(44.dp).background(colors.primary, HomeTokens.ImageShape),
                contentAlignment = Alignment.Center
            ) {
                LineIcon(HomeIcon.LINK, colors.onPrimary, Modifier.size(25.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = "LostLink",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = "Cùng nhau tìm lại đồ",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant
                )
            }
            if (onAccount != null && !largeText) {
                IconButton(
                    onClick = onAccount,
                    modifier = Modifier
                        .size(HomeTokens.Target)
                        .background(colors.primaryContainer, CircleShape)
                        .semantics { contentDescription = "Mở tài khoản" }
                ) {
                    LineIcon(HomeIcon.PERSON, colors.onPrimaryContainer, Modifier.size(22.dp))
                }
            }
        }
        if (onAccount != null && largeText) {
            TextButton(
                onClick = onAccount,
                modifier = Modifier
                    .align(Alignment.End)
                    .heightIn(min = HomeTokens.Target)
                    .semantics { contentDescription = "Mở tài khoản" }
            ) {
                LineIcon(HomeIcon.PERSON, colors.primary, Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text("Tài khoản")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedHeading(
    searching: Boolean,
    count: Int,
    allowed: Boolean,
    loading: Boolean,
    filter: HomePostFilter,
    compact: Boolean,
    activeFilterCount: Int = 0,
    advancedFilterCount: Int = 0,
    filtersExpanded: Boolean = false,
    onToggleAdvancedFilters: () -> Unit = {},
    onRefresh: () -> Unit,
    onFilter: (HomePostFilter) -> Unit,
    onResetFilters: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val copy: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = if (compact) {
                        if (searching) "Kết quả" else "Tin mới"
                    } else {
                        if (searching) "Tin phù hợp" else "Tin mới đăng"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                if (activeFilterCount > 0) {
                    Badge(
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                        modifier = Modifier
                            .testTag("filter-badge")
                            .semantics { contentDescription = "Đang áp dụng $activeFilterCount bộ lọc" }
                    ) {
                        Text(
                            text = "Bộ lọc ($activeFilterCount)",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            Text(
                text = if (loading && searching) {
                    "Đang tìm kiếm…"
                } else if (compact) {
                    "$count tin"
                } else if (searching) {
                    "$count kết quả phù hợp"
                } else {
                    "Sắp xếp theo thời điểm đăng"
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = if (compact) 4.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(Modifier.weight(1f)) { copy() }
            if (onResetFilters != null) {
                if (compact) {
                    IconButton(
                        onClick = onResetFilters,
                        modifier = Modifier
                            .size(HomeTokens.Target)
                            .testTag("reset-all-filters")
                            .semantics { contentDescription = "Xóa toàn bộ bộ lọc" }
                    ) {
                        LineIcon(HomeIcon.CLOSE, colors.error, Modifier.size(20.dp))
                    }
                } else {
                    TextButton(
                        onClick = onResetFilters,
                        modifier = Modifier
                            .heightIn(min = HomeTokens.Target)
                            .testTag("reset-all-filters")
                    ) {
                        LineIcon(HomeIcon.CLOSE, colors.error, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Xóa", color = colors.error)
                    }
                }
            }
            if (compact) {
                IconButton(
                    onClick = onRefresh,
                    enabled = allowed && !loading,
                    modifier = Modifier
                        .size(HomeTokens.Target)
                        .testTag("refresh-feed")
                        .semantics { contentDescription = "Làm mới danh sách" }
                ) {
                    LineIcon(HomeIcon.REFRESH, colors.primary, Modifier.size(22.dp))
                }
            } else {
                TextButton(
                    onClick = onRefresh,
                    enabled = allowed && !loading,
                    modifier = Modifier
                        .heightIn(min = HomeTokens.Target)
                        .testTag("refresh-feed")
                ) {
                    LineIcon(HomeIcon.REFRESH, if (loading) colors.onSurfaceVariant else colors.primary, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Làm mới")
                }
            }
        }
        HomeFilters(
            filter = filter,
            enabled = allowed,
            searching = searching,
            advancedFilterCount = advancedFilterCount,
            filtersExpanded = filtersExpanded,
            onToggleAdvancedFilters = onToggleAdvancedFilters,
            onFilter = onFilter
        )
    }
}

@Composable
private fun HomeFilters(
    filter: HomePostFilter,
    enabled: Boolean,
    searching: Boolean,
    advancedFilterCount: Int,
    filtersExpanded: Boolean,
    onToggleAdvancedFilters: () -> Unit,
    onFilter: (HomePostFilter) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    LazyRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(HomePostFilter.entries, key = { it.name }) { candidate ->
            FilterChip(
                selected = filter == candidate,
                onClick = { onFilter(candidate) },
                enabled = enabled,
                modifier = Modifier
                    .heightIn(min = HomeTokens.Target)
                    .testTag("filter-${candidate.name}")
                    .semantics { role = Role.RadioButton },
                label = { Text(candidate.label, style = MaterialTheme.typography.labelLarge) },
                leadingIcon = if (filter == candidate) {
                    { LineIcon(HomeIcon.CHECK, colors.onPrimaryContainer, Modifier.size(16.dp)) }
                } else null,
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = colors.primaryContainer,
                    selectedLabelColor = colors.onPrimaryContainer,
                    labelColor = colors.onSurfaceVariant
                )
            )
        }
        if (searching) {
            item(key = "toggle-advanced-filters") {
                val label = if (advancedFilterCount > 0) "Bộ lọc ($advancedFilterCount)" else "Bộ lọc"
                FilterChip(
                    selected = filtersExpanded || advancedFilterCount > 0,
                    onClick = onToggleAdvancedFilters,
                    enabled = enabled,
                    modifier = Modifier
                        .heightIn(min = HomeTokens.Target)
                        .testTag("toggle-advanced-filters"),
                    label = { Text(label, style = MaterialTheme.typography.labelLarge) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = colors.primaryContainer,
                        selectedLabelColor = colors.onPrimaryContainer,
                        labelColor = colors.onSurfaceVariant
                    )
                )
            }
        }
    }
}

@Composable
private fun ReportAction(lost: Boolean, enabled: Boolean, modifier: Modifier, compact: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .heightIn(min = if (compact) 56.dp else 88.dp)
            .testTag(if (lost) "report-lost" else "report-found"),
        shape = HomeTokens.CardShape,
        color = if (!enabled) colors.surfaceContainer else if (lost) colors.primary else colors.secondaryContainer,
        contentColor = if (!enabled) colors.onSurfaceVariant else if (lost) colors.onPrimary else colors.onSecondaryContainer
    ) {
        Row(
            modifier = Modifier.padding(if (compact) 12.dp else 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LineIcon(if (lost) HomeIcon.BOX else HomeIcon.SCAN, LocalContentColor.current, Modifier.size(24.dp))
            Text(if (lost) "Báo mất đồ" else "Báo nhặt được", style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun LoadingNotice(message: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 20.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
