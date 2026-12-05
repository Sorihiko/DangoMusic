package me.sorihiko.dango.musicui

import me.sorihiko.dango.i18n.I18n

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.music.CloudDrives
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.MusicSource
import me.sorihiko.dango.music.MusicSources
import me.sorihiko.dango.music.NativeAccounts
import me.sorihiko.dango.music.NeteaseApi
import me.sorihiko.dango.party.ListenParty
import me.sorihiko.dango.platform.Keys
import me.sorihiko.dango.ui.GlassStyle
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShadowStyle
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.ui.Vec2
import me.sorihiko.dango.utils.Color

import kotlin.math.max
import kotlin.math.min

/**
 * 顶栏：左边是标签（主页 · 推荐 · 排行榜 · 歌单 · 一起听），右边是搜索框、账号 / 音源、设置。
 * 选中的标签下面有一块"果冻"玻璃：左右两条边分开动，前面那条边快、后面那条慢，拉伸着滑过去。
 * 浮层（音源菜单、鼠标停在"歌单"上弹出的歌单下拉）在内容画完之后由 [drawOverlays] 画，才能盖在内容上面。
 */
internal class TopBar(private val screen: MusicScreen) {
    private val ui = screen.ui

    // 搜索框
    var searchText = ""
    var searchFocused = false
    var searchRect = LayoutBounds()
        private set

    /** 音源菜单是否展开 */
    var menuOpen = false
    /** 本帧音源菜单和打开它的按钮的区域（点到这些以外的地方就收起菜单） */
    private val menuRects = mutableListOf<LayoutBounds>()

    fun isMenuHit(b: LayoutBounds): Boolean = menuRects.any { it === b }

    // 选中块：本帧算出的目标，下一帧往那里动
    private var selKey = ""
    private var selTarget: LayoutBounds? = null
    private var pillKey = ""
    private var pillL = 0f
    private var pillR = 0f
    private var pillAlpha = 0f
    private var pillFromL = 0f
    private var pillFromR = 0f
    private var pillAt = 0L
    private var pillRightward = false

    // 音源菜单的弹簧：sw 横向、sh 纵向的展开程度（弹出时略微冲过 1 再弹回来）
    private var sw = 0f
    private var vw = 0f
    private var sh = 0f
    private var vh = 0f
    private var frameNanos = 0L

    private val searchFocus = Spring(260f, 17f)
    private val searchPress = Spring(420f, 13f)
    private val settingsOn = Spring(240f, 24f)
    private val settingsPress = Spring(420f, 13f)
    private val settingsSpin = Spring(120f, 14f)
    /** 标志上的小圆点跟着鼓点跳 */
    private val beat = Spring(300f, 18f)

    /** 上一帧账号栏和音源按钮的位置：菜单从按钮"长"出来 */
    private var accountRect = LayoutBounds()
    private var chipRect = LayoutBounds()

    private val menuVisible: Boolean get() = menuOpen || sw > 0.004f || sh > 0.004f

    // 歌单下拉：鼠标停在"歌单"标签上弹出，移开收起；点了一项之后要等鼠标离开才会再弹
    private var libTab = LayoutBounds()
    private val dropA = Spring(300f, 24f)
    private var dropSuppressed = false
    private var dropScroll = 0f
    private var dropPos = 0f
    private var dropRect = LayoutBounds()

    /** 浮层这一帧占的地方（画内容时鼠标在这些地方不算悬停） */
    fun overlayRects(out: MutableList<LayoutBounds>) {
        if (menuVisible) out += menuFull()
        if (dropRect.width > 0f) out += dropRect
    }

    private val MENU_ITEM_H = 30f

    /** 浮层的液态玻璃：比窗口更暗、更磨砂，保证上面的字看得清 */
    private val MENU_GLASS = GlassStyle(
        radius = 14f,
        tint = Color(0.05f, 0.05f, 0.07f, 0.55f),
        maxLuma = 0.22f,
        saturation = 1.4f,
        frost = 0.9f,
        refraction = 12f,
        bevel = 12f,
        dispersion = 0.3f,
        highlight = 1.1f,
        shadow = ShadowStyle(Color(0f, 0f, 0f, 0.30f), 18f, Vec2(0f, -4f)),
    )

    // ---------------------------------------------------------------- 顶栏本身

    fun draw(bar: LayoutBounds) {
        val ctx = ui.ctx
        val s = ScreenState
        val page = s.page

        val now = System.nanoTime()
        val dt = if (frameNanos == 0L) 0.016f else ((now - frameNanos) / 1e9f).coerceIn(0f, 0.05f)
        frameNanos = now
        stepMenu(dt)
        searchFocus.step(if (searchFocused) 1f else 0f, dt)
        searchPress.step(0f, dt)
        settingsOn.step(if (page == Page.SETTINGS) 1f else 0f, dt)
        settingsPress.step(0f, dt)
        settingsSpin.step(if (page == Page.SETTINGS) 1f else 0f, dt)
        menuRects.clear()

        drawPill()
        var newKey = ""
        var newTarget: LayoutBounds? = null
        val th = 32f
        val ty = bar.y + (bar.height - th) / 2f
        val cy = ty + th / 2f
        var x = bar.x

        // 标志：一个强调色的小圆点，放歌时跟着鼓点跳
        val playing = MusicPlayer.shownState == MusicPlayer.State.PLAYING
        val pulse = beat.tick(if (playing && !MusicPlayer.external) MusicPlayer.beatPulse(MusicPlayer.positionMs) else 0f).coerceIn(0f, 1.2f)
        val dr = 5f + 2.5f * pulse
        ctx.drawShape(LayoutBounds(x + 12f - dr, cy - dr, dr * 2f, dr * 2f),
            ShapeStyle(RED, dr, shadow = ShadowStyle(RED.copy(a = 0.35f + 0.35f * pulse), 10f + 8f * pulse)))
        x += 30f

        // 从主页 / 排行榜点进去的歌单：标签还亮着它来的那一页
        val origin = if (page == Page.PLAYLIST && !s.libraryMode) s.backPage else page
        fun tab(key: String, label: String, active: Boolean, dot: Boolean, action: () -> Unit): LayoutBounds {
            val w = ui.width(label, 13f, Theme.FONT_SEMIBOLD) + 28f + (if (dot) 11f else 0f)
            val b = LayoutBounds(x, ty, w, th)
            if (active) {
                newKey = key
                newTarget = b
            } else if (ui.hover(b)) {
                ui.card(b, Theme.CARD_HOVER, th / 2f)
            }
            var tx = b.x + 14f
            if (dot) {
                ctx.drawShape(LayoutBounds(tx, cy - 3f, 6f, 6f), ShapeStyle(RED, 3f))
                tx += 11f
            }
            ui.text(label, tx, cy - 13f * 0.39f - 0.5f, 13f, if (active) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY, Theme.FONT_SEMIBOLD)
            ui.hits += b to action
            x += w + 4f
            return b
        }
        tab("home", I18n.text("Home"), origin == Page.HOME, false) { screen.go(Page.HOME) }
        tab("rec", I18n.text("Recommended"), origin == Page.RECOMMEND, false) { screen.go(Page.RECOMMEND) }
        tab("charts", I18n.text("Charts"), origin == Page.CHARTS, false) { screen.go(Page.CHARTS) }
        libTab = tab("lib", I18n.text("Playlists"), page == Page.PLAYLIST && s.libraryMode, false) {
            dropSuppressed = true
            screen.openLibrary()
        }
        val inRoom = ListenParty.role != ListenParty.Role.NONE
        tab("party", if (inRoom) I18n.text("Listen Together · ") + ListenParty.members.size else I18n.text("Listen Together"),
            origin == Page.PARTY, inRoom) { screen.go(Page.PARTY) }
        val tabsRight = x

        // 右边：设置、账号 / 音源、搜索框（从右往左排）
        val gear = LayoutBounds(bar.right - th, ty, th, th)
        drawSettingsButton(gear)
        // 窗口窄的时候标签和右边这几样排不下：账号那里只留头像，不显示昵称
        val accX = drawAccount(gear.x - 8f, ty, th, bar.width >= 960f)
        val searchRight = accX - 8f
        val f = searchFocus.x
        val free = searchRight - (tabsRight + 14f)
        val boxW = min(free, 170f + 80f * f.coerceIn(0f, 1.1f)).coerceAtLeast(96f)
        drawSearch(LayoutBounds(searchRight - boxW, ty, boxW, th))

        // 下一帧选中块往这里动
        selKey = newKey
        selTarget = newTarget
    }

    /** 搜索框：聚焦时变宽、外面一圈强调色光晕、描边和放大镜渐变成强调色，提示文字往右滑走淡出 */
    private fun drawSearch(rect: LayoutBounds) {
        val ctx = ui.ctx
        searchRect = rect
        val f = searchFocus.x
        val fc = f.coerceIn(0f, 1f)
        val grow = searchPress.x * 3f
        val box = LayoutBounds(rect.x - grow, rect.y - grow * 0.5f, rect.width + grow * 2f, rect.height + grow)
        val br = box.height / 2f
        if (fc > 0.01f) ctx.drawShape(box.expand(3f * fc, 3f * fc), ShapeStyle(RED.copy(a = 0.12f * fc), br + 3f * fc))
        ui.card(box, mixColor(Theme.CARD, Theme.CARD_HOVER, fc), br)
        if (fc > 0.01f) ctx.drawShape(box, ShapeStyle(Color(0f, 0f, 0f, 0f), br, 1f + 0.4f * fc, RED.copy(a = RED.a * fc)))
        val glass = mixColor(Theme.TEXT_SECONDARY, RED, fc)
        val x = rect.x
        val my = box.y + box.height / 2f
        ctx.drawShape(LayoutBounds(x + 12f, my - 6f, 9f, 9f), ShapeStyle(Color(0f, 0f, 0f, 0f), 4.5f, 1.4f, glass))
        ctx.drawShape(LayoutBounds(x + 19.5f, my + 2f, 4.5f, 1.6f), ShapeStyle(glass, 0.8f))
        val caret = if (searchFocused && caretVisible()) "|" else ""
        val maxW = rect.right - 12f - (x + 31f)
        if (searchText.isEmpty()) {
            val fade = (1f - fc * 1.3f).coerceIn(0f, 1f)
            if (fade > 0.01f) {
                val ph = I18n.text("Search songs...")
                ui.text(ui.trim(ph, maxW - 12f * fc, 12f), x + 31f + 12f * fc, my - 6f, 12f, Theme.TEXT_TERTIARY.copy(a = Theme.TEXT_TERTIARY.a * fade))
            }
            if (caret.isNotEmpty()) ui.text(caret, x + 31f, my - 6f, 12f, Theme.TEXT_PRIMARY)
        } else {
            var visible = searchText + caret
            while (visible.length > 1 && ui.width(visible, 12f) > maxW) visible = visible.substring(1)   // 太长时显示末尾
            ui.text(visible, x + 31f, my - 6f, 12f, Theme.TEXT_PRIMARY)
        }
        ui.hits += rect to {
            if (!searchFocused) searchPress.v -= 6f
            searchFocused = true
        }
    }

    /** 设置按钮：圆的；点一下先缩一下再弹回来，齿轮转半圈，选中时染上强调色 */
    private fun drawSettingsButton(sb: LayoutBounds) {
        val ctx = ui.ctx
        val o = settingsOn.x.coerceIn(0f, 1f)
        val k = 1f + settingsPress.x * 0.12f
        val b = sb.scaled(k)
        val base = if (ui.hover(sb)) Theme.CARD_HOVER else Theme.CARD
        ui.card(b, mixColor(base, RED.copy(a = 0.22f), o), b.height / 2f)
        if (o > 0.01f) ctx.drawShape(b, ShapeStyle(Color(0f, 0f, 0f, 0f), b.height / 2f, 1f, RED.copy(a = 0.6f * o)))
        ui.icon("⚙", b.x + b.width / 2f, b.y + b.height / 2f, 15f * k * (1f + 0.12f * (settingsSpin.x - settingsSpin.x.coerceIn(0f, 1f))), mixColor(Theme.TEXT_PRIMARY, RED, o))
        ui.hits += sb to {
            settingsPress.v -= 7f
            screen.toggleSettings()
        }
    }

    private fun loggedIn(source: MusicSource): Boolean =
        if (source == MusicSource.NETEASE) NeteaseApi.loggedIn else NativeAccounts.get(source) != null

    /**
     * 账号：头像 + 昵称（没登录时是"登录"），右边是当前音源，点开菜单切换音源 / 退出登录。
     * [right] 是这一块的右边缘；返回它的左边缘
     */
    private fun drawAccount(right: Float, y: Float, h: Float, showName: Boolean): Float {
        val source = MusicSources.selected
        val native = source != MusicSource.NETEASE
        val account = if (native) NativeAccounts.get(source) else null
        val logged = if (native) account != null else NeteaseApi.loggedIn

        val chipLabel = I18n.text(source.label)
        val chipW = ui.width(chipLabel, 10f, Theme.FONT_MEDIUM) + 26f
        val font = if (logged) Theme.FONT_REGULAR else Theme.FONT_SEMIBOLD
        val name = if (logged) {
            val who = if (native) account!!.nickname.ifEmpty { I18n.text(source.label) + " · " + account.userId }
                else NeteaseApi.nickname.ifEmpty { I18n.text("Logged in") }
            if (showName) ui.trim(who, 92f, 12f) else ""
        } else I18n.text("Log in")
        // 酷狗概念版：昵称后面带"· 概念版"
        val badge = if (logged && showName && native && account!!.concept) " · " + I18n.text("Lite") else ""
        val nameW = ui.width(name, 12f, font) + (if (badge.isEmpty()) 0f else ui.width(badge, 12f))
        val w = 4f + 24f + (if (nameW > 0f) 8f + nameW + 9f else 7f) + chipW + 5f
        val ub = LayoutBounds(right - w, y, w, h)
        accountRect = ub
        ui.card(ub, Theme.CARD, h / 2f)
        val av = LayoutBounds(ub.x + 4f, y + (h - 24f) / 2f, 24f, 24f)

        // 右边的音源按钮：当前音源名 + ⇄，点它开关菜单
        val chip = LayoutBounds(ub.right - chipW - 5f, y + (h - 22f) / 2f, chipW, 22f)
        ui.card(chip, if (menuOpen || ui.hover(chip)) Theme.CARD_HOVER else Theme.CARD, 11f)
        ui.text(chipLabel, chip.x + 8f, chip.y + 7f, 10f, if (menuOpen) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY, Theme.FONT_MEDIUM)
        ui.icon("⇄", chip.right - 10f, chip.y + 11f, 10f, Theme.TEXT_SECONDARY)
        chipRect = chip
        menuRects += chip
        ui.hits += chip to { menuOpen = !menuOpen }

        val who = LayoutBounds(ub.x, y, chip.x - 4f - ub.x, h)
        val ty = y + h / 2f - 12f * 0.39f - 0.5f
        if (logged) {
            val aurl = if (native) account!!.avatarUrl else NeteaseApi.avatarUrl
            val avatarKey = if (native) "u:${source.key}:${account!!.userId}:$aurl" else "u:${NeteaseApi.userId}"
            ui.drawCover(av, if (aurl.isNotEmpty()) CoverCache.rounded(avatarKey, aurl, 0.5f) else null, 12f)
            ui.text(name, av.right + 8f, ty, 12f, Theme.TEXT_PRIMARY)
            if (badge.isNotEmpty()) ui.text(badge, av.right + 8f + ui.width(name, 12f), ty, 12f, Theme.TEXT_SECONDARY)
            menuRects += who
            ui.hits += who to { menuOpen = !menuOpen }
        } else {
            if (ui.hover(who)) ui.card(who, Theme.CARD_HOVER, h / 2f)
            ui.ctx.drawShape(av, ShapeStyle(Theme.TRACK, 12f))
            ui.icon("?", av.x + 12f, av.y + 12f, 11f, Theme.TEXT_SECONDARY)
            ui.text(name, av.right + 8f, ty, 12f, RED, Theme.FONT_SEMIBOLD)
            ui.hits += who to {
                menuOpen = false
                screen.login.open()
            }
        }
        return ub.x
    }

    /** 标签的选中块（用上一帧记下的选中标签位置） */
    private fun drawPill() {
        val now = System.currentTimeMillis()
        val tgt = selTarget
        if (tgt != null) {
            if (pillAlpha < 0.02f || pillKey.isEmpty()) {
                pillL = tgt.x
                pillR = tgt.right
                pillKey = selKey
                pillAt = 0L
            } else if (selKey != pillKey) {
                pillFromL = pillL
                pillFromR = pillR
                pillRightward = tgt.x > pillL
                pillAt = now
                pillKey = selKey
            }
            if (pillAt != 0L) {
                val e = (now - pillAt).toFloat()
                // 往右走：右边先到；往左走：左边先到
                val pl = e / (if (pillRightward) 380f else 220f)
                val pr = e / (if (pillRightward) 220f else 380f)
                pillL = pillFromL + (tgt.x - pillFromL) * ui.easeOut(pl)
                pillR = pillFromR + (tgt.right - pillFromR) * ui.easeOut(pr)
                if (pl >= 1f && pr >= 1f) pillAt = 0L
            } else {
                pillL = tgt.x
                pillR = tgt.right
            }
            pillAlpha = min(1f, pillAlpha + ui.frameDt / 120f)
            if (pillAlpha > 0.01f && pillR - pillL > 2f) {
                ui.ctx.pushOpacity(pillAlpha)
                ui.ctx.drawGlass(LayoutBounds(pillL, tgt.y, pillR - pillL, tgt.height), Theme.GLASS_SELECTION.copy(radius = tgt.height / 2f))
                ui.ctx.popOpacity()
            }
        } else {
            pillAlpha = 0f
            pillKey = ""
        }
    }

    // ---------------------------------------------------------------- 浮层

    /** 内容画完、重新截过背景之后画：音源菜单和歌单下拉。[panelOpen] = 胶囊上的面板开着（这时不弹歌单下拉，两个会叠在一起） */
    fun drawOverlays(panelOpen: Boolean) {
        drawDropdown(panelOpen)
        if (menuVisible) drawSourceMenu()
    }

    /** 推进菜单的弹簧（按 1/240 秒的小步走，跳帧时也稳定） */
    private fun stepMenu(frameDt: Float) {
        var dt = frameDt
        val target = if (menuOpen) 1f else 0f
        // 弹出：稍软、带一点回弹，纵向比横向更软，像液体被拉出来；收起：更快，不回弹
        val kw = if (menuOpen) 320f else 560f
        val dw = if (menuOpen) 23f else 48f
        val kh = if (menuOpen) 210f else 560f
        val dh = if (menuOpen) 16f else 48f
        while (dt > 0f) {
            val step = min(dt, 1f / 240f)
            vw += ((target - sw) * kw - vw * dw) * step
            sw += vw * step
            vh += ((target - sh) * kh - vh * dh) * step
            sh += vh * step
            dt -= step
        }
        if (!menuOpen && sw < 0.004f && sh < 0.004f) {
            sw = 0f; sh = 0f; vw = 0f; vh = 0f
        }
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** 完全展开时的菜单：在账号栏下面，右边对齐（三个音源 + 已登录时的分隔线和"退出登录"） */
    private fun menuFull(): LayoutBounds {
        val h = 8f + MusicSource.values().size * MENU_ITEM_H + (if (loggedIn(MusicSources.selected)) 9f + MENU_ITEM_H else 0f) + 8f
        return LayoutBounds(accountRect.right - 200f, accountRect.bottom + 8f, 200f, h)
    }

    /** 音源菜单：从音源按钮（右上角对齐）长到完整菜单，三个音源（已登录的带小圆点）+ 退出当前账号 */
    private fun drawSourceMenu() {
        val ctx = ui.ctx
        val current = MusicSources.selected
        val full = menuFull()
        val c = chipRect
        val w = max(1f, lerp(c.width, full.width, sw))
        val h = max(1f, lerp(c.height, full.height, sh))
        val top = lerp(c.y, full.y, sh.coerceIn(0f, 1f))
        val menu = LayoutBounds(full.right - w, top, w, h)
        // 圆角、斜面和折射跟着当前大小走，小的时候也不会变形
        val r = min(14f, menu.height / 2f)
        val edge = min(12f, min(menu.width, menu.height) / 3f)
        ctx.drawGlass(menu, MENU_GLASS.copy(radius = r, bevel = edge, refraction = edge))
        ctx.drawShape(menu, ShapeStyle(Color(0f, 0f, 0f, 0f), r, 1f, Color(1f, 1f, 1f, 0.10f)))

        // 内容在菜单长到一半以后逐行淡入、从上往下落下来；收起时一起淡出
        val content = ((sh - 0.35f) / 0.5f).coerceIn(0f, 1f)
        val interactive = menuOpen && sh > 0.85f
        if (interactive) menuRects += menu
        ui.beginClip(menu)
        var y = full.y + 8f
        var index = 0
        fun rowAt(rowY: Float): Pair<LayoutBounds, Float> {
            val a = (content * 1.4f - index * 0.12f).coerceIn(0f, 1f)
            index++
            return LayoutBounds(full.x + 6f, rowY - (1f - a) * 8f, full.width - 12f, MENU_ITEM_H - 2f) to a
        }
        for (s in MusicSource.values()) {
            val (row, a) = rowAt(y)
            val on = s == current
            ctx.pushOpacity(a)
            if (on) ui.card(row, RED.copy(a = 0.20f), 8f) else if (interactive && ui.hover(row)) ui.card(row, Theme.CARD_HOVER, 8f)
            if (loggedIn(s)) ctx.drawShape(LayoutBounds(row.x + 10f, row.y + row.height / 2f - 3f, 6f, 6f), ShapeStyle(Theme.GREEN, 3f))
            ui.text(I18n.text(s.label), row.x + 24f, row.y + 9f, 12f, if (on) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY,
                if (on) Theme.FONT_SEMIBOLD else Theme.FONT_MEDIUM)
            ctx.popOpacity()
            if (interactive) {
                menuRects += row
                ui.hits += row to {
                    menuOpen = false
                    screen.selectSource(s)
                }
            }
            y += MENU_ITEM_H
        }
        if (loggedIn(current)) {
            val (row0, a) = rowAt(y + 9f)
            ctx.pushOpacity(a)
            ctx.drawShape(LayoutBounds(full.x + 12f, row0.y - 5f, full.width - 24f, 1f), ShapeStyle(Color(1f, 1f, 1f, 0.08f), 0.5f))
            if (interactive && ui.hover(row0)) ui.card(row0, Theme.CARD_HOVER, 8f)
            ui.text(I18n.text("Log out"), row0.x + 24f, row0.y + 9f, 12f, Theme.TEXT_TERTIARY, Theme.FONT_MEDIUM)
            ctx.popOpacity()
            if (interactive) {
                menuRects += row0
                ui.hits += row0 to {
                    menuOpen = false
                    try {
                        if (current == MusicSource.NETEASE) NeteaseApi.logout() else NativeAccounts.logout(current)
                        Library.refreshAll()
                    } catch (_: Exception) { Library.showStatus("Unable to clear the saved login. Please try again.") }
                }
            }
        }
        ui.endClip()
        // 菜单里的空白处也算菜单：点了不穿透到下面的内容
        if (interactive) ui.hits += menu to {}
    }

    /** 歌单下拉：在别的页面上不用先进"歌单"页，停在标签上就能直接换歌单 */
    private fun drawDropdown(panelOpen: Boolean) {
        val ctx = ui.ctx
        val s = ScreenState
        val list = Library.playlists.filterNot { it.id == CloudDrives.id(MusicSources.selected) }
        val inTab = libTab.width > 0f && libTab.expand(2f, 8f).contains(ui.mx, ui.my)
        val inDrop = dropRect.width > 0f && dropRect.expand(6f, 6f).contains(ui.mx, ui.my)
        if (!inTab && !inDrop) dropSuppressed = false
        // 已经在"歌单"页（左边就有歌单列表）时不弹
        val want = list.isNotEmpty() && !dropSuppressed && !menuOpen && !panelOpen && !(s.page == Page.PLAYLIST && s.libraryMode) &&
            (inTab || (inDrop && dropA.x > 0.5f))
        val a = dropA.tick(if (want) 1f else 0f)
        if (a < 0.02f) {
            dropRect = LayoutBounds()
            if (!want) { dropScroll = 0f; dropPos = 0f }
            return
        }
        val rowH = 30f
        val rows = min(list.size, 10)
        val fullH = rows * rowH + 16f
        val w = 250f
        val x = libTab.x - 8f
        val y = libTab.bottom + 6f
        val h = max(6f, fullH * a.coerceIn(0f, 1.05f))
        val rect = LayoutBounds(x, y, w, h)
        dropRect = if (want) LayoutBounds(x, y, w, fullH) else rect
        val r = min(14f, h / 2f)
        val edge = min(12f, h / 3f)
        ctx.drawGlass(rect, MENU_GLASS.copy(radius = r, bevel = edge, refraction = edge))
        ctx.drawShape(rect, ShapeStyle(Color(0f, 0f, 0f, 0f), r, 1f, Color(1f, 1f, 1f, 0.10f)))

        val maxScroll = max(0f, (list.size - rows) * rowH)
        dropScroll = dropScroll.coerceIn(0f, maxScroll)
        dropPos = ui.approach(dropPos, dropScroll, 70f)
        val content = ((a - 0.4f) / 0.5f).coerceIn(0f, 1f)
        val interactive = want && a > 0.85f
        val inner = LayoutBounds(rect.x, rect.y + 6f, rect.width, max(0f, rect.height - 12f))
        val firstOwned = list.indexOfFirst { it.owned }
        ui.beginClip(inner)
        ctx.pushOpacity(content)
        val first = max(0, (dropPos / rowH).toInt())
        for (i in first until min(list.size, first + rows + 1)) {
            val p = list[i]
            val row = LayoutBounds(x + 6f, y + 8f + i * rowH - dropPos, w - 12f, rowH - 2f)
            val active = s.page == Page.PLAYLIST && s.opened?.id == p.id
            if (active) ui.card(row, RED.copy(a = 0.20f), 8f) else if (interactive && ui.hover(row)) ui.card(row, Theme.CARD_HOVER, 8f)
            val liked = i == firstOwned
            val thumb = if (liked || p.coverUrl.isEmpty()) null else CoverCache.playlistRounded(p, 0.25f)
            if (thumb != null) ui.drawCover(LayoutBounds(row.x + 8f, row.y + 5f, 18f, 18f), thumb)
            else ui.icon(if (liked) "♥" else "≡", row.x + 17f, row.y + 14f, 12f, if (liked || active) RED else Theme.TEXT_SECONDARY)
            ui.text(ui.trim(p.name, row.width - 42f, 12f), row.x + 34f, row.y + 9f, 12f, if (p.owned || active) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY)
            if (interactive) ui.hits += row.intersect(inner) to {
                dropSuppressed = true
                screen.openPlaylist(p, null, true)
            }
        }
        ctx.popOpacity()
        ui.endClip()
        if (maxScroll > 0f && content > 0.5f) {
            // 右边一条细的滚动位置
            val th = inner.height * rows / list.size
            val ty = inner.y + (inner.height - th) * (dropPos / maxScroll).coerceIn(0f, 1f)
            ctx.drawShape(LayoutBounds(rect.right - 5f, ty, 2.5f, th), ShapeStyle(Color(1f, 1f, 1f, 0.22f), 1.25f))
        }
        if (interactive) ui.hits += rect to {}
    }

    /** 滚轮滚在歌单下拉上：返回 true 表示处理掉了 */
    fun scrollOverlay(wheel: Int, lx: Int, ly: Int): Boolean {
        if (dropRect.width <= 0f || !dropRect.contains(lx, ly)) return false
        dropScroll += if (wheel > 0) -90f else 90f
        return true
    }

    /** 搜索框有焦点时的按键；返回 true 表示按键被吃掉了 */
    fun keyTyped(typedChar: Char, keyCode: Int): Boolean {
        if (menuOpen && keyCode == Keys.ESCAPE) {
            menuOpen = false
            return true
        }
        if (!searchFocused) return false
        when {
            keyCode == Keys.ESCAPE -> searchFocused = false
            keyCode == Keys.RETURN || keyCode == Keys.NUMPADENTER -> {
                searchPress.v -= 6f
                screen.doSearch()
            }
            keyCode == Keys.BACK -> if (searchText.isNotEmpty()) searchText = searchText.dropLast(1)
            DangoClient.platform.ctrlDown && keyCode == Keys.V -> {
                // 游戏里打不了中文时，可以复制后粘贴进来
                val clip = DangoClient.platform.clipboard.replace(Regex("[\\r\\n]"), " ")
                searchText = (searchText + clip).take(80)
            }
            DangoClient.platform.ctrlDown && keyCode == Keys.A -> searchText = ""
            Keys.isAllowedChar(typedChar) -> searchText = (searchText + typedChar).take(80)
        }
        return true
    }
}
