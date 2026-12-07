package me.sorihiko.dango.music

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import me.sorihiko.dango.DangoLogger
import java.util.concurrent.Executors

/**
 * 玩家自己的 Spotify App（Spotify Connect）：读正在放什么、转发播放 / 暂停 / 切歌 / 拖进度，
 * 在 Dango 里点 Spotify 的歌时让它从这首开始放。
 *
 * 声音是 Spotify App 放的（电脑、手机都行），Dango 只显示歌词、封面和 HUD；控制播放要 Spotify Premium。
 * 和 [SystemMedia] 一样，Dango 自己没在放歌时 [MusicPlayer] 把这里当成"别的播放器"显示。
 */
object SpotifyConnect {
    private val TRACK_ID = Regex("[A-Za-z0-9]{22}")

    /** 模块开着（每 tick 写） */
    @Volatile var enabled = false
        set(v) { field = v; if (v) ensureThread() }
    /** 设置"显示 Spotify 正在放的歌"：不是从 Dango 开始放的也显示 */
    @Volatile var showOthers = true

    /** 正在放的歌（播客单集的 nativeId 以 episode: 开头） */
    @Volatile var track: NeteaseTrack? = null
        private set
    @Volatile var playing = false
        private set
    @Volatile var deviceName = ""
        private set

    @Volatile private var basePos = 0L
    @Volatile private var baseAt = 0L
    @Volatile private var endMs = 0L
    /** 刚发过命令：Spotify 一两秒内可能还报旧状态，先别拿它覆盖 */
    @Volatile private var holdUntil = 0L
    /** 这次是 Dango 让 Spotify 放的（切到别的音源也继续显示） */
    @Volatile private var ours = false
    @Volatile private var shuffleState: Boolean? = null

    val positionMs: Long
        get() {
            if (track == null) return 0L
            var p = basePos + (if (playing) System.currentTimeMillis() - baseAt else 0L)
            if (durationMs > 0) p = p.coerceAtMost(durationMs)
            return p.coerceAtLeast(0L)
        }
    val durationMs: Long get() = endMs.takeIf { it > 0 } ?: track?.durationMs ?: 0L

    // ---------------------------------------------------------------- 给界面的提示

    @Volatile private var notice = ""
    @Volatile private var noticeAt = 0L

    /** 出错时的提示（英文原文），取一次就清掉 */
    fun takeNotice(): String? {
        val n = notice
        if (n.isEmpty()) return null
        notice = ""
        return n.takeIf { System.currentTimeMillis() - noticeAt < 10_000L }
    }

    private fun tell(e: Exception) {
        notice = if (e is SourceAccessException) e.message.orEmpty() else "Could not reach Spotify. Check your network and try again."
        noticeAt = System.currentTimeMillis()
        if (e !is SourceAccessException) DangoLogger.warn("Spotify Connect: {}", e.javaClass.simpleName)
    }

    // ---------------------------------------------------------------- 控制

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Dango-Spotify-Control").apply { isDaemon = true } }

    private fun command(method: String, path: String, body: JsonObject? = null) = worker.execute {
        try {
            val res = SpotifyHttp.call(method, path, body)
            if (!res.ok) throw SpotifyHttp.error(res)
        } catch (e: Exception) {
            tell(e)
            holdUntil = 0L
        }
        poke(350L)
    }

    fun togglePause() {
        val now = System.currentTimeMillis()
        if (playing) {
            basePos += now - baseAt
            playing = false
            command("PUT", "/me/player/pause")
        } else {
            playing = true
            command("PUT", "/me/player/play")
        }
        baseAt = now
        holdUntil = now + 1500L
    }

    fun next() = command("POST", "/me/player/next")
    fun prev() = command("POST", "/me/player/previous")

    fun seek(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        basePos = target
        baseAt = System.currentTimeMillis()
        holdUntil = baseAt + 1500L
        command("PUT", "/me/player/seek?position_ms=$target")
    }

    /** Dango 开始放自己的歌：Spotify 那边在放的话先停下，免得两边一起响 */
    fun pauseForLocal() {
        if (!playing || track == null) return
        playing = false
        ours = false
        command("PUT", "/me/player/pause")
    }

    /** 加到 Spotify 的播放队列（排在接下来要放的） */
    fun addToQueue(t: NeteaseTrack) {
        if (!TRACK_ID.matches(t.nativeId)) return
        command("POST", "/me/player/queue?uri=" + SourceHttp.enc("spotify:track:${t.nativeId}"))
    }

    /** 从 [tracks] 的第 [index] 首开始在 Spotify 里放（最多带上前后 100 首，之后的由 Spotify 接着放） */
    fun play(tracks: List<NeteaseTrack>, index: Int, shuffle: Boolean) {
        val wanted = tracks.getOrNull(index) ?: return
        val list = tracks.filter { it.source == MusicSource.SPOTIFY && TRACK_ID.matches(it.nativeId) }
        val idx = list.indexOfFirst { it.key == wanted.key }.takeIf { it >= 0 } ?: return
        val start = (idx - 20).coerceAtLeast(0)
        val window = list.subList(start, (start + 100).coerceAtMost(list.size))
        val body = JsonObject().apply {
            add("uris", JsonArray().apply { window.forEach { add(com.google.gson.JsonPrimitive("spotify:track:${it.nativeId}")) } })
            add("offset", JsonObject().apply { addProperty("position", idx - start) })
            addProperty("position_ms", 0)
        }
        val previous = track
        val now = System.currentTimeMillis()
        track = wanted
        endMs = wanted.durationMs
        basePos = 0L
        baseAt = now
        playing = true
        ours = true
        holdUntil = now + 3000L
        ensureThread()
        worker.execute {
            try {
                var res = SpotifyHttp.call("PUT", "/me/player/play", body)
                if (!res.ok && (res.reason == "NO_ACTIVE_DEVICE" || res.code == 404)) {
                    val device = findDevice() ?: throw SourceAccessException("No Spotify device found. Open Spotify on this computer or your phone, then try again.")
                    res = SpotifyHttp.call("PUT", "/me/player/play?device_id=" + SourceHttp.enc(device), body)
                }
                if (!res.ok) throw SpotifyHttp.error(res)
                if (shuffleState != shuffle) {
                    val s = SpotifyHttp.call("PUT", "/me/player/shuffle?state=$shuffle")
                    if (s.ok) shuffleState = shuffle
                }
                holdUntil = System.currentTimeMillis() + 1200L
            } catch (e: Exception) {
                tell(e)
                holdUntil = 0L
                if (track === wanted) {
                    track = previous
                    playing = false
                    ours = previous != null && ours
                }
            }
            poke(400L)
        }
    }

    /** 没有活动的设备：找一个能用的；一个都没有就试着打开 Spotify 桌面版，等它上线 */
    private fun findDevice(): String? {
        pickDevice()?.let { return it }
        if (!SpotifyAuth.openInBrowser("spotify:")) return null
        for (i in 0 until 12) {
            try { Thread.sleep(1000) } catch (_: InterruptedException) { return null }
            pickDevice()?.let { return it }
        }
        return null
    }

    private fun pickDevice(): String? {
        val devices = SpotifyHttp.get("/me/player/devices").array("devices").mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
            .filter { it.text("id").isNotEmpty() && it.get("is_restricted")?.takeIf { e -> e.isJsonPrimitive }?.asBoolean != true }
        fun flag(o: JsonObject, k: String) = o.get(k)?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        return (devices.firstOrNull { flag(it, "is_active") } ?: devices.firstOrNull { it.text("type") == "Computer" } ?: devices.firstOrNull())?.text("id")
    }

    // ---------------------------------------------------------------- 读状态

    private val lock = Object()
    @Volatile private var thread: Thread? = null
    @Volatile private var wakeAt = 0L

    private fun ensureThread() {
        if (thread != null) return
        synchronized(lock) {
            if (thread != null) return
            thread = Thread(::loop, "Dango-Spotify-Poll").apply { isDaemon = true; start() }
        }
    }

    /** 过 [delayMs] 毫秒马上读一次状态（发完命令后） */
    private fun poke(delayMs: Long) = synchronized(lock) {
        wakeAt = System.currentTimeMillis() + delayMs
        lock.notifyAll()
    }

    private val wanted: Boolean
        get() = enabled && SpotifyAuth.loggedIn && (showOthers || ours || MusicSources.selected == MusicSource.SPOTIFY)

    private fun loop() {
        var failures = 0
        while (true) {
            var wait = 1000L
            if (!wanted) {
                if (track != null) clear()
            } else {
                try {
                    refresh()
                    failures = 0
                    wait = if (playing) 2000L else 5000L
                } catch (e: SourceAccessException) {
                    // 登录失效之类：慢一点再试
                    failures++
                    wait = 15_000L
                    if (failures == 1) DangoLogger.warn("Spotify Connect: {}", e.message.orEmpty())
                } catch (e: Exception) {
                    failures++
                    wait = (3000L * failures).coerceAtMost(30_000L)
                }
            }
            synchronized(lock) {
                val until = System.currentTimeMillis() + wait
                while (true) {
                    val now = System.currentTimeMillis()
                    val target = if (wakeAt > now) minOf(until, wakeAt) else until
                    if (wakeAt in 1..now) { wakeAt = 0L; break }
                    if (now >= target) break
                    try { lock.wait(target - now) } catch (_: InterruptedException) { return }
                }
            }
        }
    }

    private fun refresh() {
        val sent = System.currentTimeMillis()
        val res = SpotifyHttp.call("GET", "/me/player?additional_types=episode")
        val now = System.currentTimeMillis()
        if (now < holdUntil) return
        if (res.code == 204 || (res.ok && res.body == null)) {
            if (track != null) clear()
            ours = false
            return
        }
        if (!res.ok) throw SpotifyHttp.error(res)
        val o = res.json
        val item = o.obj("item")
        val parsed = item?.let(::parseItem)
        if (parsed == null) {
            if (track != null) clear()
            return
        }
        val old = track
        if (old == null || old.key != parsed.key) track = parsed
        endMs = item.number("duration_ms")
        playing = o.get("is_playing")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        basePos = o.number("progress_ms") + if (playing) (now - sent) / 2 else 0L
        baseAt = now
        shuffleState = o.get("shuffle_state")?.takeIf { it.isJsonPrimitive }?.asBoolean
        deviceName = o.obj("device")?.text("name").orEmpty()
    }

    private fun parseItem(item: JsonObject): NeteaseTrack? {
        if (item.text("type") == "episode") {
            val id = item.text("id").takeIf { it.isNotEmpty() } ?: return null
            val show = item.obj("show")
            return NeteaseTrack(MusicSources.stableId(MusicSource.SPOTIFY, "episode:$id"), item.text("name"),
                listOfNotNull(show?.text("name")?.takeIf { it.isNotEmpty() }), item.number("duration_ms"),
                SpotifyMusicSource.image(item.array("images").takeIf { it.size() > 0 } ?: show?.array("images") ?: JsonArray()),
                MusicSource.SPOTIFY, "episode:$id")
        }
        return SpotifyMusicSource.parseTrack(item)
    }

    private fun clear() {
        track = null
        playing = false
        endMs = 0L
        basePos = 0L
        deviceName = ""
    }

    /** 退出登录 */
    fun reset() {
        clear()
        ours = false
        shuffleState = null
        holdUntil = 0L
    }
}
