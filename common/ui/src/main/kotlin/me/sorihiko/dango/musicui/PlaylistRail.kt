package me.sorihiko.dango.musicui

import me.sorihiko.dango.i18n.I18n

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.music.CloudDrives
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.MusicSource
import me.sorihiko.dango.music.MusicSources
import me.sorihiko.dango.music.NativeAccounts
import me.sorihiko.dango.music.NeteaseApi
import me.sorihiko.dango.music.NeteasePlaylist
import me.sorihiko.dango.platform.Keys
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color

import kotlin.math.max
import kotlin.math.min

/**
 * "歌单"页左边的歌单列表：筛选框 + 云盘 + "我创建的" / "我收藏的"两组（可以各自折起来），整列都能滚。
 * 选中的歌单下面有一块"果冻"玻璃（[JellyPill]）。
 */
internal class PlaylistRail(private val screen: MusicScreen) {
    private val ui = screen.ui

    /** 本帧画了歌单列表的区域（滚轮用），没画就是空的 */
    var area = LayoutBounds()

    // 筛选歌单名
    var filterText = ""
    var filterFocused = false
    var filterRect = LayoutBounds()
        private set

    // 平滑滚动（逻辑像素）
    private var target = 0f
    private var pos = 0f

    private var ownedCollapsed = false
    private var subsCollapsed = false
    private val ownedFold = Spring(300f, 26f, 1f)
    private val subsFold = Spring(300f, 26f, 1f)

    private val pill = JellyPill()

    fun scroll(wheel: Int) {
        target += if (wheel > 0) -102f else 102f
    }

    private fun norm(s: String) = s.lowercase().replace(" ", "")

    fun draw(rail: LayoutBounds) {
        val ctx = ui.ctx
        val s = ScreenState
        ui.card(rail, Theme.CARD, 18f)
        val x = rail.x + 8f
        val iw = rail.width - 16f

        // 筛选框
        filterRect = LayoutBounds(x, rail.y + 8f, iw, 28f)
        ui.card(filterRect, if (filterFocused) Theme.CARD_HOVER else Theme.CARD, 14f)
        if (filterFocused) ctx.drawShape(filterRect, ShapeStyle(Color(0f, 0f, 0f, 0f), 14f, 1f, RED))
        ctx.drawShape(LayoutBounds(filterRect.x + 10f, filterRect.y + 9f, 8f, 8f), ShapeStyle(Color(0f, 0f, 0f, 0f), 4f, 1.3f, Theme.TEXT_SECONDARY))
        ctx.drawShape(LayoutBounds(filterRect.x + 16.5f, filterRect.y + 16f, 4f, 1.5f), ShapeStyle(Theme.TEXT_SECONDARY, 0.75f))
        val caret = if (filterFocused && caretVisible()) "|" else ""
        val placeholder = filterText.isEmpty() && !filterFocused
        var shownText = if (placeholder) I18n.text("Filter playlists...") else filterText + caret
        val maxW = filterRect.width - 30f - (if (filterText.isNotEmpty()) 18f else 0f)
        while (shownText.length > 1 && ui.width(shownText, 11f) > maxW) shownText = shownText.substring(1)
        ui.text(shownText, filterRect.x + 26f, filterRect.y + 9f, 11f, if (placeholder) Theme.TEXT_TERTIARY else Theme.TEXT_PRIMARY)
        ui.hits += filterRect to {
            screen.blurTextFields()
            filterFocused = true
        }
        if (filterText.isNotEmpty()) {
            val xb = LayoutBounds(filterRect.right - 23f, filterRect.y + 5f, 18f, 18f)
            if (ui.hover(xb)) ctx.drawShape(xb, ShapeStyle(Theme.CARD_HOVER, 9f))
            ui.icon("×", xb.x + 9f, xb.y + 9f, 11f, Theme.TEXT_SECONDARY)
            ui.hits.add(ui.hits.size - 1, xb to { filterText = "" })     // 优先于筛选框本身
        }

        val cloudId = CloudDrives.id(MusicSources.selected)
        val all = Library.playlists.filterNot { it.id == cloudId }
        val liked = all.firstOrNull { it.owned }   // 第一个自己的歌单就是"我喜欢的音乐"
        val key = norm(filterText)
        fun match(p: NeteasePlaylist) = key.isEmpty() || norm(p.name).contains(key)
        val owned = all.filter { it.owned && match(it) }
        val subs = all.filter { !it.owned && match(it) }

        area = LayoutBounds(rail.x + 4f, filterRect.bottom + 8f, rail.width - 8f, rail.bottom - 6f - (filterRect.bottom + 8f))
        val rowH = 34f
        val cloud = if (key.isEmpty()) CloudDrives.entry(MusicSources.selected) else null
        if (all.isEmpty()) {
            // 提示写在云盘那一行的下面，不和它叠在一起
            val my = area.y + (if (cloud != null) rowH else 0f)
            val source = MusicSources.selected
            val loggedIn = if (source == MusicSource.NETEASE) NeteaseApi.loggedIn else NativeAccounts.get(source) != null
            val msg = if (Library.playlistsLoading) I18n.text("Loading...") else if (loggedIn) I18n.text("No playlists") else I18n.text("Log in to see your playlists")
            ui.text(ui.trim(msg, iw - 8f, 11f), x + 4f, my + 6f, 11f, Theme.TEXT_TERTIARY)
            if (Library.playlistsLoading) ui.progressBar(LayoutBounds(x + 4f, my + 24f, iw - 8f, 3f), null)
        }

        // 排一遍高度（折叠时那一组的行高按弹簧缩到 0）
        val headH = 28f
        val fo = ownedFold.tick(if (ownedCollapsed && key.isEmpty()) 0f else 1f).coerceIn(0f, 1f)
        val fs = subsFold.tick(if (subsCollapsed && key.isEmpty()) 0f else 1f).coerceIn(0f, 1f)
        var total = 0f
        if (cloud != null) total += rowH
        if (owned.isNotEmpty()) total += headH + owned.size * rowH * fo
        if (subs.isNotEmpty()) total += headH + subs.size * rowH * fs
        val maxScroll = max(0f, total + 6f - area.height)
        target = target.coerceIn(0f, maxScroll)
        pos = ui.approach(pos, target, 70f).coerceIn(0f, maxScroll)

        ui.beginClip(area)
        pill.draw(ui, area.x, area.width)
        var y = area.y - pos

        fun row(p: NeteasePlaylist, fold: Float, heart: Boolean, glyph: String) {
            val h = rowH * fold
            val b = LayoutBounds(area.x, y, area.width, rowH - 2f)
            if (fold > 0.05f && b.bottom > area.y && b.y < area.bottom) {
                val active = s.page == Page.PLAYLIST && s.opened?.id == p.id
                ctx.pushOpacity(fold)
                if (active) {
                    pill.aim("pl:${p.id}", b)
                } else if (ui.hover(b) && area.contains(ui.mx, ui.my)) {
                    ui.card(b, Theme.CARD_HOVER, 10f)
                }
                val thumb = if (heart || p.coverUrl.isEmpty()) null else CoverCache.playlistRounded(p, 0.25f)
                if (thumb != null) ui.drawCover(LayoutBounds(b.x + 8f, b.y + 5f, 22f, 22f), thumb)
                else ui.icon(if (heart) "♥" else glyph, b.x + 19f, b.y + 16f, 13f, if (heart || active) RED else Theme.TEXT_SECONDARY)
                val c = if (active || p.owned) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY
                ui.text(ui.trim(p.name, b.width - 48f, 12f), b.x + 40f, b.y + 10f, 12f, c, if (active) Theme.FONT_SEMIBOLD else Theme.FONT_REGULAR)
                ctx.popOpacity()
                if (fold > 0.9f) ui.hits += b.intersect(area) to { screen.openPlaylist(p, null, true) }
            }
            y += h
        }

        fun header(label: String, count: Int, collapsed: Boolean, toggle: () -> Unit) {
            val b = LayoutBounds(area.x, y, area.width, headH)
            if (b.bottom > area.y && b.y < area.bottom) {
                val hov = ui.hover(b) && area.contains(ui.mx, ui.my)
                val c = if (hov) Theme.TEXT_SECONDARY else Theme.TEXT_TERTIARY
                ui.text("$label · $count", b.x + 10f, b.y + 12f, 10f, c, Theme.FONT_SEMIBOLD)
                // 折叠箭头：展开朝下，折起朝右
                val ax = b.right - 16f
                val ay = b.y + 16f
                if (collapsed) {
                    ui.line(ax - 1.5f, ay - 3.5f, ax + 2f, ay, 1.4f, c)
                    ui.line(ax + 2f, ay, ax - 1.5f, ay + 3.5f, 1.4f, c)
                } else {
                    ui.line(ax - 3.5f, ay - 1.5f, ax, ay + 2f, 1.4f, c)
                    ui.line(ax, ay + 2f, ax + 3.5f, ay - 1.5f, 1.4f, c)
                }
                ui.hits += b.intersect(area) to toggle
            }
            y += headH
        }

        if (cloud != null) row(cloud, 1f, false, "☁")
        if (owned.isNotEmpty()) {
            header(I18n.text("MY PLAYLISTS"), owned.size, ownedCollapsed) { ownedCollapsed = !ownedCollapsed }
            if (fo > 0.01f) for (p in owned) {
                if (y > area.bottom && fo >= 1f) { y += rowH; continue }
                row(p, fo, p === liked, "≡")
            }
        }
        if (subs.isNotEmpty()) {
            header(I18n.text("SUBSCRIBED"), subs.size, subsCollapsed) { subsCollapsed = !subsCollapsed }
            if (fs > 0.01f) for (p in subs) {
                if (y > area.bottom && fs >= 1f) { y += rowH; continue }
                row(p, fs, false, "≡")
            }
        }
        ui.endClip()

        if (maxScroll > 0f) {
            val th = max(24f, area.height * area.height / (total + 6f))
            val ty = area.y + (area.height - th) * (pos / maxScroll).coerceIn(0f, 1f)
            ctx.drawShape(LayoutBounds(rail.right - 5f, ty, 2.5f, th), ShapeStyle(Color(1f, 1f, 1f, 0.16f), 1.25f))
        }

    }

    /** 筛选框有焦点时的按键；返回 true 表示按键被吃掉了 */
    fun keyTyped(typedChar: Char, keyCode: Int): Boolean {
        if (!filterFocused) return false
        when {
            keyCode == Keys.ESCAPE -> { filterText = ""; filterFocused = false }
            keyCode == Keys.RETURN || keyCode == Keys.NUMPADENTER -> filterFocused = false
            keyCode == Keys.BACK -> if (filterText.isNotEmpty()) filterText = filterText.dropLast(1)
            DangoClient.platform.ctrlDown && keyCode == Keys.V -> {
                val clip = DangoClient.platform.clipboard.replace(Regex("[\\r\\n]"), " ")
                filterText = (filterText + clip).take(40)
            }
            DangoClient.platform.ctrlDown && keyCode == Keys.A -> filterText = ""
            Keys.isAllowedChar(typedChar) -> filterText = (filterText + typedChar).take(40)
        }
        target = 0f
        return true
    }
}
