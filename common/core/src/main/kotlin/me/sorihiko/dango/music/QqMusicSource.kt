package me.sorihiko.dango.music

import com.google.gson.JsonObject
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider

/** Native QQ Music client. Playback requests MP3 or FLAC files, following the quality setting. */
object QqMusicSource : MusicSourceApi {
    override val source = MusicSource.QQ
    private const val REFERER = "https://y.qq.com/"
    private val catalog = QqCatalog(::cgi, ::profileId)
    override val libraryWarning get() = catalog.warning
    override fun playlists() = catalog.playlists()
    override fun recommend(): List<NeteasePlaylist> {
        // 登录了就在最前面放"每日推荐"（拿不到不影响下面的推荐歌单）
        val daily = try { daily() } catch (e: Exception) {
            me.sorihiko.dango.DangoLogger.warn("QQ Music daily recommend failed: {}", e.toString())
            null
        }
        return listOfNotNull(daily) + catalog.recommend()
    }
    override fun charts() = catalog.charts()
    override fun playlistTracks(id: Long) = when (id) {
        CloudDrives.QQ_ID -> {
            val account = NativeAccounts.get(source) ?: throw SourceAccessException("Log in to QQ Music to read your cloud drive.")
            QqCloud().tracks(account)
        }
        // 每日 30 首每天是一张新歌单：每次都重新找一遍今天的
        DAILY_ID -> {
            daily() ?: throw SourceAccessException("QQ Music daily picks are unavailable. Please retry.")
            catalog.tracks(id)
        }
        else -> QqArtists.albumTracksFor(id) ?: catalog.tracks(id)
    }

    /** 首页"每日推荐"卡片的歌单 ID（负数常量，和网易云、云盘那几个特殊 ID 不撞） */
    const val DAILY_ID = -163_006L

    /** 今天的"每日 30 首"：找到那张歌单、记下来，返回卡片；没登录 / 找不到返回 null */
    private fun daily(): NeteasePlaylist? {
        val account = NativeAccounts.get(source) ?: return null
        val card = QqDaily.find(account) ?: return null
        catalog.registerDaily(DAILY_ID, card.disstid, account.userId)
        return NeteasePlaylist(DAILY_ID, "每日推荐", 30, card.cover, false)
    }

    override val hasSavedAlbums get() = true
    override fun savedAlbums() = catalog.savedAlbums()

    override val hasArtists get() = true
    override fun artist(id: String) = if (id.matches(Regex("[A-Za-z0-9]{1,64}"))) QqArtists.artist(id) else null
    override fun artistAlbums(id: String) = if (id.matches(Regex("[A-Za-z0-9]{1,64}"))) QqArtists.artistAlbums(id) else emptyList()
    override fun findArtist(name: String) = QqArtists.findArtist(name)
    override fun albumOf(track: NeteaseTrack) = QqArtists.albumOf(track)

    // 红心先不做：往"我喜欢"（dirId 201）写，QQ 只认真 App 的设备身份，我们的登录会被拒（80105）
    override val canAddToPlaylist get() = NativeAccounts.get(source) != null
    override fun editablePlaylists() = catalog.editable()
    override fun addToPlaylist(playlist: NeteasePlaylist, track: NeteaseTrack): Boolean {
        if (track.source != source) throw SourceAccessException("This song is not from QQ Music.")
        return catalog.add(playlist, songIdOf(track))
    }

    /** 写歌单要数字歌曲 ID：解析时有就用，没有按 mid 查一次 */
    private fun songIdOf(track: NeteaseTrack): Long {
        if (track.sourceSongId > 0) return track.sourceSongId
        val data = cgi("music.pf_song_detail_svr", "get_song_detail_yqq", JsonObject().apply {
            addProperty("song_type", 0); addProperty("song_mid", track.nativeId)
        })
        val id = data.obj("track_info")?.number("id") ?: 0L
        if (id <= 0) throw SourceAccessException("QQ Music could not find this song. Please retry.")
        track.sourceSongId = id
        return id
    }

    internal fun profileId(account: NativeAccount): String {
        try {
            val profile = cgi("music.UserInfo.userInfoServer", "GetLoginUserInfo", JsonObject(), account)
            for (block in listOfNotNull(profile.obj("info"), profile.obj("info")?.obj("base"), profile)) {
                for (field in listOf("encrypt_uin", "encryptUin", "encryptedUin")) block.text(field).takeIf { it.isNotEmpty() }?.let { return it }
            }
        } catch (_: Exception) { /* Older account profiles can resolve their public ID via the homepage. */ }
        // The public c6 route resolves numeric IDs; c.y's older route requires a different web session.
        // No login cookies are necessary for this public metadata lookup.
        val data = SourceHttp.json(
            "https://c6.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg?format=json&cid=205360838&ct=20&cv=4747474&userid=${account.userId}", REFERER)
        return data.obj("data")?.obj("creator")?.text("encrypt_uin")?.takeIf { it.isNotEmpty() }
            ?: throw SourceAccessException("QQ Music profile is unavailable. Please retry or log in again.")
    }

    internal fun cgi(module: String, method: String, params: JsonObject, account: NativeAccount? = NativeAccounts.get(source)): JsonObject =
        musicu(module, method, params, account, 19, 2201)

    /** musicu.fcg 请求；[ct] / [cv] / [platform] 是客户端类型（有的接口只认网页版或别的客户端） */
    internal fun musicu(module: String, method: String, params: JsonObject, account: NativeAccount?, ct: Int, cv: Int, platform: String = ""): JsonObject {
        val payload = JsonObject().apply {
            add("comm", JsonObject().apply {
                addProperty("ct", ct); addProperty("cv", cv)
                if (platform.isNotEmpty()) addProperty("platform", platform)
                if (account != null) {
                    val key = NativeAccounts.cookie(account.cookies, "qqmusic_key")
                    addProperty("uin", account.userId); addProperty("authst", key)
                    addProperty("g_tk", NativeAccounts.hash33(key)); addProperty("tmeLoginType", account.loginType)
                }
            })
            add("req_0", JsonObject().apply { addProperty("module", module); addProperty("method", method); add("param", params) })
        }
        val root = AuthHttp.request(source, "https://u.y.qq.com/cgi-bin/musicu.fcg",
            account?.cookies ?: java.net.CookieManager(), payload.toString()).json()
        val block = root.obj("req_0")
        val data = block?.obj("data")
        if (!root.has("code") || root.number("code") != 0L || block == null || !block.has("code") || block.number("code") != 0L ||
            (data != null && data.has("code") && data.number("code") != 0L)) {
            // 只记接口名和错误码，不记账号 / 歌曲信息
            me.sorihiko.dango.DangoLogger.warn("QQ Music request failed: {}.{} code={} req={} data={} login={}", module, method,
                root.number("code"), block?.number("code") ?: -1, data?.number("code") ?: -1, account != null)
            throw SourceAccessException("QQ Music request failed. Please retry or log in again.")
        }
        return data ?: throw SourceAccessException("QQ Music returned an incomplete response. Please retry.")
    }

    private fun json(url: String): JsonObject {
        val account = NativeAccounts.get(source)
        return if (account == null) SourceHttp.json(url, REFERER) else AuthHttp.request(source, url, account.cookies).json()
    }

    override fun search(query: String): List<NeteaseTrack> {
        val response = json("https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&p=1&n=40&w=${SourceHttp.enc(query)}")
        check(response.number("code") == 0L) { "QQ search rejected" }
        return parseSearch(response)
    }

    internal fun parseSearch(response: JsonObject): List<NeteaseTrack> {
        val list = response.getAsJsonObject("data")?.getAsJsonObject("song")?.getAsJsonArray("list") ?: return emptyList()
        return list.mapNotNull { entry -> parseTrack(entry.asJsonObject) }
    }

    internal fun parseTrack(song: JsonObject): NeteaseTrack? {
        val mid = song.text("songmid").ifEmpty { song.text("mid") }
        if (!mid.matches(Regex("[A-Za-z0-9]{1,64}"))) return null
        val album = song.text("albummid").ifEmpty { song.obj("album")?.text("mid").orEmpty() }
        return NeteaseTrack(
                MusicSources.stableId(source, mid), cleanSourceText(song.text("songname").ifEmpty { song.text("title").ifEmpty { song.text("name") } }),
                song.getAsJsonArray("singer")?.map { cleanSourceText(it.asJsonObject.text("name")) } ?: emptyList(),
                song.number("interval") * 1000,
                if (album.isEmpty()) "" else "https://y.gtimg.cn/music/photo_new/T002R300x300M000$album.jpg",
                source, mid, song.text("strMediaMid").ifEmpty { song.text("media_mid").ifEmpty { song.obj("file")?.text("media_mid").orEmpty().ifEmpty { mid } } }, album,
        ).apply {
            artistIds = song.getAsJsonArray("singer")?.map { if (it.isJsonObject) it.asJsonObject.text("mid") else "" } ?: emptyList()
            sourceSongId = song.number("songid").takeIf { it > 0 } ?: song.number("id").takeIf { it > 0 } ?: 0L
            if (album.isNotEmpty()) albumName = cleanSourceText(song.text("albumname").ifEmpty { song.obj("album")?.let { it.text("name").ifEmpty { it.text("title") } }.orEmpty() })
        }
    }

    override fun songUrl(track: NeteaseTrack): NeteaseApi.SongUrl? =
        QqPlayback().resolve(track, NativeAccounts.get(source))

    override fun lyrics(track: NeteaseTrack): Lyrics? {
        try {
            val data = cgi("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", JsonObject().apply {
                addProperty("songMid", track.nativeId); addProperty("type", 1)
                for (key in listOf("lrc_t", "qrc_t", "roma", "roma_t", "trans_t")) addProperty(key, 0)
                addProperty("trans", 1)
                addProperty("crypt", 1); addProperty("qrc", 1)
            })
            val lines = QqLyrics.decode(data.text("lyric"))
            if (lines.isNotEmpty()) return Lyrics(LyricsProvider.withTranslation(lines, translation(data.text("trans"))), source.label)
        } catch (_: Exception) { /* Songs without QRC still use the ordinary line-timed lyric endpoint. */ }
        val root = json("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?format=json&nobase64=1&songmid=${SourceHttp.enc(track.nativeId)}")
        val lines = LyricsProvider.parseLrc(root.text("lyric"))
        return if (lines.isEmpty()) null else Lyrics(LyricsProvider.withTranslation(lines, translation(root.text("trans"))), source.label)
    }

    /** QQ 的翻译是普通 LRC（PlayLyricInfo 里和 QRC 一样加了密），解不出来就当没有 */
    private fun translation(value: String): List<me.sorihiko.dango.lyrics.LyricLine> = try {
        if (value.isBlank()) emptyList() else LyricsProvider.parseLrc(QqLyrics.plaintext(value))
    } catch (_: Exception) {
        emptyList()
    }
}
