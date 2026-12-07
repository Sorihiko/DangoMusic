package me.sorihiko.dango.music

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider
import java.util.concurrent.ConcurrentHashMap

/**
 * Spotify 音源：曲库、歌单、红心走 Spotify Web API；播放交给玩家自己的 Spotify App（见 [SpotifyConnect]），
 * 所以 [songUrl] 永远是 null，[MusicPlayer] 遇到 Spotify 的歌会改成让 Spotify 去放。
 *
 * 歌词 Spotify 不开放：先查 LRCLIB（按歌名、歌手、专辑、时长），查不到再去网易云配同一首歌。
 *
 * 2026 年起开发模式的 App 只能用一部分接口（搜索一页最多 10 条、别人的歌单只给信息不给歌、歌单的歌改叫 items……），
 * 新旧接口都试一下。
 */
object SpotifyMusicSource : MusicSourceApi {
    override val source = MusicSource.SPOTIFY

    const val LIKED_ID = -163101L
    const val TOP_ID = -163102L
    const val RECENT_ID = -163103L

    private val TRACK_ID = Regex("[A-Za-z0-9]{22}")

    /** 歌单 / 专辑在界面里只有 Long 的 ID：记下对应的 Spotify ID */
    private val refs = ConcurrentHashMap<Long, String>()

    private fun ref(kind: String, id: String): Long {
        val key = MusicSources.stableId(source, "$kind:$id")
        refs[key] = "$kind:$id"
        return key
    }

    private fun requireLogin(what: String) {
        if (!SpotifyAuth.loggedIn) throw SourceAccessException("Log in to Spotify to $what.")
    }

    // ---------------------------------------------------------------- 解析

    internal fun image(images: JsonArray): String {
        val list = images.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }.filter { it.text("url").isNotEmpty() }
        if (list.isEmpty()) return ""
        // 封面墙要的大概 300px：比 200 大的里面最小的那张
        return (list.filter { it.number("width") in 200..700 }.minByOrNull { it.number("width") } ?: list.first()).text("url")
    }

    /** Spotify 的歌（完整的或者专辑里简化的）；本地文件、播客单集、下架的返回 null */
    internal fun parseTrack(o: JsonObject, album: JsonObject? = null): NeteaseTrack? {
        if (o.text("type").let { it.isNotEmpty() && it != "track" } || o.get("is_local")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) return null
        val id = o.text("id").takeIf { TRACK_ID.matches(it) } ?: return null
        val al = o.obj("album") ?: album
        val artists = o.array("artists").mapNotNull { if (it.isJsonObject) it.asJsonObject else null }.filter { it.text("name").isNotEmpty() }
        return NeteaseTrack(MusicSources.stableId(source, id), o.text("name"), artists.map { it.text("name") }, o.number("duration_ms"),
            al?.let { image(it.array("images")) }.orEmpty(), source, id, id, al?.text("id").orEmpty()).apply {
            artistIds = artists.map { it.text("id") }
            albumName = al?.text("name").orEmpty()
        }
    }

    private fun playlist(o: JsonObject, me: String): NeteasePlaylist? {
        val id = o.text("id").takeIf { it.isNotEmpty() } ?: return null
        val owner = o.obj("owner")?.text("id").orEmpty()
        val total = (o.obj("items") ?: o.obj("tracks"))?.number("total") ?: 0L
        val collaborative = o.get("collaborative")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        return NeteasePlaylist(ref("playlist", id), o.text("name"), total.toInt(), image(o.array("images")),
            owned = owner == me || collaborative)
    }

    private fun albumEntry(o: JsonObject): NeteasePlaylist? {
        val id = o.text("id").takeIf { it.isNotEmpty() } ?: return null
        return NeteasePlaylist(ref("album", id), o.text("name"), o.number("total_tracks").toInt(), image(o.array("images")), false, album = true)
    }

    /** 跟着 next 往下翻，最多 [maxPages] 页 */
    private fun pages(first: String, maxPages: Int, each: (JsonObject) -> Unit) {
        var url: String? = first
        var n = 0
        while (url != null && n++ < maxPages) {
            val page = SpotifyHttp.get(url)
            page.array("items").forEach { if (it.isJsonObject) each(it.asJsonObject) }
            url = page.text("next").takeIf { it.startsWith("https://api.spotify.com/") }
        }
    }

    // ---------------------------------------------------------------- 曲库

    override fun search(query: String): List<NeteaseTrack> {
        requireLogin("search")
        val out = ArrayList<NeteaseTrack>()
        // 开发模式下一页最多 10 条：翻 3 页
        for (offset in 0 until 30 step 10) {
            val res = try { SpotifyHttp.get("/search?type=track&limit=10&offset=$offset&q=${SourceHttp.enc(query)}") }
                catch (e: SourceAccessException) { if (offset == 0) throw e else break }
            val items = res.obj("tracks")?.array("items") ?: break
            items.forEach { if (it.isJsonObject) parseTrack(it.asJsonObject)?.let(out::add) }
            if (items.size() < 10) break
        }
        return out.distinctBy { it.key }
    }

    override fun playlists(): List<NeteasePlaylist> {
        if (!SpotifyAuth.loggedIn) return emptyList()
        val me = SpotifyAuth.userId
        val out = ArrayList<NeteasePlaylist>()
        out += NeteasePlaylist(LIKED_ID, I18n.text("Liked Songs"), 0, "", true)
        pages("/me/playlists?limit=50", 4) { o -> playlist(o, me)?.let(out::add) }
        return out
    }

    override fun recommend(): List<NeteasePlaylist> {
        if (!SpotifyAuth.loggedIn) return emptyList()
        return listOf(
            NeteasePlaylist(TOP_ID, I18n.text("Your top tracks"), 0, "", false),
            NeteasePlaylist(RECENT_ID, I18n.text("Recently played"), 0, "", false),
        )
    }

    override fun playlistTracks(id: Long): List<NeteaseTrack> {
        requireLogin("read your library")
        val out = ArrayList<NeteaseTrack>()
        when (id) {
            LIKED_ID -> pages("/me/tracks?limit=50", 20) { o -> o.obj("track")?.let(::parseTrack)?.let(out::add) }
            TOP_ID -> SpotifyHttp.get("/me/top/tracks?limit=50&time_range=short_term").array("items")
                .forEach { if (it.isJsonObject) parseTrack(it.asJsonObject)?.let(out::add) }
            RECENT_ID -> SpotifyHttp.get("/me/player/recently-played?limit=50").array("items")
                .forEach { if (it.isJsonObject) it.asJsonObject.obj("track")?.let(::parseTrack)?.let(out::add) }
            else -> {
                val ref = refs[id] ?: throw SourceAccessException("Spotify could not find this item.")
                val spotifyId = ref.substringAfter(':')
                if (ref.startsWith("album:")) albumTracks(spotifyId, out) else playlistItems(spotifyId, out)
            }
        }
        return out.distinctBy { it.key }
    }

    private fun albumTracks(id: String, out: MutableList<NeteaseTrack>) {
        val album = SpotifyHttp.get("/albums/$id")
        val page = album.obj("tracks") ?: return
        page.array("items").forEach { if (it.isJsonObject) parseTrack(it.asJsonObject, album)?.let(out::add) }
        val next = page.text("next")
        if (next.startsWith("https://api.spotify.com/")) pages(next, 10) { o -> parseTrack(o, album)?.let(out::add) }
    }

    private fun playlistItems(id: String, out: MutableList<NeteaseTrack>) {
        val each = { o: JsonObject -> (o.obj("item") ?: o.obj("track"))?.let(::parseTrack)?.let { out.add(it) }; Unit }
        val first = SpotifyHttp.call("GET", "/playlists/$id/items?limit=50")
        when {
            first.ok -> {
                first.json.array("items").forEach { if (it.isJsonObject) each(it.asJsonObject) }
                val next = first.json.text("next")
                if (next.startsWith("https://api.spotify.com/")) pages(next, 40, each)
            }
            first.code == 404 -> pages("/playlists/$id/tracks?limit=50", 40, each)   // 还没换到新接口的
            first.code == 403 -> throw SourceAccessException("Spotify only lets this app read playlists you own or collaborate on.")
            else -> throw SpotifyHttp.error(first)
        }
    }

    // ---------------------------------------------------------------- 歌手 / 专辑

    override val hasArtists get() = SpotifyAuth.loggedIn

    override fun artist(id: String): SourceArtist? {
        if (!SpotifyAuth.loggedIn || id.isEmpty()) return null
        val a = SpotifyHttp.get("/artists/${SourceHttp.enc(id)}")
        val name = a.text("name")
        val genres = a.array("genres").mapNotNull { if (it.isJsonPrimitive) it.asString else null }
        // 热门歌曲：开发模式可能没有 top-tracks，那就按歌手名搜
        val hot = try {
            SpotifyHttp.get("/artists/${SourceHttp.enc(id)}/top-tracks").array("tracks").mapNotNull { if (it.isJsonObject) parseTrack(it.asJsonObject) else null }
        } catch (_: SourceAccessException) { emptyList() }.ifEmpty {
            try { search("artist:\"$name\"").filter { id in it.artistIds } } catch (_: SourceAccessException) { emptyList() }
        }
        return SourceArtist(source, id, name, image(a.array("images")), emptyList(), genres.joinToString(" · "), 0, 0, hot)
    }

    override fun artistAlbums(id: String): List<NeteasePlaylist> {
        if (!SpotifyAuth.loggedIn || id.isEmpty()) return emptyList()
        val out = ArrayList<NeteasePlaylist>()
        pages("/artists/${SourceHttp.enc(id)}/albums?include_groups=album,single&limit=10", 5) { o -> albumEntry(o)?.let(out::add) }
        return out
    }

    override fun findArtist(name: String): String {
        if (!SpotifyAuth.loggedIn || name.isBlank()) return ""
        val items = SpotifyHttp.get("/search?type=artist&limit=5&q=${SourceHttp.enc(name)}").obj("artists")?.array("items") ?: return ""
        val list = items.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
        return (list.firstOrNull { it.text("name").equals(name, ignoreCase = true) } ?: list.firstOrNull())?.text("id").orEmpty()
    }

    override fun albumOf(track: NeteaseTrack): NeteasePlaylist? {
        if (track.source != source || track.albumId.isEmpty()) return null
        return NeteasePlaylist(ref("album", track.albumId), MusicSources.albumTitle(track), 0, track.coverUrl, false, album = true)
    }

    override val hasSavedAlbums get() = true
    override fun savedAlbums(): List<NeteasePlaylist> {
        if (!SpotifyAuth.loggedIn) return emptyList()
        val out = ArrayList<NeteasePlaylist>()
        pages("/me/albums?limit=50", 4) { o -> o.obj("album")?.let(::albumEntry)?.let(out::add) }
        return out
    }

    // ---------------------------------------------------------------- 红心 / 加歌单

    override val canLike get() = SpotifyAuth.loggedIn

    override fun likedState(track: NeteaseTrack): Boolean {
        if (track.source != source || !SpotifyAuth.loggedIn) return false
        val uri = SourceHttp.enc("spotify:track:${track.nativeId}")
        // 新接口 /me/library/contains?uris=，旧的 /me/tracks/contains?ids=
        var res = SpotifyHttp.call("GET", "/me/library/contains?uris=$uri")
        if (res.code == 404 || res.code == 403) res = SpotifyHttp.call("GET", "/me/tracks/contains?ids=${track.nativeId}")
        if (!res.ok) throw SpotifyHttp.error(res)
        val arr = res.body?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        return arr.size() > 0 && arr[0].isJsonPrimitive && arr[0].asBoolean
    }

    override fun setLiked(track: NeteaseTrack, like: Boolean) {
        if (track.source != source) throw SourceAccessException("This song is not from Spotify.")
        requireLogin("change Liked Songs")
        val method = if (like) "PUT" else "DELETE"
        var res = SpotifyHttp.call(method, "/me/library?uris=" + SourceHttp.enc("spotify:track:${track.nativeId}"))
        if (res.code == 404 || res.code == 403) res = SpotifyHttp.call(method, "/me/tracks?ids=${track.nativeId}")
        if (!res.ok) throw SourceAccessException(if (like) "Could not add to Liked songs. Please retry." else "Could not remove from Liked songs. Please retry.")
    }

    override val canAddToPlaylist get() = SpotifyAuth.loggedIn
    override fun editablePlaylists() = playlists().filter { it.owned && it.id != LIKED_ID }

    override fun addToPlaylist(playlist: NeteasePlaylist, track: NeteaseTrack): Boolean {
        if (track.source != source) throw SourceAccessException("This song is not from Spotify.")
        val ref = refs[playlist.id]?.takeIf { it.startsWith("playlist:") } ?: throw SourceAccessException("Spotify could not find this item.")
        val id = ref.substringAfter(':')
        // Spotify 歌单允许重复：先看看是不是已经在里面
        val existing = ArrayList<NeteaseTrack>()
        try { playlistItems(id, existing) } catch (_: SourceAccessException) {}
        if (existing.any { it.nativeId == track.nativeId }) return false
        val body = JsonObject().apply { add("uris", JsonArray().apply { add(com.google.gson.JsonPrimitive("spotify:track:${track.nativeId}")) }) }
        var res = SpotifyHttp.call("POST", "/playlists/$id/items", body)
        if (res.code == 404) res = SpotifyHttp.call("POST", "/playlists/$id/tracks", body)
        if (!res.ok) throw SpotifyHttp.error(res)
        return true
    }

    // ---------------------------------------------------------------- 播放 / 歌词

    /** Spotify 不给音频地址；播放走 [SpotifyConnect] */
    override fun songUrl(track: NeteaseTrack): NeteaseApi.SongUrl? = null

    override fun lyrics(track: NeteaseTrack): Lyrics? {
        // 播客单集没有歌词
        if (track.name.isBlank() || !TRACK_ID.matches(track.nativeId)) return null
        lrclib(track)?.let { return it }
        // LRCLIB 没有：去网易云找同一首歌（不用登录）
        return try {
            SystemMedia.match(track.name, track.artists.joinToString(" "), track.durationMs, MusicSource.NETEASE)?.let { NeteaseApi.lyrics(it) }
        } catch (e: Exception) {
            DangoLogger.warn("Spotify lyrics fallback failed: {}", e.javaClass.simpleName)
            null
        }
    }

    private fun lrclib(track: NeteaseTrack): Lyrics? {
        val artist = track.artists.firstOrNull().orEmpty()
        val base = "https://lrclib.net/api/"
        val exact = SpotifyHttp.publicJson(base + "get?track_name=" + SourceHttp.enc(track.name) + "&artist_name=" + SourceHttp.enc(artist) +
            (if (track.albumName.isNotEmpty()) "&album_name=" + SourceHttp.enc(track.albumName) else "") +
            (if (track.durationMs > 0) "&duration=" + (track.durationMs / 1000) else ""))
        val candidates = ArrayList<JsonObject>()
        exact?.takeIf { it.isJsonObject }?.let { candidates += it.asJsonObject }
        if (candidates.none { it.text("syncedLyrics").isNotBlank() }) {
            SpotifyHttp.publicJson(base + "search?track_name=" + SourceHttp.enc(track.name) + "&artist_name=" + SourceHttp.enc(artist))
                ?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { e ->
                    val o = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                    val secs = o.text("duration").toDoubleOrNull() ?: 0.0
                    if (track.durationMs <= 0 || kotlin.math.abs(secs * 1000 - track.durationMs) < 4000) candidates += o
                }
        }
        val synced = candidates.firstOrNull { it.text("syncedLyrics").isNotBlank() }?.text("syncedLyrics") ?: return null
        val lines = LyricsProvider.parseLrc(synced)
        return if (lines.isEmpty()) null else Lyrics(lines, "LRCLIB")
    }
}
