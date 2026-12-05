package me.sorihiko.dango.music

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap

/** QQ Music library; the only write is adding a song to the user's own playlist. UI IDs keep charts, playlists and private liked lists separate. */
internal class QqCatalog(private val call: (String, String, JsonObject, NativeAccount?) -> JsonObject,
    private val profileId: (NativeAccount) -> String) {
    /** [write] = 自建歌单的 dirId（1..199），往里加歌用；不能写的是 0 */
    private class Ref(val id: Long, val chart: Boolean, val dir: Int = 0, val owner: String = "", val write: Int = 0)
    private val refs = ConcurrentHashMap<Long, Ref>()
    @Volatile var warning = ""
        private set
    private fun params(vararg pairs: Pair<String, Any>) = JsonObject().apply {
        for ((key, value) in pairs) when (value) {
            is Number -> addProperty(key, value)
            is Boolean -> addProperty(key, value)
            else -> addProperty(key, value.toString())
        }
    }

    fun recommend(): List<NeteasePlaylist> {
        val data = call("music.playlist.PlaylistSquare", "GetRecommendFeed", params("From" to 0, "Size" to 30), NativeAccounts.get(MusicSource.QQ))
        return data.array("List").mapNotNull { it.asJsonObject.obj("Playlist")?.obj("basic")?.let { basic -> playlist(basic, false) } }
    }

    fun charts(): List<NeteasePlaylist> {
        val data = call("music.musicToplist.Toplist", "GetAll", JsonObject(), null)
        return data.array("group").flatMap { group -> group.asJsonObject.array("toplist").mapNotNull { item ->
            val top = item.asJsonObject
            val native = top.number("topId").takeIf { it > 0 } ?: return@mapNotNull null
            val id = MusicSources.stableId(MusicSource.QQ, "chart:$native")
            refs[id] = Ref(native, true)
            NeteasePlaylist(id, cleanSourceText(top.text("title")), top.number("totalNum").toInt(),
                top.text("frontPicUrl").ifEmpty { top.text("headPicUrl") }, false)
        } }.distinctBy { it.id }
    }

    fun playlists(): List<NeteasePlaylist> {
        warning = ""
        val account = NativeAccounts.get(MusicSource.QQ) ?: return emptyList()
        val created = call("music.musicasset.PlaylistBaseRead", "GetPlaylistByUin", params("uin" to account.userId), account)
        val own = created.array("v_playlist").mapNotNull { playlist(it.asJsonObject, true, account.userId) }.toMutableList()
        // The liked directory may not have a public tid. It is addressed by its owner and dirid=201.
        val likedId = MusicSources.stableId(MusicSource.QQ, "liked:${account.userId}")
        if (own.none { it.id == likedId }) {
            val id = MusicSources.stableId(MusicSource.QQ, "liked:${account.userId}")
            refs[id] = Ref(0, false, 201, account.userId)
            own.add(0, NeteasePlaylist(id, "我喜欢", 0, "", true))
        }
        val favorites = mutableListOf<NeteasePlaylist>()
        val orderedOwn = own.sortedBy { if (it.id == likedId) 0 else 1 }
        val encrypted = try { profileId(account) } catch (_: Exception) {
            warning = "Your playlists loaded, but QQ Music favorites could not be read. Please retry or log in again."
            return orderedOwn
        }
        var offset = 0
        repeat(100) {
            val page = try { call("music.musicasset.PlaylistFavRead", "CgiGetPlaylistFavInfo",
                params("uin" to encrypted, "offset" to offset, "size" to 100), account) } catch (_: Exception) {
                warning = "Your playlists loaded, but QQ Music favorites could not be read. Please retry or log in again."
                return (orderedOwn + favorites).distinctBy { it.id }
            }
            val items = page.array("v_list")
            favorites += items.mapNotNull { playlist(it.asJsonObject, false) }
            offset += items.size()
            if (items.size() == 0 || page.number("hasmore") == 0L) return (orderedOwn + favorites).distinctBy { it.id }
        }
        throw SourceAccessException("QQ Music returned too many playlists. Please retry.")
    }

    private fun playlist(data: JsonObject, owned: Boolean, owner: String = ""): NeteasePlaylist? {
        val tid = data.number("tid").takeIf { it > 0 } ?: data.number("id")
        val dir = (if (data.has("dirId")) data.number("dirId") else data.number("dirid")).toInt()
        if (tid <= 0 && !(owned && dir == 201)) return null
        val liked = owned && dir == 201
        val id = MusicSources.stableId(MusicSource.QQ, if (liked) "liked:$owner" else "playlist:$tid")
        refs[id] = Ref(tid.coerceAtLeast(0), false, if (liked && tid <= 0) 201 else 0, if (owned) owner else "",
            if (owned && dir in 1..199) dir else 0)
        val cover = data.obj("cover")
        return NeteasePlaylist(id, cleanSourceText(data.text("title").ifEmpty { data.text("dirName").ifEmpty { data.text("name").ifEmpty { if (liked) "我喜欢" else "QQ Music" } } }),
            data.number("song_cnt").takeIf { it > 0 }?.toInt() ?: (if (data.has("songNum")) data.number("songNum") else data.number("songnum")).toInt(),
            data.text("picurl").ifEmpty { data.text("picUrl").ifEmpty { data.text("logo").ifEmpty { cover?.text("default_url").orEmpty().ifEmpty { cover?.text("medium_url").orEmpty().ifEmpty { data.text("bigpicUrl") } } } } }, owned)
    }

    /** 每日 30 首（每天换一张歌单）：记下今天这张，之后按 [id] 读歌 */
    fun registerDaily(id: Long, disstid: Long, owner: String) {
        refs[id] = Ref(disstid, false, 0, owner)
    }

    /** 收藏的专辑（要登录） */
    fun savedAlbums(): List<NeteasePlaylist> {
        val account = NativeAccounts.get(MusicSource.QQ) ?: return emptyList()
        val encrypted = profileId(account)
        val out = LinkedHashMap<Long, NeteasePlaylist>()
        var offset = 0
        repeat(20) {
            val page = call("music.musicasset.AlbumFavRead", "CgiGetAlbumFavInfo",
                params("euin" to encrypted, "offset" to offset, "size" to 100), account)
            val items = page.array("v_list")
            for (item in items) {
                val al = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val mid = al.text("mid").ifEmpty { al.text("albummid").ifEmpty { al.text("pmid") } }
                val name = cleanSourceText(al.text("name").ifEmpty { al.text("albumname") })
                QqArtists.album(mid, name, al.number("songnum").toInt())?.let { out[it.id] = it }
            }
            offset += items.size()
            if (items.size() == 0 || page.number("hasmore") == 0L) return out.values.toList()
        }
        return out.values.toList()
    }

    /** 自己建的歌单（不含"我喜欢"，dirId 201） */
    fun editable(): List<NeteasePlaylist> {
        val account = NativeAccounts.get(MusicSource.QQ) ?: return emptyList()
        val created = call("music.musicasset.PlaylistBaseRead", "GetPlaylistByUin", params("uin" to account.userId), account)
        return created.array("v_playlist").mapNotNull { playlist(it.asJsonObject, true, account.userId) }
            .filter { (refs[it.id]?.write ?: 0) in 1..199 }
    }

    /** 往自建歌单里加一首：QQ 回的 dirId 是 0 表示什么都没变（本来就在里面） */
    fun add(playlist: NeteasePlaylist, songId: Long): Boolean {
        val account = NativeAccounts.get(MusicSource.QQ) ?: throw SourceAccessException("Log in to QQ Music first.")
        val ref = refs[playlist.id]?.takeIf { it.write in 1..199 && it.owner == account.userId }
            ?: throw SourceAccessException("Please reopen the playlist list and try again.")
        val song = JsonObject().apply { addProperty("songId", songId); addProperty("songType", 0) }
        val data = call("music.musicasset.PlaylistDetailWrite", "AddSonglist", JsonObject().apply {
            addProperty("dirId", ref.write); add("v_songInfo", JsonArray().apply { add(song) })
        }, account)
        return changed(data)
    }

    /** 写操作的回包：data.result.dirId 不是 0 = 真的改了；是 0 = 什么都没变（本来就在 / 本来就不在） */
    private fun changed(data: JsonObject): Boolean = (data.obj("result") ?: data).number("dirId") != 0L


    fun tracks(id: Long): List<NeteaseTrack> {
        val ref = refs[id] ?: throw SourceAccessException("Please reopen the playlist and try again.")
        val account = NativeAccounts.get(MusicSource.QQ)
        if (ref.owner.isNotEmpty() && account?.userId != ref.owner) throw SourceAccessException("Log in to QQ Music to read your playlists.")
        val songs = LinkedHashMap<String, NeteaseTrack>()
        var offset = 0
        repeat(200) {
            val page = if (ref.chart) call("music.musicToplist.Toplist", "GetDetail",
                params("topId" to ref.id, "offset" to offset, "num" to 100), account)
            else call("music.srfDissInfo.DissInfo", "CgiGetDiss",
                params("disstid" to ref.id, "dirid" to ref.dir, "song_begin" to offset, "song_num" to 100,
                    "userinfo" to true, "tag" to true, "orderlist" to true).apply {
                    if (ref.dir == 201 && account != null) addProperty("enc_host_uin", profileId(account))
                }, account)
            val list = page.array(if (ref.chart) "songInfoList" else "songlist")
            var added = 0
            for (item in list) QqMusicSource.parseTrack(item.asJsonObject)?.let { if (songs.put(it.key, it) == null) added++ }
            offset += list.size()
            val total = if (ref.chart) page.obj("data")?.number("totalNum") ?: 0 else page.number("total_song_num")
            TrackLoadProgress.report(songs.size, total.toInt())
            if (list.size() == 0 || (total > 0 && offset >= total) || (!ref.chart && page.number("hasmore") == 0L) || (ref.chart && list.size() < 100)) return songs.values.toList()
            if (added == 0) throw SourceAccessException("QQ Music repeated a playlist page. Please retry.")
            TrackLoadProgress.partial(songs.values.toList())
        }
        throw SourceAccessException("QQ Music returned too many songs. Please retry.")
    }
}

internal fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
internal fun JsonObject.array(key: String): JsonArray = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
