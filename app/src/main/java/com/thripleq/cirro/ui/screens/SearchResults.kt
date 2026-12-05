package com.thripleq.cirro.ui.screens

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.thripleq.cirro.ui.components.ArtistAvatarSize
import com.thripleq.cirro.ui.components.CirroArt
import com.thripleq.cirro.ui.components.CirroEmptyState
import com.thripleq.cirro.ui.components.CirroErrorState
import com.thripleq.cirro.ui.components.CirroLoadMoreFailed
import com.thripleq.cirro.ui.components.CirroLoadMoreIndicator
import com.thripleq.cirro.ui.components.CirroMediaRow
import com.thripleq.cirro.ui.components.rememberPayTags
import com.thripleq.cirro.ui.components.SharedKeys
import com.thripleq.cirro.ui.menu.rememberTrackMenuOpener
import com.thripleq.cirro.ui.search.SearchTab
import com.thripleq.cirro.ui.search.SearchUiState
import com.thripleq.cirro.ui.theme.Motion
import com.thripleq.cirro.ui.theme.CirroShape

/* ── 结果页：分类页签 + 列表 ─────────────────────────────── */

private val TAB_LABELS = listOf(
    SearchTab.SONGS to "单曲",
    SearchTab.PLAYLISTS to "歌单",
    SearchTab.RADIOS to "播客",
    SearchTab.ALBUMS to "专辑",
    SearchTab.ARTISTS to "歌手",
)

/**
 * 带「点击起点矩形」的媒体行：打开详情页时要拿到这一行的窗口矩形，做「从被点的卡片
 * 长出来」的浮现动画。四个 tab 本来各抄一遍 `rect + onGloballyPositioned`，细节一旦
 * 走样，动画起点就会跳。这里只收拢矩形这件事，其余样式仍透传给 [CirroMediaRow]
 * 的默认值 —— 默认值为空时代入与 [CirroMediaRow] 相同的那一份，避免两处漂移。
 */
@Composable
private fun RectMediaRow(
    title: String,
    coverUrl: String?,
    onClick: (Rect) -> Unit,
    subtitle: String? = null,
    coverShape: Shape? = null,
    coverRequestSize: Int? = null,
    coverModifier: Modifier = Modifier,
) {
    var rect by remember { mutableStateOf(Rect.Zero) }
    CirroMediaRow(
        title = title,
        subtitle = subtitle,
        coverUrl = coverUrl,
        coverShape = coverShape ?: CirroShape.Chip,
        coverRequestSize = coverRequestSize ?: CirroArt.RequestRow,
        coverModifier = coverModifier,
        onClick = { onClick(rect) },
        modifier = Modifier.onGloballyPositioned { rect = it.boundsInWindow() },
    )
}

@Composable
internal fun ResultsContent(
    state: SearchUiState,
    bottomPadding: Dp,
    onTab: (SearchTab) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onPlayTrack: (Int) -> Unit,
    onOpenTracks: (String, String, String, Rect) -> Unit,
    onOpenArtist: (String, String, String, Rect) -> Unit,
    onOpenRadio: (String, String, Rect) -> Unit,
    shared: SharedTransitionScope?,
    avScope: AnimatedVisibilityScope?,
) {
    Column(Modifier.fillMaxSize()) {
        TabStrip(state.tab, onTab)
        val listState = rememberLazyListState()
        // 只在「新查询 / 切页签」时回到顶部。
        //
        // 不能写成 `LaunchedEffect(state.tab, state.active) { scrollToItem(0) }`：从歌手页返回时
        // Search 目的地的组合被重建，LaunchedEffect 会**重新启动**（即便 key 没变），于是列表被
        // 滚回顶部——就是「点开歌手主页返回后列表回到开头」。用可保存的 key 记住上次已经复位过的
        // 状态：返回时恢复的 key 相同 → 不再复位；新查询/切页签 key 变了 → 才复位。
        var lastResetKey by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(state.tab, state.active) {
            val key = "${state.active}\u0000${state.tab}"
            if (key != lastResetKey) {
                lastResetKey = key
                listState.scrollToItem(0)
            }
        }

        val empty = !state.loading && isTabEmpty(state)
        when {
            state.loading -> SearchSkeleton()
            // 错误必须给出路：错误态可点重试（与播客/评论/歌手/曲目页同一交互语言）。
            empty -> if (state.error) {
                CirroErrorState(text = "搜索失败，点此重试", onRetry = onRetry)
            } else {
                CirroEmptyState("没有找到相关内容")
            }
            else -> {
                LoadMoreWatcher(listState, onLoadMore)
                ResultList(
                    state = state,
                    listState = listState,
                    bottomPadding = bottomPadding,
                    onLoadMore = onLoadMore,
                    onPlayTrack = onPlayTrack,
                    onOpenTracks = onOpenTracks,
                    onOpenArtist = onOpenArtist,
                    onOpenRadio = onOpenRadio,
                    shared = shared,
                    avScope = avScope,
                )
            }
        }
    }
}

/** 分类页签：M3 胶囊选中款（与 dock 导航同一语言）——选中块铺 `secondaryContainer`。 */
@Composable
private fun TabStrip(selected: SearchTab, onSelect: (SearchTab) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TAB_LABELS.forEach { (tab, label) ->
            val active = tab == selected
            val bg by animateColorAsState(
                targetValue = if (active) scheme.secondaryContainer else Color.Transparent,
                animationSpec = tween(Motion.MicroMs, easing = Motion.Standard),
                label = "tabBg",
            )
            val fg by animateColorAsState(
                targetValue = if (active) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                animationSpec = tween(Motion.MicroMs, easing = Motion.Standard),
                label = "tabFg",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(CirroShape.Capsule)
                    .background(bg)
                    .clickable { onSelect(tab) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    color = fg,
                )
            }
        }
    }
}

@Composable
private fun ResultList(
    state: SearchUiState,
    listState: LazyListState,
    bottomPadding: Dp,
    onLoadMore: () -> Unit,
    onPlayTrack: (Int) -> Unit,
    onOpenTracks: (String, String, String, Rect) -> Unit,
    onOpenArtist: (String, String, String, Rect) -> Unit,
    onOpenRadio: (String, String, Rect) -> Unit,
    shared: SharedTransitionScope?,
    avScope: AnimatedVisibilityScope?,
) {
    // 曲目行的 ⋮ 走全站共用的那一份菜单（见 [rememberTrackMenuOpener]）。
    val openTrackMenu = rememberTrackMenuOpener()
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 4.dp, bottom = bottomPadding),
    ) {
        when (state.tab) {
            SearchTab.SONGS -> itemsIndexed(
                state.songs,
                key = { _, t -> "s_${t.id}" },
                contentType = { _, _ -> "song" },
            ) { index, track ->
                val sub = listOf(track.artist, track.albumName)
                    .filter { it.isNotBlank() }
                    .joinToString(" - ")
                CirroMediaRow(
                    title = track.name,
                    subtitle = sub.ifBlank { null },
                    coverUrl = track.artworkUrl,
                    payTags = rememberPayTags(track),
                    onClick = { onPlayTrack(index) },
                    trailing = {
                        // 与列表页的曲目行同一个 ⋮：单曲级动作全站共用一份实现
                        // （下一首播放 / 喜欢 / 评论 / 分享），见 [openTrackMenu]。
                        IconButton(onClick = { openTrackMenu(track) }) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription = "更多",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
            }

            SearchTab.PLAYLISTS -> itemsIndexed(
                state.playlists,
                key = { _, p -> "p_${p.id}" },
                contentType = { _, _ -> "playlist" },
            ) { _, p ->
                RectMediaRow(
                    title = p.name,
                    subtitle = mediaSubtitle(
                        "${p.trackCount}首",
                        p.creator,
                        p.playCount,
                    ),
                    coverUrl = p.coverUrl,
                    onClick = { rect -> onOpenTracks("playlist", p.id, p.name, rect) },
                )
            }

            SearchTab.RADIOS -> itemsIndexed(
                state.radios,
                key = { _, r -> "r_${r.id}" },
                contentType = { _, _ -> "radio" },
            ) { _, r ->
                RectMediaRow(
                    title = r.name,
                    subtitle = mediaSubtitle("${r.programCount}个声音", r.djName, r.playCount),
                    coverUrl = r.coverUrl,
                    onClick = { rect -> onOpenRadio(r.id, r.name, rect) },
                )
            }

            SearchTab.ALBUMS -> itemsIndexed(
                state.albums,
                key = { _, a -> "a_${a.id}" },
                contentType = { _, _ -> "album" },
            ) { _, a ->
                RectMediaRow(
                    title = a.name,
                    subtitle = albumSubtitle(a),
                    coverUrl = a.coverUrl,
                    onClick = { rect -> onOpenTracks("album", a.id, a.name, rect) },
                )
            }

            SearchTab.ARTISTS -> itemsIndexed(
                state.artists,
                key = { _, a -> "ar_${a.id}" },
                contentType = { _, _ -> "artist" },
            ) { _, a ->
                val coverModifier = if (shared != null && avScope != null) {
                    with(shared) {
                        Modifier.sharedElement(
                            rememberSharedContentState(key = SharedKeys.artistAvatar(a.id)),
                            animatedVisibilityScope = avScope,
                            // 共享元素位移用 Emphasized 族（与壳动画同族——"同一个物体在动"），
                            // 默认弹簧尾巴过长、跨页拖沓。见 Motion.sharedBoundsSpec。
                            boundsTransform = { _, _ -> Motion.sharedBoundsSpec() },
                        )
                    }
                } else {
                    Modifier
                }
                RectMediaRow(
                    title = a.name,
                    coverUrl = a.avatarUrl,
                    coverShape = CircleShape,
                    // 与歌手页头像同尺寸请求 → 共享 morph 命中同一张缓存图，不中途重解码。
                    coverRequestSize = ArtistAvatarSize,
                    coverModifier = coverModifier,
                    onClick = { rect -> onOpenArtist(a.id, a.name, a.avatarUrl.orEmpty(), rect) },
                )
            }
        }

        if (state.loadingMore) {
            item(key = "loading_more") { CirroLoadMoreIndicator() }
        } else if (state.loadMoreFailed) {
            item(key = "load_more_failed") { CirroLoadMoreFailed(onRetry = onLoadMore) }
        }
    }
}

@Composable
private fun LoadMoreWatcher(listState: LazyListState, onLoadMore: () -> Unit) {
    val shouldLoad by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf false
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }
    }
    LaunchedEffect(shouldLoad) { if (shouldLoad) onLoadMore() }
}
