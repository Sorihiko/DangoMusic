package me.sorihiko.dango.musicui

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.MusicSource
import me.sorihiko.dango.music.MusicSources
import me.sorihiko.dango.music.NeteaseTrack
import me.sorihiko.dango.music.SystemMedia
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.Theme
import kotlin.math.max
import kotlin.math.min

/**
 * 歌曲列表里右键一首歌弹出的菜单：播放、下一首播放、加到播放列表、查看专辑、加到歌单（再点一下列出自己的歌单）、复制链接。
 * 用不了的项不显示（一起听的成员不能改队列；放别的播放器时不能加歌单；没有网页链接的音源不能复制）。
 * 鼠标点到菜单外面、按 Esc、滚轮都会关掉。
 */
internal class TrackMenu(private val ui: Ui) {

    /** 一项；label 为 null 时是分隔线 */
    private class Item(val label: String?, val more: Boolean = false, val action: (() -> Unit)? = null)

    var open = false
        private set
    private var track: NeteaseTrack? = null
    private var items: List<Item> = emptyList()
    private var ax = 0f
    private var ay = 0f
    /** 0 = 主菜单，1 = 选歌单 */
    private var stage = 0
    private var scroll = 0
    private val anim = Spring(380f, 28f)

    /** 菜单这一帧画在哪（关着时是空的） */
    var rect = LayoutBounds()
        private set

    /**
     * 在 (x, y) 打开 [t] 的菜单。[play] = 点"播放"时做的事（和左键点这一行一样）；
     * [inQueue] = 这是"正在播放"的队列页（歌本来就在队列里，不显示"加到播放列表"）；
     * [album] = 点"查看专辑"时做的事（null = 不显示这一项：不知道专辑，或者现在看的就是这张专辑）
     */
    fun openFor(t: NeteaseTrack, x: Float, y: Float, play: () -> Unit, inQueue: Boolean, album: (() -> Unit)? = null) {
        track = t
        ax = x
        ay = y
        stage = 0
        scroll = 0
        anim.x = 0f
        anim.v = 0f
        val list = ArrayList<Item>()
        list += Item(I18n.text("Play")) { close(); play() }
        if (MusicPlayer.canEditQueue) {
            list += Item(I18n.text("Play next")) {
                close()
                when (MusicPlayer.insertNext(t)) {
                    MusicPlayer.QueueAdd.ADDED -> notice("Will play next")
                    MusicPlayer.QueueAdd.ALREADY -> notice("This song is playing now")
                    else -> {}
                }
            }
            if (!inQueue) list += Item(I18n.text("Add to play queue")) {
                close()
                when (MusicPlayer.enqueue(t)) {
                    MusicPlayer.QueueAdd.ADDED -> notice("Added to the play queue")
                    MusicPlayer.QueueAdd.ALREADY -> notice("Already in the play queue")
                    else -> {}
                }
            }
        }
        val canAdd = MusicPlayer.libraryActions(t) && MusicSources.api(t.source).canAddToPlaylist
        val link = linkOf(t)
        if (canAdd || link != null || album != null) list += Item(null)
        if (album != null) list += Item(I18n.text("Go to album")) { close(); album() }
        if (canAdd) list += Item(I18n.text("Add to playlist"), more = true) {
            stage = 1
            scroll = 0
            Library.loadAddTargets(t.source)
        }
        if (link != null) list += Item(I18n.text("Copy link")) {
            close()
            DangoClient.platform.clipboard = link
            notice("Link copied")
        }
        items = list
        open = true
    }

    fun close() {
        open = false
    }

    private fun notice(key: String) = Library.showTemporaryStatus(I18n.text(key), 2_500L)

    /** 网页上能打开的歌曲地址；网易云、QQ 音乐和 Spotify 有，酷狗、云盘里的歌、别的播放器配不上的歌没有 */
    private fun linkOf(t: NeteaseTrack): String? {
        if (t.cloud || t.nativeId.startsWith(SystemMedia.PLACEHOLDER_PREFIX)) return null
        return when (t.source) {
            MusicSource.NETEASE -> if (t.id > 0) "https://music.163.com/song?id=${t.id}" else null
            MusicSource.QQ -> if (t.nativeId.matches(Regex("[A-Za-z0-9]{1,64}"))) "https://y.qq.com/n/ryqq/songDetail/${t.nativeId}" else null
            MusicSource.SPOTIFY -> when {
                t.nativeId.matches(Regex("[A-Za-z0-9]{22}")) -> "https://open.spotify.com/track/${t.nativeId}"
                t.nativeId.startsWith("episode:") -> "https://open.spotify.com/episode/${t.nativeId.removePrefix("episode:")}"
                else -> null
            }
            else -> null
        }
    }

    /** 画菜单（在所有东西最上面）。点击区域登记进 ui.hits，由外面挪到最前面 */
    fun draw(win: LayoutBounds) {
        val a = anim.tick(if (open) 1f else 0f).coerceIn(0f, 1f)
        if (a < 0.01f) {
            rect = LayoutBounds()
            return
        }
        val t = track ?: return
        val ctx = ui.ctx
        // 底下页面里攒着没画的字先画掉，菜单的底才盖得住它们
        ui.flushTextNow()

        val pad = 6f
        val rowH = 28f
        val sepH = 9f
        val lists = if (stage == 1 && Library.addTargetsSource == t.source) Library.addTargets else null
        val shownLists = min(MAX_ROWS, max(1, lists?.size ?: 1))
        val w = if (stage == 0) 176f else 224f
        val h = if (stage == 0) pad * 2 + items.sumOf { (if (it.label == null) sepH else rowH).toDouble() }.toFloat()
            else pad * 2 + rowH + sepH + shownLists * rowH
        // 默认在鼠标右下方，放不下就翻到左边 / 上面，最后夹在窗口里
        var x = if (ax + w > win.right - 6f) ax - w else ax
        var y = if (ay + h > win.bottom - 6f) ay - h else ay
        x = x.coerceIn(win.x + 6f, max(win.x + 6f, win.right - 6f - w))
        y = y.coerceIn(win.y + 6f, max(win.y + 6f, win.bottom - 6f - h))
        val r = LayoutBounds(x, y - (1f - a) * 4f, w, h)
        rect = r
        val live = open && a > 0.6f

        ctx.pushOpacity(a)
        Theme.drawPanel(ctx, r, 12f)
        var ry = r.y + pad
        val rx = r.x + pad
        val rw = r.width - pad * 2
        if (stage == 0) {
            for (it in items) {
                if (it.label == null) {
                    ui.card(LayoutBounds(rx + 6f, ry + sepH / 2f - 0.5f, rw - 12f, 1f), Theme.SEPARATOR, 0.5f)
                    ry += sepH
                    continue
                }
                val row = LayoutBounds(rx, ry, rw, rowH)
                drawRow(row, it.label, live)
                if (it.more) ui.icon("›", row.right - 12f, row.y + rowH / 2f, 13f, Theme.TEXT_TERTIARY)
                if (live) it.action?.let { act -> ui.hits += row to act }
                ry += rowH
            }
        } else {
            // 第一行：返回主菜单 + 这首歌的名字
            val head = LayoutBounds(rx, ry, rw, rowH)
            if (live && head.contains(ui.mx, ui.my)) ui.card(head, Theme.CARD_HOVER, 8f)
            ui.icon("‹", head.x + 12f, head.y + rowH / 2f, 13f, Theme.TEXT_SECONDARY)
            ui.text(ui.trim(t.name, rw - 36f, 11f, Theme.FONT_SEMIBOLD), head.x + 24f, head.y + rowH / 2f - 11f * 0.39f - 0.5f, 11f,
                Theme.TEXT_SECONDARY, Theme.FONT_SEMIBOLD)
            if (live) ui.hits += head to { stage = 0 }
            ry += rowH
            ui.card(LayoutBounds(rx + 6f, ry + sepH / 2f - 0.5f, rw - 12f, 1f), Theme.SEPARATOR, 0.5f)
            ry += sepH
            val tx = rx + 10f
            when {
                lists == null -> ui.text(I18n.text("Loading playlists…"), tx, ry + 8f, 11f, Theme.TEXT_TERTIARY, Theme.FONT_SEMIBOLD)
                lists.isEmpty() -> ui.text(I18n.text("No playlists of your own yet"), tx, ry + 8f, 11f, Theme.TEXT_TERTIARY, Theme.FONT_SEMIBOLD)
                else -> {
                    scroll = scroll.coerceIn(0, max(0, lists.size - MAX_ROWS))
                    val busy = Library.adding
                    for (i in 0 until shownLists) {
                        val pl = lists.getOrNull(scroll + i) ?: break
                        val row = LayoutBounds(rx, ry + i * rowH, rw, rowH)
                        val count = pl.trackCount.toString()
                        val cw = ui.width(count, 10f, Theme.FONT_SEMIBOLD)
                        drawRow(row, ui.trim(pl.name, rw - 28f - cw, 12f, Theme.FONT_SEMIBOLD), live && !busy, if (busy) Theme.TEXT_TERTIARY else Theme.TEXT_PRIMARY)
                        ui.text(count, row.right - 10f - cw, row.y + rowH / 2f - 10f * 0.39f - 0.5f, 10f, Theme.TEXT_TERTIARY, Theme.FONT_SEMIBOLD)
                        if (live && !busy) ui.hits += row to {
                            close()
                            Library.addToPlaylist(pl, t)
                        }
                    }
                    // 还有更多：右边一条细滚动条
                    if (lists.size > MAX_ROWS) {
                        val trackH = shownLists * rowH
                        val thumbH = max(16f, trackH * MAX_ROWS / lists.size)
                        val ty = ry + (trackH - thumbH) * scroll / (lists.size - MAX_ROWS).toFloat()
                        ui.card(LayoutBounds(r.right - 5f, ty, 2.5f, thumbH), Theme.TEXT_TERTIARY, 1.25f)
                    }
                }
            }
        }
        // 菜单的空白处也挡住点击，不往下传
        if (live) ui.hits += r to {}
        ctx.popOpacity()
    }

    private fun drawRow(row: LayoutBounds, label: String, interactive: Boolean, color: me.sorihiko.dango.utils.Color = Theme.TEXT_PRIMARY) {
        if (interactive && row.contains(ui.mx, ui.my)) ui.card(row, Theme.CARD_HOVER, 8f)
        ui.text(label, row.x + 10f, row.y + row.height / 2f - 12f * 0.39f - 0.5f, 12f, color, Theme.FONT_SEMIBOLD)
    }

    /** 菜单开着时点到外面：关掉，这一下不往下传。返回 true = 处理掉了 */
    fun mouseDown(mx: Int, my: Int): Boolean {
        if (!open || rect.contains(mx, my)) return false
        close()
        return true
    }

    /** 滚轮：在选歌单那一页上翻歌单，别的时候关掉菜单。返回 true = 处理掉了 */
    fun scroll(wheel: Int, mx: Int, my: Int): Boolean {
        if (!open) return false
        if (stage == 1 && rect.contains(mx, my)) {
            scroll += if (wheel > 0) -1 else 1
            return true
        }
        close()
        return false
    }

    private companion object {
        const val MAX_ROWS = 8
    }
}
