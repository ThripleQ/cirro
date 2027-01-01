package com.thripleq.cirro.core.net

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把 Cirro 既有的 [NeteaseOp] 调用翻译成开放平台 OpenAPI 调用，再把 OpenAPI 的返回
 * 拼回经典接口的 JSON 结构。仓库层与 UI 不需要知道底层是哪套 API 方案。
 *
 * 覆盖范围以个人开发者在控制台可用的接口为准：歌单/专辑/歌曲/歌词（含逐字）/搜索/
 * 红心/资料与会员/已购单曲与专辑/排行榜/歌手详情与作品/专辑与歌单收藏/推荐歌单/
 * 雷达歌单/每日推荐/私人漫游/相似歌曲/曲风与标签歌单/评论等。未获授权的功能
 * （电台详情、评论点赞等）返回明确失败或空结果，不崩。
 */
@Singleton
class OpenApiBridge @Inject constructor(
    private val client: OpenApiClient,
    @ApplicationContext private val context: Context,
) {

    private val songCache = object : LinkedHashMap<String, JSONObject>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?) = size > 4000
    }

    private data class CachedPlaylist(val at: Long, val songs: List<JSONObject>)
    private val playlistSongsCache = ConcurrentHashMap<String, CachedPlaylist>()

    @Volatile private var radarCache: Pair<Long, JSONArray>? = null
    @Volatile private var dailyCache: Pair<Long, JSONArray>? = null
    @Volatile private var recommendCache: Pair<Long, JSONArray>? = null
    @Volatile private var tagCache: Pair<Long, JSONArray>? = null

    /** 歌曲/搜索里顺带见到的艺人资料（id/name/picUrl），用于拼歌手页头部。 */
    private val artistMeta = ConcurrentHashMap<String, JSONObject>()

    /** OpenAPI 曲风标签 id → 名称；stylePlaylists/styleSongs 用标签名调用对应接口。 */
    private val tagNames = ConcurrentHashMap<String, String>()

    /** 退出登录/切换方案或凭据后清掉与账号相关的内存缓存。 */
    fun clearCaches() {
        synchronized(songCache) { songCache.clear() }
        playlistSongsCache.clear()
        artistMeta.clear()
        tagNames.clear()
        radarCache = null
        dailyCache = null
        recommendCache = null
        tagCache = null
    }

    fun handle(op: Int, args: Array<out String>): ApiResult {
        if (!client.isConfigured()) {
            val code = if (op == NeteaseOp.USER_ACCOUNT) 301 else 401
            return fail(code, "请先在设置中填写开放平台凭据")
        }
        return when (op) {
            NeteaseOp.SEARCH -> search(args)
            NeteaseOp.RECOMMEND_RESOURCE -> radarPlaylists()
            NeteaseOp.SONG_URL_V1 -> songUrl(args)
            NeteaseOp.SONG_PURCHASED -> songPurchased(args)
            NeteaseOp.ALBUM_PURCHASED -> albumPurchased(args)
            NeteaseOp.ALBUM_DETAIL -> albumDetail(args.getOrElse(0) { "" })
            NeteaseOp.SONG_DETAIL -> songDetail(args.getOrElse(0) { "" })
            NeteaseOp.PLAYLIST_DETAIL -> playlistDetail(args)
            NeteaseOp.USER_PLAYLIST -> userPlaylists()
            NeteaseOp.LYRIC -> lyric(args.getOrElse(0) { "" })
            NeteaseOp.TOPLIST_DETAIL -> topList()
            NeteaseOp.RECOMMEND_SONGS -> dailySongs()
            NeteaseOp.RECOMMEND_PLAYLISTS -> recommendPlaylists(args)
            NeteaseOp.USER_ACCOUNT -> account()
            NeteaseOp.LIKE_LIST -> likeList()
            NeteaseOp.PLAYLIST_SUBSCRIBE -> subscribePlaylist(args)
            NeteaseOp.ALBUM_SUBSCRIBE -> subscribeAlbum(args)
            NeteaseOp.COMMENT_LIKE -> fail(400, "当前 API 方案（开放平台个人应用）不支持评论点赞")
            NeteaseOp.ARTIST_SONGS -> artistSongs(args)
            NeteaseOp.ARTIST_DETAIL -> artistDetail(args.getOrElse(0) { "" })
            NeteaseOp.ARTIST_ALBUMS -> artistAlbums(args)
            NeteaseOp.ARTIST_DESC -> artistDesc(args.getOrElse(0) { "" })
            NeteaseOp.RADIO_DETAIL, NeteaseOp.RADIO_PROGRAMS ->
                fail(404, "当前 API 方案（开放平台个人应用）不支持该功能")
            NeteaseOp.COMMENTS -> comments(args, hot = false)
            NeteaseOp.COMMENTS_HOT -> comments(args, hot = true)
            NeteaseOp.DRAGON_BALL -> okJson { put("data", JSONArray()) }
            NeteaseOp.STYLE_LIST -> styleList()
            NeteaseOp.STYLE_SONG -> styleSongs(args)
            NeteaseOp.STYLE_PLAYLIST -> stylePlaylists(args)
            NeteaseOp.RADIO -> radioSongs()
            NeteaseOp.PLAYLIST_CATALOGUE -> catalogue()
            NeteaseOp.PLAYLIST_LIST -> playlistList(args)
            NeteaseOp.HOME_BLOCK_PAGE -> homeBlockPage(args)
            NeteaseOp.SIMI_ARTIST -> simiArtist(args.getOrElse(0) { "" })
            NeteaseOp.SONG_LIKE -> songLike(args)
            NeteaseOp.ALBUM_SUBLIST -> albumSublist(args)
            NeteaseOp.SIMI_SONG -> simiSong(args.getOrElse(0) { "" })
            NeteaseOp.SCROBBLE -> scrobble(args)
            else -> fail(404, "当前 API 方案不支持该功能")
        }
    }

    // ── 搜索结果 ───────────────────────────────────────────────

    private fun search(args: Array<out String>): ApiResult {
        val keyword = args.getOrElse(0) { "" }.trim()
        if (keyword.isEmpty()) return okJson { put("result", JSONObject()) }
        val type = args.getOrElse(1) { "1" }
        val limit = args.getOrElse(2) { "30" }.toIntOrNull()?.coerceIn(1, 300) ?: 30
        val offset = args.getOrElse(3) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        return when (type) {
            "1" -> {
                val resp = client.call(
                    PATH_SEARCH_SONG,
                    JSONObject().put("keyword", keyword).put("limit", limit).put("offset", offset),
                    OpenApiClient.Auth.OPTIONAL,
                )
                if (!resp.ok) return mapError(resp)
                val data = resp.dataObject()
                val records = data?.optJSONArray("records") ?: JSONArray()
                val root = JSONObject().put("code", 200)
                val result = JSONObject()
                    .put("songs", toLegacySongs(records))
                    .put("songCount", longOf(data, "recordCount", records.length().toLong()))
                root.put("result", result)
                return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
            "10" -> {
                val resp = client.call(
                    PATH_SEARCH_ALBUM,
                    JSONObject().put("keyword", keyword).put("limit", limit).put("offset", offset),
                    OpenApiClient.Auth.OPTIONAL,
                )
                if (!resp.ok) return mapError(resp)
                val records = resp.dataObject()?.optJSONArray("records") ?: JSONArray()
                val albums = JSONArray()
                for (i in 0 until records.length()) {
                    legacyAlbum(records.optJSONObject(i))?.let { albums.put(it) }
                }
                val root = JSONObject().put("code", 200)
                root.put(
                    "result",
                    JSONObject()
                        .put("albums", albums)
                        .put("albumCount", longOf(resp.dataObject(), "recordCount", records.length().toLong())),
                )
                return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
            "1000" -> {
                val resp = client.call(
                    PATH_SEARCH_PLAYLIST,
                    JSONObject().put("keyword", keyword).put("limit", limit).put("offset", offset),
                    OpenApiClient.Auth.OPTIONAL,
                )
                if (!resp.ok) return mapError(resp)
                val records = resp.dataObject()?.optJSONArray("records") ?: JSONArray()
                val playlists = JSONArray()
                for (i in 0 until records.length()) {
                    legacyPlaylist(records.optJSONObject(i))?.let { playlists.put(it) }
                }
                val root = JSONObject().put("code", 200)
                root.put(
                    "result",
                    JSONObject()
                        .put("playlists", playlists)
                        .put("playlistCount", longOf(resp.dataObject(), "recordCount", records.length().toLong())),
                )
                return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
            "100" -> {
                val resp = client.call(
                    PATH_SEARCH_ARTIST,
                    JSONObject()
                        .put("keyword", keyword)
                        .put("limit", limit)
                        .put("offset", offset)
                        .put("identityFlag", false)
                        .put("subCountFlag", false),
                    OpenApiClient.Auth.OPTIONAL,
                )
                if (!resp.ok) return mapError(resp)
                val data = resp.dataObject()
                val records = data?.optJSONArray("records") ?: JSONArray()
                val artists = JSONArray()
                for (i in 0 until records.length()) {
                    val o = records.optJSONObject(i) ?: continue
                    val id = idOf(o, "id")
                    if (id.isEmpty()) continue
                    val name = strOf(o, "name")
                    val pic = strOf(o, "coverImgUrl")
                        .ifBlank { strOf(o, "picUrl") }
                        .ifBlank { strOf(o, "avatarUrl") }
                    val alias = JSONArray()
                    strOf(o, "transName").takeIf { it.isNotEmpty() }?.let { alias.put(it) }
                    val artist = JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("picUrl", pic)
                        .put("albumSize", longOf(o, "albumSize", 0L))
                        .put("musicSize", longOf(o, "musicSize", 0L))
                        .put("alias", alias)
                    artists.put(artist)
                    rememberArtist(id, name, pic)
                }
                val count = longOf(data, "recordCount", artists.length().toLong())
                val root = JSONObject().put("code", 200)
                root.put("result", JSONObject().put("artists", artists).put("artistCount", count))
                return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
            else -> {
                val root = JSONObject().put("code", 200)
                root.put("result", JSONObject().put("djRadios", JSONArray()))
                ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
        }
    }

    // ── 账号 / 我的 ────────────────────────────────────────────

    private fun account(): ApiResult {
        if (!client.isUserLoggedIn()) return fail(301, "未登录")
        val resp = client.call(PATH_PROFILE, JSONObject(), OpenApiClient.Auth.USER)
        if (resp.code == 301 || resp.code == 1406 || resp.code == 1407 || resp.code == 1408) {
            return fail(301, "未登录")
        }
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject() ?: return fail(301, "未登录")
        val pid = idOf(data, "id")
        val uid = stableNumericId(pid)
        val nickname = strOf(data, "nickname")
        val avatar = strOf(data, "avatarUrl")
        val vipType = openApiVipType(data)
        val root = JSONObject().put("code", 200)
        root.put(
            "account",
            JSONObject()
                .put("id", uid)
                .put("userName", nickname.ifBlank { "网易云用户" }),
        )
        root.put(
            "profile",
            JSONObject()
                .put("userId", uid)
                .put("nickname", nickname.ifBlank { "网易云用户" })
                .put("avatarUrl", avatar)
                .put("vipType", vipType),
        )
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun userPlaylists(): ApiResult {
        val (created, createdErr) = fetchAllRecords(PATH_PLAYLIST_CREATED)
        if (created == null) return mapError(createdErr!!)
        val (subed, subedErr) = fetchAllRecords(PATH_PLAYLIST_SUBED)
        if (subed == null) return mapError(subedErr!!)
        val playlists = JSONArray()
        for (i in 0 until created.length()) {
            legacyPlaylist(created.optJSONObject(i), subscribedOverride = false)?.let { playlists.put(it) }
        }
        for (i in 0 until subed.length()) {
            legacyPlaylist(subed.optJSONObject(i), subscribedOverride = true)?.let { playlists.put(it) }
        }
        val root = JSONObject().put("code", 200).put("playlist", playlists)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * 已购单曲：`/openapi/music/basic/song/paid/get`。
     * 仓库层（我的页 / 已购徽标镜像）按经典接口形状读取 `data.list[].songId/id`，
     * 这里把 OpenAPI 歌曲对象补齐成旧购买记录字段（songId/artistName/picUrl/albumId）。
     */
    private fun songPurchased(args: Array<out String>): ApiResult {
        if (!client.isUserLoggedIn()) return fail(301, "未登录")
        val limit = args.getOrElse(0) { "100" }.toIntOrNull()?.coerceIn(1, 500) ?: 100
        val offset = args.getOrElse(1) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val resp = client.call(
            PATH_SONG_PAID,
            JSONObject().put("offset", offset).put("limit", limit),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject()
        val records = data?.optJSONArray("records") ?: JSONArray()
        val list = JSONArray()
        for (i in 0 until records.length()) {
            val raw = records.optJSONObject(i) ?: continue
            val legacy = legacySong(raw) ?: continue
            val id = legacy.optString("id")
            val al = legacy.optJSONObject("al")
            val ar = legacy.optJSONArray("ar")
            val joinedArtist = buildString {
                if (ar != null) for (j in 0 until ar.length()) {
                    val name = ar.optJSONObject(j)?.optString("name").orEmpty()
                    if (name.isNotBlank()) {
                        if (isNotEmpty()) append('/')
                        append(name)
                    }
                }
            }
            legacy.put("songId", id)
            legacy.put("artistName", strOf(raw, "artistName").ifBlank { joinedArtist })
            legacy.put("picUrl", al?.optString("picUrl").orEmpty())
            legacy.put("albumName", al?.optString("name").orEmpty())
            legacy.put("albumId", al?.optString("id").orEmpty())
            list.put(legacy)
        }
        val total = longOf(data, "recordCount", list.length().toLong())
        val root = JSONObject().put("code", 200).put("total", total)
        root.put("data", JSONObject().put("list", list).put("recordCount", total))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    /** 已购数字专辑：`/openapi/music/basic/album/paid/get/v2`。 */
    private fun albumPurchased(args: Array<out String>): ApiResult {
        if (!client.isUserLoggedIn()) return fail(301, "未登录")
        val limit = args.getOrElse(0) { "100" }.toIntOrNull()?.coerceIn(1, 500) ?: 100
        val offset = args.getOrElse(1) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val resp = client.call(
            PATH_ALBUM_PAID,
            JSONObject().put("offset", offset).put("limit", limit),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject()
        val records = data?.optJSONArray("records") ?: JSONArray()
        val paid = JSONArray()
        for (i in 0 until records.length()) {
            val legacy = legacyAlbum(records.optJSONObject(i)) ?: continue
            val artistName = legacy.optJSONArray("artists")
                ?.optJSONObject(0)?.optString("name").orEmpty()
            legacy.put("albumId", legacy.optString("id"))
            legacy.put("albumName", legacy.optString("name"))
            legacy.put("cover", legacy.optString("coverImgUrl"))
            legacy.put("artist", JSONObject().put("name", artistName))
            paid.put(legacy)
        }
        val total = longOf(data, "recordCount", paid.length().toLong())
        val root = JSONObject().put("code", 200).put("total", total).put("paidAlbums", paid)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun fetchAllRecords(path: String): Pair<JSONArray?, OpenApiClient.OpenApiResponse?> {
        val records = JSONArray()
        var offset = 0
        var total = -1L
        var pages = 0
        while (pages < 20) {
            val resp = client.call(
                path,
                JSONObject().put("limit", PAGE_LIMIT).put("offset", offset),
                OpenApiClient.Auth.USER,
            )
            if (!resp.ok) return Pair(null, resp)
            val data = resp.dataObject()
            val page = data?.optJSONArray("records") ?: JSONArray()
            val rc = longOf(data, "recordCount", -1L)
            if (rc > 0) total = rc
            for (i in 0 until page.length()) records.put(page.optJSONObject(i) ?: continue)
            if (page.length() < PAGE_LIMIT) break
            if (total in 0..records.length().toLong()) break
            offset += PAGE_LIMIT
            pages++
        }
        return Pair(records, null)
    }

    private fun likeList(): ApiResult {
        if (!client.isUserLoggedIn()) return fail(301, "未登录")
        val star = client.call(PATH_PLAYLIST_STAR, JSONObject(), OpenApiClient.Auth.USER)
        if (!star.ok) return mapError(star)
        val data = star.data()
        val heart = when (data) {
            is JSONObject -> data
            is JSONArray -> data.optJSONObject(0)
            else -> null
        }
        val heartId = heart?.let { idOf(it, "id") }.orEmpty()
        if (heartId.isEmpty()) return fail(404, "未找到红心歌单")
        val expected = longOf(heart, "trackCount", 0L).toInt()
        val (songs, err) = fetchPlaylistSongs(heartId, expected)
        if (songs == null) return mapError(err!!)
        val ids = JSONArray()
        for (s in songs) ids.put(s.optString("id"))
        val root = JSONObject().put("code", 200).put("ids", ids)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun albumSublist(args: Array<out String>): ApiResult {
        if (!client.isUserLoggedIn()) return fail(301, "未登录")
        val limit = args.getOrElse(0) { "100" }.toIntOrNull()?.coerceIn(1, 500) ?: 100
        val offset = args.getOrElse(1) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val resp = client.call(
            PATH_ALBUM_SUBED,
            JSONObject().put("limit", limit).put("offset", offset),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return mapError(resp)
        val records = resp.dataObject()?.optJSONArray("records") ?: JSONArray()
        val arr = JSONArray()
        for (i in 0 until records.length()) {
            legacyAlbum(records.optJSONObject(i))?.let { arr.put(it) }
        }
        val root = JSONObject().put("code", 200).put("data", arr)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    // ── 歌单 / 专辑 / 歌曲 ─────────────────────────────────────

    private fun playlistDetail(args: Array<out String>): ApiResult {
        val id = args.getOrElse(0) { "" }
        if (id.isEmpty()) return fail(400, "缺少歌单 id")
        val n = args.getOrElse(2) { "" }
        val resp = client.call(
            PATH_PLAYLIST_DETAIL,
            JSONObject().put("playlistId", id),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject() ?: return fail(404, "歌单不存在")
        val trackCount = longOf(data, "trackCount", 0L).toInt()
        val (songs, err) = fetchPlaylistSongs(id, trackCount)
        if (songs == null) return mapError(err!!)
        val playlist = legacyPlaylist(data) ?: return fail(404, "歌单不存在")
        val trackIds = JSONArray()
        val tracks = JSONArray()
        for (s in songs) {
            val sid = s.optString("id")
            if (sid.isEmpty()) continue
            trackIds.put(JSONObject().put("id", sid))
            if (n != "0") tracks.put(JSONObject(s.toString()))
        }
        playlist.put("trackIds", trackIds)
        playlist.put("tracks", if (n == "0") JSONArray() else tracks)
        playlist.put("trackCount", maxOf(trackCount, songs.size))
        val root = JSONObject().put("code", 200).put("playlist", playlist)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * 拉取歌单全量歌曲。OpenAPI 歌单里的歌曲列表只由 v3 列表接口提供（单页最多 500）。
     * 结果短暂缓存：CollectionRefresher 在检查到指纹变化后会紧接着拉一次全量，
     * 两次调用紧挨着，直接复用同一份歌曲数据，避免大歌单重复翻页。
     */
    private fun fetchPlaylistSongs(
        playlistId: String,
        expectedCount: Int,
    ): Pair<List<JSONObject>?, OpenApiClient.OpenApiResponse?> {
        val now = System.currentTimeMillis()
        playlistSongsCache[playlistId]?.let { hit ->
            if (now - hit.at < 6_000L) return Pair(hit.songs, null)
        }
        val songs = ArrayList<JSONObject>()
        val seen = HashSet<String>()
        var offset = 0
        var pages = 0
        while (pages < 20) {
            val resp = client.call(
                PATH_PLAYLIST_SONGS,
                JSONObject()
                    .put("playlistId", playlistId)
                    .put("limit", PAGE_LIMIT)
                    .put("offset", offset),
                OpenApiClient.Auth.OPTIONAL,
            )
            if (!resp.ok) {
                return if (offset == 0) Pair(null, resp) else Pair(songs, null)
            }
            val page = resp.dataArray()
            if (page == null || page.length() == 0) break
            var added = 0
            for (i in 0 until page.length()) {
                val legacy = legacySong(page.optJSONObject(i)) ?: continue
                val sid = legacy.optString("id")
                if (sid.isNotEmpty() && seen.add(sid)) {
                    songs.add(legacy)
                    added++
                }
            }
            if (page.length() < PAGE_LIMIT) break
            if (added == 0) break
            offset += PAGE_LIMIT
            pages++
            if (expectedCount > 0 && songs.size >= expectedCount) break
        }
        val result = songs.toList()
        playlistSongsCache[playlistId] = CachedPlaylist(now, result)
        return Pair(result, null)
    }

    private fun albumDetail(albumId: String): ApiResult {
        if (albumId.isEmpty()) return fail(400, "缺少专辑 id")
        val detailResp = client.call(
            PATH_ALBUM_DETAIL,
            JSONObject().put("albumId", albumId).put("descFlag", true),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!detailResp.ok) return mapError(detailResp)
        val album = detailResp.dataObject() ?: return fail(404, "专辑不存在")
        val songsResp = client.call(
            PATH_ALBUM_SONGS,
            JSONObject().put("albumId", albumId),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!songsResp.ok) return mapError(songsResp)
        val rawSongs = songsResp.dataArray() ?: JSONArray()
        val albumName = strOf(album, "name")
        val albumCover = strOf(album, "coverImgUrl")
        val albumArtists = album.optJSONArray("artists") ?: JSONArray()
        val legacySongs = JSONArray()
        for (i in 0 until rawSongs.length()) {
            val legacy = legacySong(rawSongs.optJSONObject(i)) ?: continue
            val al = JSONObject()
                .put("id", albumId)
                .put("name", albumName)
                .put("picUrl", albumCover)
            legacy.put("al", al)
            val ar = legacy.optJSONArray("ar")
            if (ar == null || ar.length() == 0) {
                legacy.put("ar", JSONArray(albumArtists.toString()))
            }
            legacySongs.put(legacy)
        }
        val root = JSONObject().put("code", 200).put("songs", legacySongs)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun songDetail(idsArg: String): ApiResult {
        val ids = idsArg.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (ids.isEmpty()) return okJson { put("songs", JSONArray()) }
        val resolved = LinkedHashMap<String, JSONObject>()
        val missing = ArrayList<String>()
        for (id in ids) {
            val cached = cachedSong(id)
            if (cached != null) resolved[id] = JSONObject(cached.toString()) else missing.add(id)
        }
        var firstError: OpenApiClient.OpenApiResponse? = null
        for (batch in missing.chunked(200)) {
            val resp = client.call(
                PATH_SONG_LIST,
                JSONObject().put("songIdList", JSONArray(batch)),
                OpenApiClient.Auth.OPTIONAL,
            )
            if (!resp.ok) {
                if (firstError == null) firstError = resp
                continue
            }
            val arr = resp.dataArray() ?: JSONArray()
            for (i in 0 until arr.length()) {
                val legacy = legacySong(arr.optJSONObject(i)) ?: continue
                resolved[legacy.optString("id")] = JSONObject(legacy.toString())
            }
        }
        val songs = JSONArray()
        for (id in ids) resolved[id]?.let { songs.put(it) }
        if (songs.length() == 0 && firstError != null) return mapError(firstError)
        val root = JSONObject().put("code", 200).put("songs", songs)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun songUrl(args: Array<out String>): ApiResult {
        val songId = args.getOrElse(0) { "" }
        if (songId.isEmpty()) return okJson { put("data", JSONArray()) }
        val quality = args.getOrElse(1) { "standard" }
        val bitrate = when (quality) {
            "lossless" -> 999
            "exhigh" -> 320
            "higher" -> 192
            "hires" -> 1999
            else -> 128
        }
        // 优先走专门的播放地址接口：按文档它会在指定码率不可用时自动降级，
        // 并下发可播/试听信息。song/detail 的 withUrl 只作为兜底（有些账号/接口
        // 组合下详情接口不给非已购歌曲的地址）。
        val playResp = client.call(
            PATH_SONG_PLAYURL,
            JSONObject().put("songId", songId).put("bitrate", bitrate),
            OpenApiClient.Auth.OPTIONAL,
        )
        var item: JSONObject? = null
        if (playResp.ok) {
            val data = playResp.data()
            val obj = data as? JSONObject ?: (data as? JSONArray)?.optJSONObject(0)
            if (obj != null) {
                item = legacyPlayUrlItem(obj)
                if (!isNullUrl(item)) return okSongUrlResult(item)
            }
        } else if (playResp.networkError) {
            return mapError(playResp)
        }

        // 兜底：歌曲详情 + withUrl。部分歌曲在播放地址接口拿不到地址，
        // 详情接口会按当前账号权益给地址/试听区间。
        val detailResp = client.call(
            PATH_SONG_DETAIL,
            JSONObject()
                .put("songId", songId)
                .put("withUrl", true)
                .put("bitrate", bitrate),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!detailResp.ok) {
            if (item != null) return okSongUrlResult(item)
            return mapError(detailResp)
        }
        val data = detailResp.dataObject()
        if (data == null) {
            return if (item != null) okSongUrlResult(item) else okJson { put("data", JSONArray()) }
        }
        legacySong(data)?.let { cacheSong(it) }
        val fallback = legacyPlayUrlItem(data)
        if (!isNullUrl(fallback) || item == null) item = fallback
        return okSongUrlResult(item)
    }

    private fun isNullUrl(item: JSONObject): Boolean {
        val url = item.optString("url")
        return url.isBlank() || url == "null" || url == "undefined"
    }

    private fun okSongUrlResult(item: JSONObject): ApiResult {
        val root = JSONObject().put("code", 200).put("data", JSONArray().put(item))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun lyric(songId: String): ApiResult {
        if (songId.isEmpty()) return fail(400, "缺少歌曲 id")
        val root = JSONObject().put("code", 200)
        // 优先逐字歌词接口（若歌曲有 yrc 库），拿到 lyrics[] 拼成 yrc + ytlrcs；
        // 拿不到/接口不可用时回落到行级歌词接口。
        val wordResp = client.call(
            PATH_LYRIC_WORD,
            JSONObject().put("songId", songId),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (wordResp.ok) {
            val data = wordResp.dataObject()
            val yrc = data?.let { buildYrcFromWordLyrics(it) }.orEmpty()
            if (data != null && yrc.isNotBlank()) {
                root.put("lrc", JSONObject().put("lyric", strOf(data, "lrc")))
                root.put("tlyric", JSONObject().put("lyric", strOf(data, "tlyric")))
                root.put("yrc", JSONObject().put("lyric", yrc))
                root.put("ytlrc", JSONObject().put("lyric", strOf(data, "ytlrcs")))
                return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
        }
        val resp = client.call(
            PATH_LYRIC,
            JSONObject().put("songId", songId),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject() ?: JSONObject()
        root.put("lrc", JSONObject().put("lyric", strOf(data, "lyric")))
        root.put("tlyric", JSONObject().put("lyric", strOf(data, "transLyric")))
        root.put("yrc", JSONObject().put("lyric", ""))
        root.put("ytlrc", JSONObject().put("lyric", ""))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun songLike(args: Array<out String>): ApiResult {
        val songId = args.getOrElse(0) { "" }
        val likeRaw = args.getOrElse(1) { "false" }
        val like = likeRaw == "true" || likeRaw == "1"
        if (songId.isEmpty()) return fail(400, "缺少歌曲 id")
        if (!client.isUserLoggedIn()) return fail(301, "登录后才能收藏")
        val resp = client.call(
            PATH_SONG_LIKE,
            JSONObject().put("songId", songId).put("isLike", like),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) {
            val m = resp.message.ifBlank { "操作失败（${resp.code}）" }
            return fail(resp.code, m)
        }
        playlistSongsCache.clear()
        val root = JSONObject().put("code", 200).put("playlistId", "").put("message", "")
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun subscribePlaylist(args: Array<out String>): ApiResult {
        val playlistId = args.getOrElse(0) { "" }
        if (playlistId.isEmpty()) return fail(400, "缺少歌单 id")
        if (!client.isUserLoggedIn()) return fail(301, "登录后才能收藏")
        val flag = args.getOrElse(1) { "1" }
        val subscribe = flag == "1" || flag.equals("true", ignoreCase = true)
        val resp = client.call(
            if (subscribe) PATH_PLAYLIST_SUB else PATH_PLAYLIST_UNSUB,
            JSONObject().put("id", playlistId),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) {
            return fail(resp.code, resp.message.ifBlank {
                if (subscribe) "收藏歌单失败" else "取消收藏歌单失败"
            })
        }
        if (resp.data() == false) {
            return fail(400, if (subscribe) "收藏歌单失败" else "取消收藏歌单失败")
        }
        return okJson { }
    }

    private fun subscribeAlbum(args: Array<out String>): ApiResult {
        val albumId = args.getOrElse(0) { "" }
        if (albumId.isEmpty()) return fail(400, "缺少专辑 id")
        if (!client.isUserLoggedIn()) return fail(301, "登录后才能收藏")
        val flag = args.getOrElse(1) { "1" }
        val subscribe = flag == "1" || flag.equals("true", ignoreCase = true)
        val resp = client.call(
            if (subscribe) PATH_ALBUM_SUB else PATH_ALBUM_UNSUB,
            JSONObject().put("albumId", albumId),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) {
            return fail(resp.code, resp.message.ifBlank {
                if (subscribe) "收藏专辑失败" else "取消收藏专辑失败"
            })
        }
        if (resp.data() == false) {
            return fail(400, if (subscribe) "收藏专辑失败" else "取消收藏专辑失败")
        }
        return okJson { }
    }

    // ── 探索页 / 推荐 ──────────────────────────────────────────

    /** 个性化推荐歌单：`/openapi/music/basic/recommend/playlist/get`。 */
    private fun recommendPlaylists(args: Array<out String>): ApiResult {
        val limit = args.getOrElse(0) { "12" }.toIntOrNull()?.coerceIn(1, 100) ?: 12
        val offset = args.getOrElse(1) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val (records, err) = fetchRecommendPlaylists(limit, offset)
        if (records == null) return mapError(err!!)
        val cards = JSONArray()
        for (i in 0 until records.length()) {
            legacyPlaylist(records.optJSONObject(i))?.let { cards.put(it) }
        }
        val root = JSONObject().put("code", 200).put("recommend", cards)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun fetchRecommendPlaylists(
        limit: Int,
        offset: Int,
        force: Boolean = false,
    ): Pair<JSONArray?, OpenApiClient.OpenApiResponse?> {
        val now = System.currentTimeMillis()
        if (!force && offset == 0) {
            recommendCache?.let { (at, data) ->
                if (now - at < 60_000L && data.length() >= limit) return Pair(data, null)
            }
        }
        val resp = client.call(
            PATH_RECOMMEND_PLAYLIST,
            JSONObject().put("limit", limit).put("offset", offset),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return Pair(null, resp)
        val records = resp.dataObject()?.optJSONArray("records") ?: JSONArray()
        if (offset == 0) recommendCache = now to records
        return Pair(records, null)
    }

    /** 榜单列表：`/openapi/music/basic/toplist/get/v2`。榜单 id 即歌单 id。 */
    private fun topList(): ApiResult {
        val resp = client.call(PATH_TOPLIST, JSONObject(), OpenApiClient.Auth.OPTIONAL)
        if (!resp.ok) return mapError(resp)
        val raw = resp.dataArray() ?: JSONArray()
        val list = JSONArray()
        for (i in 0 until raw.length()) {
            val o = raw.optJSONObject(i) ?: continue
            if (strOf(o, "category") == "TOPPING") continue
            legacyPlaylist(o)?.let { list.put(it) }
        }
        val root = JSONObject().put("code", 200).put("list", list)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun radarPlaylists(): ApiResult {
        val (arr, err) = fetchRadar()
        if (arr == null) return mapError(err!!)
        val cards = JSONArray()
        for (i in 0 until arr.length()) {
            legacyPlaylist(arr.optJSONObject(i))?.let { cards.put(it) }
        }
        val root = JSONObject().put("code", 200).put("recommend", cards)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun fetchRadar(force: Boolean = false): Pair<JSONArray?, OpenApiClient.OpenApiResponse?> {
        val now = System.currentTimeMillis()
        if (!force) {
            radarCache?.let { (at, data) -> if (now - at < 60_000L) return Pair(data, null) }
        }
        val resp = client.call(
            PATH_RADAR,
            JSONObject().put("originalCoverFlag", false),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return Pair(null, resp)
        val arr = resp.dataArray() ?: JSONArray()
        radarCache = now to arr
        return Pair(arr, null)
    }

    private fun dailySongs(): ApiResult {
        val (arr, err) = fetchDailySongs()
        if (arr == null) return mapError(err!!)
        val root = JSONObject().put("code", 200)
        root.put("data", JSONObject().put("dailySongs", arr))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun fetchDailySongs(force: Boolean = false): Pair<JSONArray?, OpenApiClient.OpenApiResponse?> {
        val now = System.currentTimeMillis()
        if (!force) {
            dailyCache?.let { (at, data) -> if (now - at < 60_000L) return Pair(data, null) }
        }
        val resp = client.call(
            PATH_DAILY_SONGS,
            JSONObject().put("limit", 35),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return Pair(null, resp)
        val raw = resp.dataArray() ?: JSONArray()
        val legacy = toLegacySongs(raw)
        dailyCache = now to legacy
        return Pair(legacy, null)
    }

    private fun homeBlockPage(args: Array<out String>): ApiResult {
        val refresh = args.getOrElse(0) { "false" } == "true" || args.getOrElse(0) { "false" } == "1"
        val (recommend, recErr) = fetchRecommendPlaylists(12, 0, force = refresh)
        val (radar, radarErr) = fetchRadar(force = refresh)
        val (daily, dailyErr) = fetchDailySongs(force = refresh)
        if (recommend == null && radar == null && daily == null) {
            return mapError(recErr ?: radarErr ?: dailyErr!!)
        }
        val blocks = JSONArray()
        // 推荐歌单区：OpenAPI 推荐接口按用户口味下发；失败不影响其余 block。
        if (recommend != null && recommend.length() > 0) {
            val creatives = JSONArray()
            for (i in 0 until recommend.length()) {
                val p = recommend.optJSONObject(i) ?: continue
                val pid = idOf(p, "id")
                val name = strOf(p, "name")
                if (pid.isEmpty() || name.isEmpty()) continue
                creatives.put(
                    JSONObject()
                        .put("creativeId", pid)
                        .put("uiElement", JSONObject()
                            .put("mainTitle", JSONObject().put("title", name))
                            .put("image", JSONObject().put("imageUrl", strOf(p, "coverImgUrl"))))
                        .put("resources", JSONArray().put(
                            JSONObject().put("resourceExtInfo", JSONObject().put("playCount", longOf(p, "playCount", 0L))),
                        )),
                )
            }
            if (creatives.length() > 0) {
                blocks.put(
                    JSONObject()
                        .put("blockCode", "HOMEPAGE_BLOCK_PLAYLIST_RCMD")
                        .put("uiElement", JSONObject().put("subTitle", JSONObject().put("title", "推荐歌单")))
                        .put("creatives", creatives),
                )
            }
        }
        if (radar != null && radar.length() > 0) {
            val creatives = JSONArray()
            for (i in 0 until radar.length()) {
                val p = radar.optJSONObject(i) ?: continue
                val pid = idOf(p, "id")
                val name = strOf(p, "name")
                if (pid.isEmpty() || name.isEmpty()) continue
                creatives.put(
                    JSONObject()
                        .put("creativeId", pid)
                        .put("uiElement", JSONObject()
                            .put("mainTitle", JSONObject().put("title", name))
                            .put("image", JSONObject().put("imageUrl", strOf(p, "coverImgUrl"))))
                        .put("resources", JSONArray().put(
                            JSONObject().put("resourceExtInfo", JSONObject().put("playCount", longOf(p, "playCount", 0L))),
                        )),
                )
            }
            blocks.put(
                JSONObject()
                    .put("blockCode", "HOMEPAGE_BLOCK_MGC_PLAYLIST")
                    .put("uiElement", JSONObject().put("subTitle", JSONObject().put("title", "雷达歌单")))
                    .put("creatives", creatives),
            )
        }
        if (daily != null && daily.length() > 0) {
            val creatives = JSONArray()
            var idx = 0
            while (idx < daily.length()) {
                val resources = JSONArray()
                val end = minOf(idx + 3, daily.length())
                for (i in idx until end) {
                    val song = daily.optJSONObject(i) ?: continue
                    val al = song.optJSONObject("al")
                    val ar = song.optJSONArray("ar")?.optJSONObject(0)
                    val ext = JSONObject()
                    if (ar != null) {
                        ext.put("artists", JSONArray().put(
                            JSONObject().put("id", idOf(ar, "id")).put("name", strOf(ar, "name")),
                        ))
                    }
                    val innerSong = JSONObject()
                        .put("dt", longOf(song, "dt", 0L))
                        .put("fee", longOf(song, "fee", 0L))
                        .put("al", JSONObject()
                            .put("id", al?.let { idOf(it, "id") }.orEmpty())
                            .put("name", al?.let { strOf(it, "name") }.orEmpty())
                            .put("picUrl", al?.let { strOf(it, "picUrl") }.orEmpty()))
                    ext.put("song", innerSong)
                    resources.put(
                        JSONObject()
                            .put("resourceId", song.optString("id"))
                            .put("uiElement", JSONObject()
                                .put("mainTitle", JSONObject().put("title", song.optString("name")))
                                .put("image", JSONObject().put("imageUrl", al?.optString("picUrl").orEmpty())))
                            .put("resourceExtInfo", ext),
                    )
                }
                if (resources.length() > 0) creatives.put(JSONObject().put("resources", resources))
                idx += 3
            }
            blocks.put(
                JSONObject()
                    .put("blockCode", "HOMEPAGE_BLOCK_STYLE_RCMD")
                    .put("uiElement", JSONObject().put("subTitle", JSONObject().put("title", "猜你喜欢")))
                    .put("creatives", creatives),
            )
        }
        val root = JSONObject().put("code", 200)
        root.put("data", JSONObject().put("blocks", blocks))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun radioSongs(): ApiResult {
        val resp = client.call(
            PATH_ROAMING,
            JSONObject()
                .put("type", "mode")
                .put("code", "DEFAULT")
                .put("limit", "3"),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return mapError(resp)
        val songs = toLegacySongs(resp.dataArray() ?: JSONArray())
        val root = JSONObject().put("code", 200).put("data", songs)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun simiSong(songId: String): ApiResult {
        if (songId.isEmpty()) return okJson { put("songs", JSONArray()) }
        val resp = client.call(
            PATH_ROAMING,
            JSONObject()
                .put("type", "mode")
                .put("code", "SIMILAR")
                .put("sourceType", "song")
                .put("sourceIds", JSONArray().put(songId).toString())
                .put("limit", 9),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return mapError(resp)
        val songs = toLegacySongs(resp.dataArray() ?: JSONArray())
        val root = JSONObject().put("code", 200).put("songs", songs)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun simiArtist(artistId: String): ApiResult {
        if (artistId.isEmpty()) return okJson { put("artists", JSONArray()) }
        val resp = client.call(
            PATH_ROAMING,
            JSONObject()
                .put("type", "mode")
                .put("code", "SIMILAR")
                .put("sourceType", "artist")
                .put("sourceIds", JSONArray().put(artistId).toString())
                .put("limit", 9),
            OpenApiClient.Auth.USER,
        )
        if (!resp.ok) return mapError(resp)
        val raw = resp.dataArray() ?: JSONArray()
        val artists = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until raw.length()) {
            val o = raw.optJSONObject(i) ?: continue
            val arr = o.optJSONArray("artists") ?: o.optJSONArray("fullArtists") ?: continue
            for (j in 0 until arr.length()) {
                val a = arr.optJSONObject(j) ?: continue
                val id = idOf(a, "id")
                val name = strOf(a, "name")
                if (id.isEmpty() || name.isEmpty() || !seen.add(id)) continue
                val pic = strOf(a, "coverImgUrl").ifBlank { strOf(a, "picUrl") }
                rememberArtist(id, name, pic)
                artists.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("picUrl", pic),
                )
            }
        }
        val root = JSONObject().put("code", 200).put("artists", artists)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun artistSongs(args: Array<out String>): ApiResult {
        val artistId = args.getOrElse(0) { "" }
        if (artistId.isEmpty()) return okJson { put("songs", JSONArray()) }
        val offset = args.getOrElse(1) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val limit = args.getOrElse(2) { "50" }.toIntOrNull()?.coerceIn(1, 500) ?: 50
        val order = args.getOrElse(3) { "hot" }.lowercase()
        if (order == "hot" || order.isEmpty()) {
            val resp = client.call(
                PATH_ARTIST_SONGS,
                JSONObject()
                    .put("artistId", artistId)
                    .put("type", 1)
                    .put("limit", limit)
                    .put("offset", offset),
                OpenApiClient.Auth.OPTIONAL,
            )
            if (resp.ok) {
                val songs = toLegacySongs(resp.dataArray() ?: JSONArray())
                val root = JSONObject().put("code", 200).put("songs", songs)
                return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
            // 接口不可用时退回按发行时间的最新歌曲列表，至少不让歌手页空掉。
            val fallback = artistLatestSongs(artistId, offset, limit)
            if (fallback.first != null) {
                val root = JSONObject().put("code", 200).put("songs", fallback.first)
                return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
            }
            return mapError(resp)
        }
        val (songs, err) = artistLatestSongs(artistId, offset, limit)
        if (songs == null) return mapError(err!!)
        val root = JSONObject().put("code", 200).put("songs", songs)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun artistLatestSongs(
        artistId: String,
        offset: Int,
        limit: Int,
    ): Pair<JSONArray?, OpenApiClient.OpenApiResponse?> {
        val now = System.currentTimeMillis()
        val resp = client.call(
            PATH_ARTIST_LATEST,
            JSONObject()
                .put("artistId", artistId)
                .put("limit", limit)
                .put("offset", offset)
                .put("startTime", ARTIST_START_TIME)
                .put("endTime", (now + 86_400_000L).toString()),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return Pair(null, resp)
        return Pair(toLegacySongs(resp.dataArray() ?: JSONArray()), null)
    }

    private fun fetchArtistHotSongs(artistId: String): Pair<JSONArray?, OpenApiClient.OpenApiResponse?> {
        val resp = client.call(
            PATH_ARTIST_HOT_SONGS,
            JSONObject()
                .put("artistsId", artistId)
                .put("top", 60)
                .put("qualityFlag", false),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return Pair(null, resp)
        return Pair(toLegacySongs(resp.dataArray() ?: JSONArray()), null)
    }

    private fun fetchArtistProfile(artistId: String): Pair<JSONObject?, OpenApiClient.OpenApiResponse?> {
        val resp = client.call(
            PATH_ARTIST_DETAIL,
            JSONObject()
                .put("artistId", artistId)
                .put("extFlag", true)
                .put("personalFlag", true)
                .put("creatorRoleFlag", true)
                .put("subCountFlag", true),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return Pair(null, resp)
        val data = resp.dataObject() ?: return Pair(null, resp)
        val id = idOf(data, "id").ifBlank { artistId }
        val name = strOf(data, "name")
        val pic = strOf(data, "coverImgUrl")
        val transName = strOf(data, "transName")
        val alias = JSONArray()
        if (transName.isNotEmpty()) alias.put(transName)
        val artist = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("picUrl", pic)
            .put("briefDesc", strOf(data, "briefDesc"))
            .put("albumSize", longOf(data, "albumSize", 0L))
            .put("musicSize", longOf(data, "musicSize", 0L))
            .put("alias", alias)
            .put("followed", false)
        if (id.isNotEmpty() && name.isNotEmpty()) rememberArtist(id, name, pic)
        return Pair(artist, null)
    }

    /**
     * 歌手主页：优先用正式艺人详情接口拼资料，热歌用 hotsong/list/get/v2；
     * 两者任一失败时回落到缓存元信息 / 最新歌曲接口，避免整页打不开。
     */
    private fun artistDetail(artistId: String): ApiResult {
        if (artistId.isEmpty()) return fail(400, "缺少歌手 id")
        val profileResp = fetchArtistProfile(artistId)
        var artist = profileResp.first
        val hotResp = fetchArtistHotSongs(artistId)
        var songs = hotResp.first
        var lastErr = profileResp.second ?: hotResp.second
        if (songs == null || songs.length() == 0) {
            val latest = artistLatestSongs(artistId, 0, 50)
            if (latest.first != null && latest.first!!.length() > 0) songs = latest.first
            if (latest.second != null) lastErr = latest.second
        }
        if (artist == null) {
            if (songs == null || songs.length() == 0) return mapError(lastErr!!)
            val meta = artistMeta[artistId]
            artist = JSONObject()
                .put("id", artistId)
                .put("name", meta?.let { strOf(it, "name") }.orEmpty())
                .put("picUrl", meta?.let { strOf(it, "picUrl") }.orEmpty())
                .put("briefDesc", "")
                .put("albumSize", 0L)
                .put("musicSize", 0L)
                .put("alias", JSONArray())
                .put("followed", false)
        }
        val root = JSONObject().put("code", 200)
        root.put("artist", artist)
        root.put("hotSongs", songs ?: JSONArray())
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun artistAlbums(args: Array<out String>): ApiResult {
        val artistId = args.getOrElse(0) { "" }
        if (artistId.isEmpty()) return okJson { put("hotAlbums", JSONArray()) }
        val limit = args.getOrElse(1) { "50" }.toIntOrNull()?.coerceIn(1, 200) ?: 50
        val offset = args.getOrElse(2) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val resp = client.call(
            PATH_ARTIST_ALBUMS,
            JSONObject()
                .put("artistId", artistId)
                .put("sortType", "pubTime")
                .put("limit", limit)
                .put("offset", offset),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val records = resp.dataObject()?.optJSONArray("records") ?: JSONArray()
        val arr = JSONArray()
        for (i in 0 until records.length()) {
            legacyAlbum(records.optJSONObject(i))?.let { arr.put(it) }
        }
        val root = JSONObject().put("code", 200).put("hotAlbums", arr)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun artistDesc(artistId: String): ApiResult {
        if (artistId.isEmpty()) return okJson {
            put("briefDesc", "")
            put("introduction", JSONArray())
        }
        val resp = client.call(
            PATH_ARTIST_DETAIL,
            JSONObject().put("artistId", artistId).put("extFlag", true),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject() ?: JSONObject()
        val brief = strOf(data, "briefDesc")
        val intro = JSONArray()
        val rawIntro = data.optJSONArray("introduction")
        if (rawIntro != null) {
            for (i in 0 until rawIntro.length()) {
                rawIntro.optJSONObject(i)?.let { intro.put(JSONObject(it.toString())) }
            }
        }
        if (intro.length() == 0 && brief.isNotBlank()) {
            intro.put(JSONObject().put("txt", brief))
        }
        val root = JSONObject().put("code", 200)
            .put("briefDesc", brief)
            .put("introduction", intro)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    // ── 曲风 / 标签 / 分类 ─────────────────────────────────────

    private fun fetchTags(force: Boolean = false): Pair<JSONArray?, OpenApiClient.OpenApiResponse?> {
        val now = System.currentTimeMillis()
        if (!force) {
            tagCache?.let { (at, arr) -> if (now - at < 300_000L) return Pair(arr, null) }
        }
        val resp = client.call(PATH_PLAYLIST_TAG, JSONObject(), OpenApiClient.Auth.OPTIONAL)
        if (!resp.ok) return Pair(null, resp)
        val arr = resp.dataArray() ?: JSONArray()
        tagCache = now to arr
        return Pair(arr, null)
    }

    private fun styleList(): ApiResult {
        val (tags, err) = fetchTags()
        if (tags == null) return mapError(err!!)
        val arr = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until tags.length()) {
            val o = tags.optJSONObject(i) ?: continue
            val id = idOf(o, "id")
            val name = strOf(o, "name")
            if (id.isEmpty() || name.isEmpty() || !seen.add(id)) continue
            tagNames[id] = name
            arr.put(
                JSONObject()
                    .put("tagId", id)
                    .put("tagName", name)
                    .put("id", id)
                    .put("name", name),
            )
        }
        val root = JSONObject().put("code", 200).put("data", arr)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun tagNameFor(value: String): String = tagNames[value] ?: value

    private fun styleSongs(args: Array<out String>): ApiResult {
        val tag = tagNameFor(args.getOrElse(0) { "" })
        val size = args.getOrElse(1) { "6" }.toIntOrNull()?.coerceIn(1, 100) ?: 6
        if (tag.isEmpty()) return okJson { put("songs", JSONArray()) }
        val resp = client.call(
            PATH_SEARCH_SONG,
            JSONObject().put("keyword", tag).put("limit", size).put("offset", 0),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val records = resp.dataObject()?.optJSONArray("records") ?: JSONArray()
        val root = JSONObject().put("code", 200).put("songs", toLegacySongs(records))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun stylePlaylists(args: Array<out String>): ApiResult {
        val tag = tagNameFor(args.getOrElse(0) { "" })
        val size = args.getOrElse(1) { "6" }.toIntOrNull()?.coerceIn(1, 100) ?: 6
        if (tag.isEmpty()) return okJson { put("data", JSONObject().put("playlist", JSONArray())) }
        // 优先按标签取歌单（官方 OpenAPI），失败再退回关键字搜索。
        val byTag = client.call(
            PATH_PLAYLIST_OFTAG,
            JSONObject().put("tag", tag).put("limit", size).put("offset", 0),
            OpenApiClient.Auth.OPTIONAL,
        )
        val records = if (byTag.ok) {
            byTag.dataObject()?.optJSONArray("records") ?: JSONArray()
        } else {
            val search = client.call(
                PATH_SEARCH_PLAYLIST,
                JSONObject().put("keyword", tag).put("limit", size).put("offset", 0),
                OpenApiClient.Auth.OPTIONAL,
            )
            if (!search.ok) return mapError(byTag)
            search.dataObject()?.optJSONArray("records") ?: JSONArray()
        }
        val arr = JSONArray()
        for (i in 0 until records.length()) {
            legacyPlaylist(records.optJSONObject(i))?.let { arr.put(it) }
        }
        val root = JSONObject().put("code", 200)
        root.put("data", JSONObject().put("playlist", arr))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun catalogue(): ApiResult {
        val (tags, err) = fetchTags()
        if (tags == null) return mapError(err!!)
        val sub = JSONArray()
        for (i in 0 until tags.length()) {
            val o = tags.optJSONObject(i) ?: continue
            val name = strOf(o, "name")
            if (name.isEmpty()) continue
            sub.put(JSONObject().put("name", name).put("category", o.optInt("category", -1)))
        }
        val root = JSONObject().put("code", 200).put("sub", sub)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun playlistList(args: Array<out String>): ApiResult {
        val cat = args.getOrElse(0) { "" }
        val limit = args.getOrElse(1) { "3" }.toIntOrNull()?.coerceIn(1, 100) ?: 3
        val offset = args.getOrElse(2) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (cat.isEmpty()) return okJson { put("result", JSONObject().put("playlists", JSONArray())) }
        val byTag = client.call(
            PATH_PLAYLIST_OFTAG,
            JSONObject().put("tag", cat).put("limit", limit).put("offset", offset),
            OpenApiClient.Auth.OPTIONAL,
        )
        val records = if (byTag.ok) {
            byTag.dataObject()?.optJSONArray("records") ?: JSONArray()
        } else {
            val search = client.call(
                PATH_SEARCH_PLAYLIST,
                JSONObject().put("keyword", cat).put("limit", limit).put("offset", offset),
                OpenApiClient.Auth.OPTIONAL,
            )
            if (!search.ok) return mapError(byTag)
            search.dataObject()?.optJSONArray("records") ?: JSONArray()
        }
        val arr = JSONArray()
        for (i in 0 until records.length()) {
            legacyPlaylist(records.optJSONObject(i))?.let { arr.put(it) }
        }
        val root = JSONObject().put("code", 200)
        root.put("result", JSONObject().put("playlists", arr))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    // ── 评论 / 播放上报 ────────────────────────────────────────

    private fun comments(args: Array<out String>, hot: Boolean): ApiResult {
        val threadId = args.getOrElse(0) { "" }
        val (type, resourceId) = parseThread(threadId)
        if (resourceId.isEmpty()) return fail(400, "无效的评论资源")
        val limit = args.getOrElse(1) { "20" }.toIntOrNull()?.coerceIn(1, 500) ?: 20
        val offset = args.getOrElse(2) { "0" }.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val resp = client.call(
            PATH_COMMENTS,
            JSONObject()
                .put("resourceId", resourceId)
                .put("type", type)
                .put("limit", limit)
                .put("offset", offset)
                .put("cursor", "0"),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject()
        val records = data?.optJSONArray("records") ?: JSONArray()
        val legacy = JSONArray()
        for (i in 0 until records.length()) {
            val o = records.optJSONObject(i) ?: continue
            val cid = idOf(o, "id").ifBlank { idOf(o, "commentId") }
            val comment = JSONObject()
                .put("commentId", cid)
                .put("user", JSONObject()
                    .put("nickname", strOf(o, "creatorNickName").ifBlank { o.optJSONObject("user")?.let { strOf(it, "nickname") }.orEmpty() })
                    .put("avatarUrl", strOf(o, "creatorAvatarUrl").ifBlank { o.optJSONObject("user")?.let { strOf(it, "avatarUrl") }.orEmpty() }))
                .put("content", strOf(o, "content"))
                .put("time", longOf(o, "time", 0L))
                .put("likedCount", longOf(o, "likedCount", 0L))
                .put("liked", o.optBoolean("liked", false))
                .put("ipLocation", JSONObject().put("location", strOf(o, "ipLocation")))
            legacy.put(comment)
        }
        val total = longOf(data, "recordCount", longOf(data, "total", 0L))
        val root = JSONObject().put("code", 200)
        root.put("hotComments", if (hot) legacy else JSONArray())
        root.put("comments", if (hot) JSONArray() else legacy)
        root.put("total", total)
        root.put("more", offset + legacy.length() < total)
        root.put("moreHot", false)
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun parseThread(threadId: String): Pair<String, String> = when {
        threadId.startsWith("R_SO_4_") -> "song" to threadId.removePrefix("R_SO_4_")
        threadId.startsWith("R_AL_3_") -> "album" to threadId.removePrefix("R_AL_3_")
        threadId.startsWith("A_PL_0_") -> "playlist" to threadId.removePrefix("A_PL_0_")
        threadId.startsWith("R_VI_62_") -> "program" to threadId.removePrefix("R_VI_62_")
        else -> "song" to threadId
    }

    private fun scrobble(args: Array<out String>): ApiResult {
        val songId = args.getOrElse(0) { "" }
        val sourceId = args.getOrElse(1) { songId }.ifBlank { songId }
        val seconds = args.getOrElse(2) { "0" }.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val source = args.getOrElse(3) { "" }
        if (songId.isEmpty()) return fail(400, "缺少歌曲 id")
        if (!client.isUserLoggedIn()) return fail(301, "未登录")
        val now = System.currentTimeMillis()
        val startLogTime = now - seconds * 1000L
        val base = JSONObject()
            .put("id", songId)
            .put("bitrate", 128)
            .put("file", 4)
            .put("type", "song")
            .put("startLogTime", startLogTime)
            .put("alg", "")
            .put("sourceId", sourceId)
            .put("sourceType", source.ifBlank { "song" })
        val start = client.call(
            PATH_PLAY_RECORD,
            JSONObject(base.toString()).put("action", "startplay"),
            OpenApiClient.Auth.USER,
        )
        if (!start.ok) return mapError(start)
        val end = client.call(
            PATH_PLAY_RECORD,
            JSONObject(base.toString())
                .put("action", "play")
                .put("time", seconds.toDouble())
                .put("end", "ui"),
            OpenApiClient.Auth.USER,
        )
        if (!end.ok) return mapError(end)
        val root = JSONObject().put("code", 200).put("message", "")
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    // ── JSON 转换 ──────────────────────────────────────────────

    private fun legacySong(raw: JSONObject?): JSONObject? {
        if (raw == null) return null
        val id = idOf(raw, "id")
        if (id.isEmpty()) return null
        val artists = raw.optJSONArray("artists")?.takeIf { it.length() > 0 }
            ?: raw.optJSONArray("fullArtists")?.takeIf { it.length() > 0 }
            ?: raw.optJSONArray("ar")?.takeIf { it.length() > 0 }
            ?: raw.optJSONArray("ar")
        val legacyArtists = JSONArray()
        if (artists != null) {
            for (i in 0 until artists.length()) {
                val a = artists.optJSONObject(i) ?: continue
                val aid = idOf(a, "id")
                val aname = strOf(a, "name")
                if (aid.isEmpty() && aname.isEmpty()) continue
                val apic = strOf(a, "coverImgUrl").ifBlank { strOf(a, "picUrl") }
                legacyArtists.put(
                    JSONObject()
                        .put("id", aid)
                        .put("name", aname)
                        .put("picUrl", apic),
                )
                if (aid.isNotEmpty() && aname.isNotEmpty()) rememberArtist(aid, aname, apic)
            }
        }
        if (legacyArtists.length() == 0) {
            val aname = strOf(raw, "artistName").ifBlank { strOf(raw, "albumArtistName") }
            val aid = idOf(raw, "artistId").ifBlank { idOf(raw, "albumArtistId") }
            if (aname.isNotEmpty() || aid.isNotEmpty()) {
                legacyArtists.put(JSONObject().put("id", aid).put("name", aname))
            }
        }
        val rawAlbum = raw.optJSONObject("al") ?: raw.optJSONObject("album")
        val albumName = strOf(raw, "albumName").ifBlank { rawAlbum?.let { strOf(it, "name") }.orEmpty() }
        val albumId = idOf(raw, "albumId").ifBlank { rawAlbum?.let { idOf(it, "id") }.orEmpty() }
        val cover = strOf(raw, "coverImgUrl")
            .ifBlank { strOf(raw, "picUrl") }
            .ifBlank { rawAlbum?.let { strOf(it, "picUrl") }.orEmpty() }
            .ifBlank { rawAlbum?.let { strOf(it, "coverImgUrl") }.orEmpty() }
        val al = JSONObject()
            .put("id", albumId)
            .put("name", albumName)
            .put("picUrl", cover)
        val duration = longOf(raw, "dt", longOf(raw, "duration", 0L))
        val fee = openApiSongFee(raw)
        val legacy = JSONObject()
            .put("id", id)
            .put("name", strOf(raw, "name"))
            .put("ar", legacyArtists)
            .put("artists", legacyArtists)
            .put("al", al)
            .put("album", al)
            .put("dt", duration)
            .put("duration", duration)
            .put("fee", fee)
        cacheSong(legacy)
        return legacy
    }

    private fun toLegacySongs(arr: JSONArray?): JSONArray {
        val out = JSONArray()
        if (arr == null) return out
        for (i in 0 until arr.length()) {
            val legacy = legacySong(arr.optJSONObject(i)) ?: continue
            out.put(JSONObject(legacy.toString()))
        }
        return out
    }

    private fun legacyPlaylist(raw: JSONObject?, subscribedOverride: Boolean? = null): JSONObject? {
        if (raw == null) return null
        val id = idOf(raw, "id")
        if (id.isEmpty()) return null
        val creatorName = strOf(raw, "creatorNickName")
            .ifBlank { raw.optJSONObject("creator")?.let { strOf(it, "nickname") }.orEmpty() }
        val creatorAvatar = strOf(raw, "creatorAvatarUrl")
            .ifBlank { raw.optJSONObject("creator")?.let { strOf(it, "avatarUrl") }.orEmpty() }
        val cover = strOf(raw, "coverImgUrl").ifBlank { strOf(raw, "picUrl") }
        val subscribed = subscribedOverride
            ?: raw.optBoolean("subscribed", raw.optBoolean("subed", false))
        val description = strOf(raw, "describe").ifBlank { strOf(raw, "description") }
        val tags = raw.optJSONArray("tags") ?: JSONArray()
        val out = JSONObject()
            .put("id", id)
            .put("name", strOf(raw, "name"))
            .put("coverImgUrl", cover)
            .put("picUrl", cover)
            .put("playCount", longOf(raw, "playCount", 0L))
            .put("subscribedCount", longOf(raw, "subscribedCount", 0L))
            .put("trackCount", longOf(raw, "trackCount", longOf(raw, "songCount", 0L)))
            .put("specialType", longOf(raw, "specialType", 0L))
            .put("createTime", longOf(raw, "createTime", 0L))
            .put("trackUpdateTime", longOf(raw, "trackUpdateTime", 0L))
            .put("description", description)
            .put("describe", description)
            .put("subscribed", subscribed)
            .put("subed", subscribed)
            .put("tags", tags)
            .put("creator", JSONObject().put("nickname", creatorName).put("avatarUrl", creatorAvatar))
            .put("creatorNickName", creatorName)
            .put("updateFrequency", strOf(raw, "updateFrequency"))
        return out
    }

    private fun legacyAlbum(raw: JSONObject?): JSONObject? {
        if (raw == null) return null
        val id = idOf(raw, "id").ifBlank { idOf(raw, "albumId") }
        if (id.isEmpty()) return null
        val rawArtists = raw.optJSONArray("artists") ?: JSONArray()
        val artists = JSONArray()
        for (i in 0 until rawArtists.length()) {
            val a = rawArtists.optJSONObject(i) ?: continue
            val aid = idOf(a, "id")
            val aname = strOf(a, "name")
            if (aid.isEmpty() && aname.isEmpty()) continue
            artists.put(JSONObject().put("id", aid).put("name", aname))
        }
        val firstArtist = artists.optJSONObject(0)?.optString("name").orEmpty()
        val cover = strOf(raw, "coverImgUrl").ifBlank { strOf(raw, "picUrl") }
        return JSONObject()
            .put("id", id)
            .put("name", strOf(raw, "name"))
            .put("coverImgUrl", cover)
            .put("picUrl", cover)
            .put("artists", artists)
            .put("artist", firstArtist)
            .put("size", longOf(raw, "size", longOf(raw, "trackCount", 0L)))
            .put("publishTime", longOf(raw, "publishTime", 0L))
            .put("description", strOf(raw, "description"))
            .put("subscribed", raw.optBoolean("subscribed", raw.optBoolean("subed", false)))
    }

    private fun rememberArtist(id: String, name: String, picUrl: String) {
        if (id.isEmpty()) return
        val old = artistMeta[id]
        if (old != null && strOf(old, "name").isNotEmpty() && strOf(old, "picUrl").isNotEmpty()) return
        artistMeta[id] = JSONObject()
            .put("name", name.ifBlank { old?.let { strOf(it, "name") }.orEmpty() })
            .put("picUrl", picUrl.ifBlank { old?.let { strOf(it, "picUrl") }.orEmpty() })
    }

    private fun cachedSong(id: String): JSONObject? = synchronized(songCache) { songCache[id] }

    private fun cacheSong(song: JSONObject) {
        val id = song.optString("id")
        if (id.isEmpty()) return
        synchronized(songCache) { songCache[id] = song }
    }

    private fun idOf(o: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val v = o.opt(key) ?: continue
            val s = when (v) {
                is Number -> v.toLong().takeIf { it > 0L }?.toString().orEmpty()
                is String -> v.trim().let { text ->
                    if (text.isEmpty() || text == "null" || text == "undefined") ""
                    else {
                        val n = text.toLongOrNull()
                        if (n != null && n <= 0L) "" else text
                    }
                }
                else -> ""
            }
            if (s.isNotEmpty()) return s
        }
        return ""
    }

    private fun strOf(o: JSONObject, key: String): String =
        o.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" && it != "undefined" } ?: ""

    private fun longOf(o: JSONObject?, key: String, default: Long): Long {
        if (o == null) return default
        return when (val v = o.opt(key)) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: default
            else -> default
        }
    }

    private fun stableNumericId(id: String): Long {
        id.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        val hex = id.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.takeLast(12)
        if (hex.isNotEmpty()) {
            hex.toLongOrNull(16)?.takeIf { it > 0L }?.let { return it }
        }
        return (id.hashCode().toLong() and 0x7FFFFFFFL).coerceAtLeast(1L)
    }

    private fun okJson(build: JSONObject.() -> Unit): ApiResult {
        val o = JSONObject().put("code", 200)
        o.build()
        return ApiResult(200, 0, o.toString().toByteArray(Charsets.UTF_8))
    }

    private fun fail(code: Int, message: String): ApiResult {
        val o = JSONObject()
            .put("code", code)
            .put("message", message)
            .put("msg", message)
        return ApiResult(code, 0, o.toString().toByteArray(Charsets.UTF_8))
    }

    private fun mapError(resp: OpenApiClient.OpenApiResponse): ApiResult {
        if (resp.networkError) return ApiResult(0, 1, ByteArray(0))
        val code = when (resp.code) {
            301, 1406, 1407, 1408 -> 301
            else -> resp.code
        }
        val message = resp.message.ifBlank { "请求失败（${resp.code}）" }
        return fail(code, message)
    }

    private companion object {
        const val PAGE_LIMIT = 500
        const val ARTIST_START_TIME = "946684800000"

        const val PATH_SEARCH_SONG = "/openapi/music/basic/search/song/get/v3"
        const val PATH_SEARCH_ALBUM = "/openapi/music/basic/search/album/get/v2"
        const val PATH_SEARCH_PLAYLIST = "/openapi/music/basic/search/playlist/get/v2"
        const val PATH_SEARCH_ARTIST = "/openapi/music/basic/search/artists/get/v2"
        const val PATH_COMPLEX_SEARCH = "/openapi/music/basic/complex/search"
        const val PATH_PROFILE = "/openapi/music/basic/user/profile/get/v2"
        const val PATH_PLAYLIST_CREATED = "/openapi/music/basic/playlist/created/get/v2"
        const val PATH_PLAYLIST_SUBED = "/openapi/music/basic/playlist/subed/get/v2"
        const val PATH_PLAYLIST_STAR = "/openapi/music/basic/playlist/star/get/v2"
        const val PATH_PLAYLIST_DETAIL = "/openapi/music/basic/playlist/detail/get/v2"
        const val PATH_PLAYLIST_SONGS = "/openapi/music/basic/playlist/song/list/get/v3"
        const val PATH_PLAYLIST_SUB = "/openapi/music/basic/playlist/sub/v2"
        const val PATH_PLAYLIST_UNSUB = "/openapi/music/basic/playlist/unsub/v2"
        const val PATH_PLAYLIST_OFTAG = "/openapi/music/basic/playlist/oftag/get/v2"
        const val PATH_ALBUM_DETAIL = "/openapi/music/basic/album/detail/get/v2"
        const val PATH_ALBUM_SONGS = "/openapi/music/basic/album/song/list/get/v2"
        const val PATH_ALBUM_SUBED = "/openapi/music/basic/album/subed/get/v2"
        const val PATH_ALBUM_SUB = "/openapi/music/basic/album/sub"
        const val PATH_ALBUM_UNSUB = "/openapi/music/basic/album/unsub"
        const val PATH_ALBUM_PAID = "/openapi/music/basic/album/paid/get/v2"
        const val PATH_SONG_DETAIL = "/openapi/music/basic/song/detail/get/v2"
        const val PATH_SONG_LIST = "/openapi/music/basic/song/list/get/v2"
        const val PATH_SONG_PLAYURL = "/openapi/music/basic/song/playurl/get/v2"
        const val PATH_SONG_PAID = "/openapi/music/basic/song/paid/get"
        const val PATH_LYRIC = "/openapi/music/basic/song/lyric/get/v2"
        const val PATH_LYRIC_WORD = "/openapi/music/basic/song/lyric/word/by/word/get"
        const val PATH_SONG_LIKE = "/openapi/music/basic/playlist/song/like/v2"
        const val PATH_TOPLIST = "/openapi/music/basic/toplist/get/v2"
        const val PATH_RECOMMEND_PLAYLIST = "/openapi/music/basic/recommend/playlist/get"
        const val PATH_RADAR = "/openapi/music/basic/playlist/radar/get"
        const val PATH_DAILY_SONGS = "/openapi/music/basic/recommend/songlist/get/v2"
        const val PATH_ROAMING = "/openapi/music/basic/private/fm/roaming/song/list"
        const val PATH_ARTIST_DETAIL = "/openapi/music/basic/artist/detail/get/v2"
        const val PATH_ARTIST_SONGS = "/openapi/music/basic/artists/song/list/get"
        const val PATH_ARTIST_HOT_SONGS = "/openapi/music/basic/artists/hotsong/list/get/v2"
        const val PATH_ARTIST_ALBUMS = "/openapi/music/basic/artists/album/list/bytype/get/v3"
        const val PATH_ARTIST_LATEST = "/openapi/music/basic/song/artist/bypubtime/get/v2"
        const val PATH_PLAYLIST_TAG = "/openapi/music/basic/playlist/tag/get/v2"
        const val PATH_COMMENTS = "/openapi/music/basic/comments/get/v2"
        const val PATH_PLAY_RECORD = "/openapi/music/basic/play/data/record"
    }
}
