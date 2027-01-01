package com.thripleq.cirro.core.net

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把 Cirro 既有的 [NeteaseOp] 调用翻译成开放平台 OpenAPI 调用，再把 OpenAPI 的返回
 * 拼回经典接口的 JSON 结构。仓库层与 UI 不需要知道底层是哪套 API 方案。
 *
 * 覆盖范围以个人开发者在控制台**实际授权**的接口为准：搜索/歌曲详情/播放地址(详情
 * withUrl)/歌词/歌单/专辑/红心/资料与会员/雷达歌单/每日推荐/私人漫游/相似歌曲/
 * 曲风与标签/评论/歌手最新作品等。未授权的接口（歌曲批量列表、播放地址专用接口、
 * 已购列表、排行榜、推荐歌单、歌手详情/热歌/专辑、逐字歌词、标签歌单等）返回明确
 * 失败或空结果，别去调用它们——否则会拿到 300「应用未授权当前接口」。
 */
@Singleton
class OpenApiBridge @Inject constructor(
    private val client: OpenApiClient,
    private val cookies: CookieStore,
) {

    private val songCache = object : LinkedHashMap<String, JSONObject>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?) = size > 4000
    }

    private data class CachedPlaylist(val at: Long, val songs: List<JSONObject>)
    private val playlistSongsCache = ConcurrentHashMap<String, CachedPlaylist>()

    @Volatile private var radarCache: Pair<Long, JSONArray>? = null
    @Volatile private var dailyCache: Pair<Long, JSONArray>? = null
    @Volatile private var tagCache: Pair<Long, JSONArray>? = null

    /** 歌曲/搜索里顺带见到的艺人资料（id/name/picUrl/originalId），用于拼歌手页头部与经典回退。 */
    private val artistMeta = ConcurrentHashMap<String, JSONObject>()

    /** OpenAPI 密文专辑/歌单 id → 经典数字 originalId；经典兜底接口按数字 id 调用。 */
    private val albumOriginals = ConcurrentHashMap<String, String>()
    private val playlistOriginals = ConcurrentHashMap<String, String>()

    /**
     * 经典数字歌曲 id → 经典 `fee`（0/1/4/8；-1 = 已查过但经典没有这首歌）。
     * OpenAPI 对不可见/已购曲目会返回 `songFee=0`，需要用经典接口的档位纠偏。
     */
    private val classicFees = object : LinkedHashMap<String, Int>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 4000
    }
    @Volatile private var classicFeeRetryAt = 0L

    /** OpenAPI 曲风标签 id → 名称；stylePlaylists/styleSongs 用标签名调用对应接口。 */
    private val tagNames = ConcurrentHashMap<String, String>()

    /** 退出登录/切换方案或凭据后清掉与账号相关的内存缓存。 */
    fun clearCaches() {
        synchronized(songCache) { songCache.clear() }
        playlistSongsCache.clear()
        artistMeta.clear()
        albumOriginals.clear()
        playlistOriginals.clear()
        synchronized(classicFees) { classicFees.clear() }
        classicFeeRetryAt = 0L
        tagNames.clear()
        radarCache = null
        dailyCache = null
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
            // 个人应用未获授权已购列表接口（返回 300）；保持空列表，别让「我的」页报错。
            NeteaseOp.SONG_PURCHASED -> okJson { put("data", JSONObject().put("list", JSONArray())) }
            NeteaseOp.ALBUM_PURCHASED -> okJson { put("paidAlbums", JSONArray()) }
            NeteaseOp.ALBUM_DETAIL -> albumDetail(args.getOrElse(0) { "" })
            NeteaseOp.SONG_DETAIL -> songDetail(args.getOrElse(0) { "" })
            NeteaseOp.PLAYLIST_DETAIL -> playlistDetail(args)
            NeteaseOp.USER_PLAYLIST -> userPlaylists()
            NeteaseOp.LYRIC -> lyric(args.getOrElse(0) { "" })
            // 排行榜接口未授权（300）；空列表兜底。
            NeteaseOp.TOPLIST_DETAIL -> okJson { put("list", JSONArray()) }
            NeteaseOp.RECOMMEND_SONGS -> dailySongs()
            NeteaseOp.RECOMMEND_PLAYLISTS -> radarPlaylists()
            NeteaseOp.USER_ACCOUNT -> account()
            NeteaseOp.LIKE_LIST -> likeList()
            NeteaseOp.PLAYLIST_SUBSCRIBE -> subscribePlaylist(args)
            NeteaseOp.ALBUM_SUBSCRIBE -> subscribeAlbum(args)
            NeteaseOp.COMMENT_LIKE -> fail(400, "当前 API 方案（开放平台个人应用）不支持评论点赞")
            NeteaseOp.ARTIST_SONGS -> artistSongs(args)
            NeteaseOp.ARTIST_DETAIL -> artistDetail(args.getOrElse(0) { "" })
            // 歌手专辑/简介接口未授权；用空结果兜底。
            NeteaseOp.ARTIST_ALBUMS -> okJson { put("hotAlbums", JSONArray()) }
            NeteaseOp.ARTIST_DESC -> okJson {
                put("briefDesc", "")
                put("introduction", JSONArray())
            }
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
                // 个人应用没有单独的歌手搜索接口（search/artists/get 未授权），
                // 综合搜索里有 artists 列表。
                val resp = client.call(
                    PATH_COMPLEX_SEARCH,
                    JSONObject().put("keyword", keyword),
                    OpenApiClient.Auth.OPTIONAL,
                )
                if (!resp.ok) return mapError(resp)
                val arr = resp.dataObject()?.optJSONArray("artists") ?: JSONArray()
                val artists = JSONArray()
                var added = 0
                for (i in 0 until arr.length()) {
                    if (added >= limit) break
                    if (i < offset) continue
                    val o = arr.optJSONObject(i) ?: continue
                    val id = idOf(o, "id")
                    if (id.isEmpty()) continue
                    val name = strOf(o, "name")
                    val pic = strOf(o, "coverImgUrl")
                        .ifBlank { strOf(o, "picUrl") }
                        .ifBlank { strOf(o, "avatarUrl") }
                    val originalId = idOf(o, "originalId")
                    val artist = JSONObject()
                        .put("id", id)
                        .put("originalId", originalId)
                        .put("name", name)
                        .put("picUrl", pic)
                        .put("albumSize", longOf(o, "albumSize", 0L))
                        .put("musicSize", longOf(o, "musicSize", 0L))
                        .put("alias", o.optJSONArray("alias") ?: JSONArray())
                    artists.put(artist)
                    rememberArtist(id, name, pic, originalId)
                    added++
                }
                val root = JSONObject().put("code", 200)
                root.put("result", JSONObject().put("artists", artists).put("artistCount", artists.length()))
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
        val feePairs = ArrayList<Pair<JSONObject, JSONObject>>()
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
                val raw = page.optJSONObject(i) ?: continue
                val legacy = legacySong(raw) ?: continue
                val sid = legacy.optString("id")
                if (sid.isNotEmpty() && seen.add(sid)) {
                    songs.add(legacy)
                    feePairs += raw to legacy
                    added++
                }
            }
            if (page.length() < PAGE_LIMIT) break
            if (added == 0) break
            offset += PAGE_LIMIT
            pages++
            if (expectedCount > 0 && songs.size >= expectedCount) break
        }
        enrichClassicFees(feePairs)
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
        // 让专辑本身与专辑艺人进入 id 映射缓存，供经典收藏/歌手页兜底使用。
        legacyAlbum(album)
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
        val feePairs = ArrayList<Pair<JSONObject, JSONObject>>()
        for (i in 0 until rawSongs.length()) {
            val raw = rawSongs.optJSONObject(i) ?: continue
            val legacy = legacySong(raw) ?: continue
            feePairs += raw to legacy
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
        enrichClassicFees(feePairs)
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
        val feePairs = ArrayList<Pair<JSONObject, JSONObject>>()
        var firstError: OpenApiClient.OpenApiResponse? = null
        // 批量 song/list/get/v2 未授权（300）；授权的是单曲 song/detail/get/v2。
        // 红心/歌单拉取时 legacySong 已把歌曲写入 songCache，这里大多数是内存命中。
        for (id in missing) {
            val resp = client.call(
                PATH_SONG_DETAIL,
                JSONObject().put("songId", id).put("withUrl", false),
                OpenApiClient.Auth.OPTIONAL,
            )
            if (!resp.ok) {
                if (firstError == null) firstError = resp
                continue
            }
            val data = resp.dataObject() ?: continue
            legacySong(data)?.let { legacy ->
                val copy = JSONObject(legacy.toString())
                resolved[id] = copy
                feePairs += data to copy
            }
        }
        enrichClassicFees(feePairs)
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
        // 个人应用未授权专用播放地址接口（song/playurl/get 返回 300）；
        // 授权的是歌曲详情 + withUrl，由服务端按账号权益给整曲/试听地址。
        val resp = client.call(
            PATH_SONG_DETAIL,
            JSONObject()
                .put("songId", songId)
                .put("withUrl", true)
                .put("bitrate", bitrate),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject() ?: return okJson { put("data", JSONArray()) }
        legacySong(data)?.let { legacy ->
            enrichClassicFees(listOf(data to legacy))
            cacheSong(legacy)
        }
        return okSongUrlResult(legacyPlayUrlItem(data))
    }

    private fun okSongUrlResult(item: JSONObject): ApiResult {
        val root = JSONObject().put("code", 200).put("data", JSONArray().put(item))
        return ApiResult(200, 0, root.toString().toByteArray(Charsets.UTF_8))
    }

    private fun lyric(songId: String): ApiResult {
        if (songId.isEmpty()) return fail(400, "缺少歌曲 id")
        val resp = client.call(
            PATH_LYRIC,
            JSONObject().put("songId", songId),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!resp.ok) return mapError(resp)
        val data = resp.dataObject() ?: JSONObject()
        val root = JSONObject().put("code", 200)
        root.put("lrc", JSONObject().put("lyric", strOf(data, "lyric")))
        root.put("tlyric", JSONObject().put("lyric", strOf(data, "transLyric")))
        // 逐字歌词接口未授权（300），空串让解析器回落到行级 lrc。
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
        // 推荐歌单接口未授权（300）；首页保留已授权的雷达歌单 + 每日推荐。
        val (radar, radarErr) = fetchRadar(force = refresh)
        val (daily, dailyErr) = fetchDailySongs(force = refresh)
        if (radar == null && daily == null) {
            return mapError(radarErr ?: dailyErr!!)
        }
        val blocks = JSONArray()
        if (radar != null && radar.length() > 0) {
            val creatives = JSONArray()
            for (i in 0 until radar.length()) {
                val p = radar.optJSONObject(i) ?: continue
                val pid = idOf(p, "id")
                val name = strOf(p, "name")
                if (pid.isEmpty() || name.isEmpty()) continue
                rememberClassicId(playlistOriginals, pid, idOf(p, "originalId"))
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
                        .put("originalId", idOf(song, "originalId"))
                        .put("owned", song.optBoolean("owned", false))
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
                val originalId = idOf(a, "originalId")
                rememberArtist(id, name, pic, originalId)
                artists.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("picUrl", pic)
                        .put("originalId", originalId),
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
        val limit = args.getOrElse(2) { "50" }.toIntOrNull()?.coerceIn(1, 100) ?: 50
        // 个人应用只有「按发行时间取艺人歌曲」获授权；热歌/专辑/详情均未授权（300）。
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

    /**
     * 个人应用没有独立的歌手资料接口：用搜索/歌曲里见过的艺人资料拼一个最小 artist，
     * 作品用「艺人最新歌曲」接口近似。至少点进歌手页能看到歌，不会整页报错。
     */
    private fun artistDetail(artistId: String): ApiResult {
        if (artistId.isEmpty()) return fail(400, "缺少歌手 id")
        val meta = artistMeta[artistId]
        val artist = JSONObject()
            .put("id", artistId)
            .put("name", meta?.let { strOf(it, "name") }.orEmpty())
            .put("picUrl", meta?.let { strOf(it, "picUrl") }.orEmpty())
            .put("briefDesc", "")
            .put("albumSize", 0L)
            .put("musicSize", 0L)
            .put("alias", JSONArray())
            .put("followed", false)
        val (songs, err) = artistLatestSongs(artistId, 0, 50)
        if (songs == null) return mapError(err!!)
        val root = JSONObject().put("code", 200)
        root.put("artist", artist)
        root.put("hotSongs", songs)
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
        // 按标签取歌单接口未授权（300），直接用关键字搜索歌单。
        val search = client.call(
            PATH_SEARCH_PLAYLIST,
            JSONObject().put("keyword", tag).put("limit", size).put("offset", 0),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!search.ok) return mapError(search)
        val records = search.dataObject()?.optJSONArray("records") ?: JSONArray()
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
        val search = client.call(
            PATH_SEARCH_PLAYLIST,
            JSONObject().put("keyword", cat).put("limit", limit).put("offset", offset),
            OpenApiClient.Auth.OPTIONAL,
        )
        if (!search.ok) return mapError(search)
        val records = search.dataObject()?.optJSONArray("records") ?: JSONArray()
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
            val creator = o.optJSONObject("creator") ?: o.optJSONObject("user")
            val comment = JSONObject()
                .put("commentId", cid)
                .put("user", JSONObject()
                    .put("nickname", strOf(o, "creatorNickName").ifBlank { creator?.let { strOf(it, "nickname") }.orEmpty() })
                    .put("avatarUrl", strOf(o, "creatorAvatarUrl").ifBlank { creator?.let { strOf(it, "avatarUrl") }.orEmpty() }))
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
                val aOrig = idOf(a, "originalId")
                legacyArtists.put(
                    JSONObject()
                        .put("id", aid)
                        .put("originalId", aOrig)
                        .put("name", aname)
                        .put("picUrl", apic),
                )
                if (aid.isNotEmpty()) rememberArtist(aid, aname, apic, aOrig)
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
        val albumOriginalId = rawAlbum?.let { idOf(it, "originalId") }.orEmpty()
        if (albumId.isNotEmpty()) rememberClassicId(albumOriginals, albumId, albumOriginalId)
        val al = JSONObject()
            .put("id", albumId)
            .put("originalId", albumOriginalId)
            .put("name", albumName)
            .put("picUrl", cover)
        val duration = longOf(raw, "dt", longOf(raw, "duration", 0L))
        val fee = openApiSongFee(raw)
        val legacy = JSONObject()
            .put("id", id)
            .put("originalId", idOf(raw, "originalId"))
            .put("owned", openApiOwned(raw))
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
        val feePairs = ArrayList<Pair<JSONObject, JSONObject>>()
        for (i in 0 until arr.length()) {
            val raw = arr.optJSONObject(i) ?: continue
            val legacy = legacySong(raw) ?: continue
            feePairs += raw to legacy
        }
        enrichClassicFees(feePairs)
        for ((_, legacy) in feePairs) out.put(JSONObject(legacy.toString()))
        return out
    }

    private fun hasClassicCookie(): Boolean =
        cookies.file.exists() && cookies.file.length() > 0L

    private fun isClassicNumericId(s: String): Boolean =
        s.isNotEmpty() && s.length <= 12 && s.all { it.isDigit() }

    private fun cachedClassicFee(id: String): Int? = synchronized(classicFees) { classicFees[id] }

    /**
     * 用经典 `song/detail` 纠正 OpenAPI 返回的不可靠 `songFee`。
     *
     * 只在本机有经典 Cookie 时启用；只对 `fee=0` 但可疑（不可见或条目带 payed 记录）
     * 且能从 OpenAPI 对象拿到数字 `originalId` 的歌曲批量查询。结果按数字 id 缓存，
     * 经典请求失败后 60 秒内不重试，避免离线/登录过期时每个列表都多等一次。
     */
    private fun enrichClassicFees(pairs: List<Pair<JSONObject, JSONObject>>) {
        if (pairs.isEmpty() || !hasClassicCookie()) return
        val suspects = ArrayList<Pair<JSONObject, String>>()
        val toLookup = LinkedHashSet<String>()
        for ((raw, legacy) in pairs) {
            if (legacy.optInt("fee", 0) != 0) continue
            if (!openApiFeeNeedsClassicCheck(raw)) continue
            val originalId = legacy.optString("originalId")
                .ifBlank { idOf(raw, "originalId") }
            if (!isClassicNumericId(originalId)) continue
            suspects += legacy to originalId
            if (cachedClassicFee(originalId) == null) toLookup += originalId
        }
        if (suspects.isEmpty()) return
        val now = System.currentTimeMillis()
        if (toLookup.isNotEmpty() && now >= classicFeeRetryAt) {
            val fetched = fetchClassicFees(toLookup.toList())
            if (fetched != null) {
                classicFeeRetryAt = 0L
                synchronized(classicFees) {
                    for (id in toLookup) classicFees[id] = fetched[id] ?: -1
                }
            } else {
                classicFeeRetryAt = now + 60_000L
            }
        }
        for ((legacy, originalId) in suspects) {
            val fee = cachedClassicFee(originalId) ?: continue
            if (fee > 0) {
                legacy.put("fee", fee)
                cacheSong(legacy)
            }
        }
    }

    private fun fetchClassicFees(ids: List<String>): Map<String, Int>? {
        val out = HashMap<String, Int>()
        for (batch in ids.chunked(200)) {
            val r = CirroNative.request(NeteaseOp.SONG_DETAIL, arrayOf(batch.joinToString(",")))
            if (r.err != 0 || r.body.isEmpty()) return null
            val parsed = parseClassicSongFees(String(r.body, Charsets.UTF_8)) ?: return null
            out.putAll(parsed)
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
        val originalId = idOf(raw, "originalId")
        rememberClassicId(playlistOriginals, id, originalId)
        val out = JSONObject()
            .put("id", id)
            .put("originalId", originalId)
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
            val apic = strOf(a, "coverImgUrl").ifBlank { strOf(a, "picUrl") }
            val aOrig = idOf(a, "originalId")
            rememberArtist(aid, aname, apic, aOrig)
            artists.put(JSONObject().put("id", aid).put("originalId", aOrig).put("name", aname).put("picUrl", apic))
        }
        val firstArtist = artists.optJSONObject(0)?.optString("name").orEmpty()
        val cover = strOf(raw, "coverImgUrl").ifBlank { strOf(raw, "picUrl") }
        val originalId = idOf(raw, "originalId")
        rememberClassicId(albumOriginals, id, originalId)
        return JSONObject()
            .put("id", id)
            .put("originalId", originalId)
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

    private fun rememberArtist(
        id: String,
        name: String,
        picUrl: String,
        originalId: String = "",
    ) {
        if (id.isEmpty()) return
        val old = artistMeta[id]
        val oldOrig = old?.let { strOf(it, "originalId") }.orEmpty()
        artistMeta[id] = JSONObject()
            .put("name", name.ifBlank { old?.let { strOf(it, "name") }.orEmpty() })
            .put("picUrl", picUrl.ifBlank { old?.let { strOf(it, "picUrl") }.orEmpty() })
            .put(
                "originalId",
                originalId.takeIf { it.isNotBlank() && it != id } ?: oldOrig,
            )
    }

    private fun rememberClassicId(map: MutableMap<String, String>, encryptedId: String, originalId: String) {
        if (encryptedId.isEmpty() || originalId.isEmpty() || originalId == encryptedId) return
        map[encryptedId] = originalId
    }

    /** OpenAPI 密文歌曲 id → 经典数字 originalId（缓存里还没有则返回 null）。 */
    fun classicIdFor(songId: String): String? = cachedSong(songId)
        ?.optString("originalId")
        ?.takeIf { it.isNotBlank() && it != "null" }

    /** OpenAPI 密文专辑 id → 经典数字 originalId。 */
    fun classicAlbumIdFor(albumId: String): String? =
        albumOriginals[albumId]?.takeIf { it.isNotBlank() }

    /** OpenAPI 密文歌单 id → 经典数字 originalId。 */
    fun classicPlaylistIdFor(playlistId: String): String? =
        playlistOriginals[playlistId]?.takeIf { it.isNotBlank() }

    /** OpenAPI 密文歌手 id → 经典数字 originalId。 */
    fun classicArtistIdFor(artistId: String): String? = artistMeta[artistId]
        ?.let { strOf(it, "originalId") }
        ?.takeIf { it.isNotBlank() }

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
        const val PATH_COMPLEX_SEARCH = "/openapi/music/basic/complex/search"
        const val PATH_PROFILE = "/openapi/music/basic/user/profile/get/v2"
        const val PATH_PLAYLIST_CREATED = "/openapi/music/basic/playlist/created/get/v2"
        const val PATH_PLAYLIST_SUBED = "/openapi/music/basic/playlist/subed/get/v2"
        const val PATH_PLAYLIST_STAR = "/openapi/music/basic/playlist/star/get/v2"
        const val PATH_PLAYLIST_DETAIL = "/openapi/music/basic/playlist/detail/get/v2"
        const val PATH_PLAYLIST_SONGS = "/openapi/music/basic/playlist/song/list/get/v3"
        const val PATH_PLAYLIST_SUB = "/openapi/music/basic/playlist/sub/v2"
        const val PATH_PLAYLIST_UNSUB = "/openapi/music/basic/playlist/unsub/v2"
        const val PATH_ALBUM_DETAIL = "/openapi/music/basic/album/detail/get/v2"
        const val PATH_ALBUM_SONGS = "/openapi/music/basic/album/song/list/get/v2"
        const val PATH_ALBUM_SUBED = "/openapi/music/basic/album/subed/get/v2"
        const val PATH_ALBUM_SUB = "/openapi/music/basic/album/sub"
        const val PATH_ALBUM_UNSUB = "/openapi/music/basic/album/unsub"
        const val PATH_SONG_DETAIL = "/openapi/music/basic/song/detail/get/v2"
        const val PATH_LYRIC = "/openapi/music/basic/song/lyric/get/v2"
        const val PATH_SONG_LIKE = "/openapi/music/basic/playlist/song/like/v2"
        const val PATH_RADAR = "/openapi/music/basic/playlist/radar/get"
        const val PATH_DAILY_SONGS = "/openapi/music/basic/recommend/songlist/get/v2"
        const val PATH_ROAMING = "/openapi/music/basic/private/fm/roaming/song/list"
        const val PATH_ARTIST_LATEST = "/openapi/music/basic/song/artist/bypubtime/get/v2"
        const val PATH_PLAYLIST_TAG = "/openapi/music/basic/playlist/tag/get/v2"
        const val PATH_COMMENTS = "/openapi/music/basic/comments/get/v2"
        const val PATH_PLAY_RECORD = "/openapi/music/basic/play/data/record"
    }
}
