package me.sorihiko.dango.music

import me.sorihiko.dango.i18n.I18n

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.module.impls.music.NeteaseMusicModule
import me.sorihiko.dango.musicui.ArtistPage
import me.sorihiko.dango.musicui.ArtistRef
import me.sorihiko.dango.musicui.GridPage
import me.sorihiko.dango.musicui.HomePage
import me.sorihiko.dango.musicui.Library
import me.sorihiko.dango.musicui.TrackMenu
import me.sorihiko.dango.musicui.LoginDialog
import me.sorihiko.dango.musicui.Accent
import me.sorihiko.dango.musicui.NowPlaying
import me.sorihiko.dango.musicui.Page
import me.sorihiko.dango.musicui.PageSnapshot
import me.sorihiko.dango.musicui.PartyPage
import me.sorihiko.dango.musicui.PlayerBar
import me.sorihiko.dango.musicui.PlaylistRail
import me.sorihiko.dango.musicui.RED
import me.sorihiko.dango.musicui.ScreenState
import me.sorihiko.dango.musicui.SettingsPage
import me.sorihiko.dango.musicui.TopBar
import me.sorihiko.dango.musicui.TracksPage
import me.sorihiko.dango.musicui.Ui
import me.sorihiko.dango.musicui.lerpRect
import me.sorihiko.dango.musicui.mixColor
import me.sorihiko.dango.platform.Keys
import me.sorihiko.dango.ui.GlassStyle
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShadowStyle
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.ui.Vec2
import me.sorihiko.dango.utils.Color

import kotlin.math.abs
import kotlin.math.min

/**
 * 内置音乐播放器界面（网易云 / QQ / 酷狗）。窗口、胶囊、弹窗都是不透明的深色面板。
 * 这个类只是"外壳"：打开 / 关闭、每帧的准备工作、页面切换、把鼠标键盘分发给各部分。
 * 它不依赖任何 Minecraft 版本：各版本的平台层用一个很薄的游戏界面类把事件转发进来
 * （[opened] / [render] / [mouseClicked] / [keyTyped] …），鼠标和窗口大小从 [DangoClient.platform] 读。
 *
 * 版式：顶上一条标签栏，中间整宽都是内容，底部中间悬浮一个胶囊播放条；点胶囊里的唱片，
 * 胶囊长成整个窗口，变成"正在播放"页（它的底色是垫在下面的封面，磨砂模糊成流动的颜色）。
 * 具体的东西在 musicui 包里：
 *   [TopBar] 顶栏 · [PlaylistRail] "歌单"页左边的歌单列表 · [PlayerBar] 胶囊播放条 · [NowPlaying] 正在播放页
 *   [HomePage] 主页 · [LoginDialog] 扫码登录 · [GridPage] 推荐 / 排行榜歌单墙 · [TracksPage] 歌单 / 搜索 / 队列
 *   [PartyPage] 一起听 · [SettingsPage] 设置 · [Library] 从当前音源读来的数据
 *   [ScreenState] 关掉再打开还保留的界面状态 · [Ui] 绘制工具 · [Accent] 跟着封面变的强调色
 *
 * 菜单字体（Inter）只有拉丁字符，所以中文（歌名、歌手、提示）和图标符号用平滑字体画。
 */
class MusicScreen(
    private val module: NeteaseMusicModule,
    /** 关掉这个界面（由平台层提供） */
    private val closeScreen: () -> Unit,
) {
    private val platform get() = DangoClient.platform

    internal val ui = Ui()
    internal val top = TopBar(this)
    private val rail = PlaylistRail(this)
    internal val tracks = TracksPage(this)
    /** 歌曲列表的右键菜单（画在所有东西最上面） */
    internal val trackMenu = TrackMenu(ui)
    internal val login = LoginDialog(this)
    internal val grid = GridPage(this)
    private val artistPage = ArtistPage(this)
    private val party = PartyPage(this)
    private val settings = SettingsPage(this, module)

    /** 有输入框在打字（搜索、筛选、房间码、代理、设置里改数值 / 颜色）：平台层据此让系统输入法可用 */
    val textInputActive: Boolean
        get() = top.searchFocused || tracks.filterFocused || rail.filterFocused || party.codeFocused || party.proxyFocused || settings.editing
    private val bar = PlayerBar(this, module)
    private val np = NowPlaying(this, bar)
    private val home = HomePage(this, bar)

    private var openedAt = 0L
    private var closingAt = 0L
    private var closingAlpha = 1f
    private var closed = false
    private var openKeyHeld = false
    private var lastNanos = 0L
    /** 换页（含换歌单 / 新搜索 / 换歌手）就重新播入场动画；设置换标签、列表↔封面墙不算 */
    private var pageKey = ""

    /** 界面打开时调用 */
    fun opened() {
        if (closingAt != 0L) return // 关闭期间的窗口尺寸变化不重新播放入场。
        closed = false
        openKeyHeld = platform.isKeyDown(module.openKey.value)
        if (ScreenState.context == null) ScreenState.context = DangoClient.gfx.newCanvas()
        openedAt = System.currentTimeMillis()
        Library.ensureSource()
        NativeAccounts.refreshProfile(MusicSources.selected)
        if (Library.playlists.isEmpty()) Library.reloadPlaylists()
        else if (Library.stale) Library.softRefresh()
        Library.loadRecommend()
    }

    private fun close() {
        if (closingAt != 0L || closed) return
        val now = System.currentTimeMillis()
        closingAlpha = opacity(now)
        closingAt = now
        settings.commitEdit()
        settings.stopDrag()
        tracks.scrollbarUp()
    }

    private fun opacity(now: Long): Float = if (closingAt == 0L) {
        ((now - openedAt) / 180f).coerceIn(0f, 1f)
    } else {
        closingAlpha * (1f - (now - closingAt) / 180f).coerceIn(0f, 1f)
    }

    // ---------------------------------------------------------------- 导航

    internal fun selectSource(source: MusicSource) {
        if (source == MusicSources.selected) return
        module.selectSource(source)
        NativeAccounts.refreshProfile(source)
        top.searchText = ""
        top.searchFocused = false
        ScreenState.lastQuery = ""
        ScreenState.opened = null
        ScreenState.lastLibrary = null
        Library.ensureSource()
        go(Page.HOME)
    }

    internal fun go(p: Page) {
        tracks.clearFilter()
        ScreenState.page = p
        ScreenState.libraryMode = false
        ScreenState.backPage = null
        ScreenState.trail.clear()
        ScreenState.artist = null
        tracks.resetScroll()
        grid.resetScroll()
        home.resetScroll()
        when (p) {
            Page.HOME, Page.RECOMMEND -> Library.loadRecommend()
            Page.CHARTS -> Library.loadCharts()
            Page.QUEUE -> if (ScreenState.coverView) tracks.focusCurrentInCoverflow()
            else -> {}
        }
    }

    internal fun goBack() {
        if (ScreenState.page == Page.SETTINGS) {
            ScreenState.page = ScreenState.settingsBack
            return
        }
        val b = ScreenState.backPage
        if (b != null) {
            ScreenState.page = b
            ScreenState.backPage = null
            return
        }
        // 歌手页、从歌手页点进的专辑：退回进来之前的那一层
        val snap = ScreenState.trail.removeLastOrNull()
        if (snap == null) {
            if (ScreenState.page == Page.ARTIST) go(Page.HOME)
            return
        }
        if (ScreenState.opened?.id != snap.opened?.id) tracks.clearFilter()
        ScreenState.page = snap.page
        ScreenState.libraryMode = snap.libraryMode
        ScreenState.opened = snap.opened
        ScreenState.backPage = snap.backPage
        ScreenState.artist = snap.artist
        ScreenState.lastQuery = snap.lastQuery
        if (snap.libraryMode) snap.opened?.let(::syncLibraryTab)
        tracks.resetScroll()
        grid.resetScroll()
    }

    /** 记下现在的界面，之后"返回"能回到这里 */
    private fun pushTrail() {
        val s = ScreenState
        s.trail.addLast(PageSnapshot(s.page, s.opened, s.backPage, s.artist, s.lastQuery, s.libraryMode))
        while (s.trail.size > 20) s.trail.removeFirst()
    }

    /** 打开歌手页（当前音源的歌手）；已经在看这个歌手就不动 */
    internal fun openArtist(ref: ArtistRef) {
        if (ref.source != MusicSources.selected || !MusicSources.api(ref.source).hasArtists) return
        val cur = ScreenState.artist
        if (ScreenState.page == Page.ARTIST && cur != null && cur.source == ref.source &&
            ((ref.id.isNotEmpty() && cur.id == ref.id) || (ref.id.isEmpty() && cur.name == ref.name))) return
        if (ScreenState.page == Page.SETTINGS) ScreenState.page = ScreenState.settingsBack
        pushTrail()
        tracks.clearFilter()
        ScreenState.page = Page.ARTIST
        ScreenState.artist = ref
        ScreenState.backPage = null
        tracks.resetScroll()
        grid.resetScroll()
    }

    /** "歌单"页左边列表切到 [p] 所在的那一组（创建 / 收藏 / 专辑），选中块才有地方落 */
    private fun syncLibraryTab(p: NeteasePlaylist) {
        val tab = if (p.album) 2 else if (p.owned || p.id == CloudDrives.id(MusicSources.selected)) 0 else 1
        if (tab != ScreenState.libraryTab) {
            ScreenState.libraryTab = tab
            rail.reveal(p.id)
        }
        if (p.album) Library.loadAlbums()
    }

    /** 打开这首歌所在的专辑（当前音源的歌）；"返回"回到现在这一页 */
    internal fun openAlbum(t: NeteaseTrack) {
        if (t.source != MusicSources.selected) return
        val album = try { MusicSources.api(t.source).albumOf(t) } catch (_: Exception) { null } ?: return
        if (ScreenState.page == Page.PLAYLIST && ScreenState.opened?.id == album.id) return
        if (ScreenState.page == Page.SETTINGS) ScreenState.page = ScreenState.settingsBack
        pushTrail()
        openPlaylist(album, null)
    }

    internal fun goBackOrHome() {
        if (ScreenState.backPage != null) goBack() else go(Page.HOME)
    }

    /**
     * 打开歌单。[library] = 从"歌单"标签（左边的歌单列表）打开：歌单页左边带着歌单列表，没有"返回"；
     * 否则是从主页 / 排行榜 / 歌手页点进去的，整宽显示，[from] 是返回时回到的那一页
     */
    internal fun openPlaylist(p: NeteasePlaylist, from: Page?, library: Boolean = false) {
        // 从歌手页点进专辑：记下歌手页，返回时回到它
        val fromArtist = !library && from == Page.ARTIST
        if (fromArtist) pushTrail()
        if (ScreenState.opened?.id != p.id) tracks.clearFilter()
        if (library) {
            ScreenState.trail.clear()
            ScreenState.artist = null
            ScreenState.lastLibrary = p
            syncLibraryTab(p)
        }
        ScreenState.libraryMode = library
        ScreenState.opened = p
        ScreenState.page = Page.PLAYLIST
        ScreenState.backPage = if (fromArtist || library) null else from
        tracks.resetScroll()
        tracks.resetCoverflow()
        // 自己的歌单可能在手机上改过：有缓存也先显示缓存，同时后台重拉
        Library.loadTracks(p.id, refresh = p.owned && Library.tracks(p.id) != null)
    }

    /** 点"歌单"标签：回到上次在这里看的歌单（没有就第一个；歌单还没读到时先空着，读到了再打开） */
    internal fun openLibrary() {
        if (ScreenState.page == Page.PLAYLIST && ScreenState.libraryMode) return
        val cloud = CloudDrives.id(MusicSources.selected)
        val last = ScreenState.lastLibrary ?: Library.playlists.firstOrNull { it.id != cloud }
        if (last != null) {
            openPlaylist(last, null, true)
            return
        }
        tracks.clearFilter()
        ScreenState.page = Page.PLAYLIST
        ScreenState.libraryMode = true
        ScreenState.opened = null
        ScreenState.backPage = null
        ScreenState.trail.clear()
        ScreenState.artist = null
    }

    /** 展开"正在播放"页（没有歌时不展开） */
    internal fun openNowPlaying() {
        if (MusicPlayer.shownTrack == null) return
        bar.closePanels()
        blurTextFields()
        top.menuOpen = false
        np.open = true
    }

    internal fun doSearch() {
        val q = top.searchText.trim()
        if (q.isEmpty()) return
        top.searchFocused = false
        tracks.clearFilter()
        if (ScreenState.page != Page.SEARCH) ScreenState.backPage = ScreenState.page
        ScreenState.page = Page.SEARCH
        tracks.resetScroll()
        tracks.resetCoverflow()
        ScreenState.lastQuery = q
        Library.search(q)
    }

    internal fun toggleSettings() {
        settings.commitEdit()
        blurTextFields()
        settings.bindingKey = null
        if (ScreenState.page == Page.SETTINGS) {
            ScreenState.page = ScreenState.settingsBack
        } else {
            ScreenState.settingsBack = ScreenState.page
            ScreenState.page = Page.SETTINGS
            settings.resetScroll()
        }
    }

    internal fun toggleCoverView() {
        ScreenState.coverView = !ScreenState.coverView
        if (ScreenState.coverView) tracks.focusCurrentInCoverflow()
    }

    /** 取消所有输入框的焦点（搜索、筛选、房间码） */
    internal fun blurTextFields() {
        top.searchFocused = false
        tracks.filterFocused = false
        rail.filterFocused = false
        party.codeFocused = false
        party.commitProxy()
    }

    // ---------------------------------------------------------------- 绘制

    /** 每帧调用 */
    @JvmOverloads
    fun render(menuBackdropReady: Boolean = false) {
        if (closed) return
        val alpha = opacity(System.currentTimeMillis())
        if (closingAt != 0L && alpha <= 0f) {
            closed = true
            if (platform.isKeyDown(module.openKey.value)) module.consumeOpenKey()
            closeScreen()
            return
        }
        val scale = min(platform.windowWidth / 1280f, platform.windowHeight / 800f).coerceAtLeast(0.5f)
        ui.scale = scale
        ui.lw = platform.windowWidth / scale
        ui.lh = platform.windowHeight / scale
        ui.mx = (platform.mouseX / scale).toInt()
        ui.my = (platform.mouseY / scale).toInt()
        val ctx = ui.ctx
        // 没有世界时原版不会在播放器下面重画背景。先覆盖上一帧，
        // 否则玻璃会反复采样自身，饱和度不断累积，最终变成亮粉色。
        if (platform.player == null && !menuBackdropReady) {
            ctx.begin(false)
            try {
                ctx.drawShape(
                    LayoutBounds(0f, 0f, platform.windowWidth.toFloat(), platform.windowHeight.toFloat()),
                    ShapeStyle(Color(0.075f, 0.085f, 0.11f, 1f)),
                )
            } finally {
                ctx.end()
            }
        }
        ctx.begin(true)
        try {
            val now = System.nanoTime()
            ui.frameDt = if (lastNanos == 0L) 16f else ((now - lastNanos) / 1e6f).coerceAtMost(50f)
            lastNanos = now
            Accent.tick(ui.frameDt)
            np.tick()
            bar.pollNotices()
            // Spotify 那边出错（没有设备、要 Premium……）：提示一下
            me.sorihiko.dango.music.SpotifyConnect.takeNotice()?.let { Library.showTemporaryStatus(it, 6_000L) }
            grid.tick()
            home.tick()
            tracks.tick()
            artistPage.tick()
            settings.tick()

            ui.hits.clear()
            ui.rightHits.clear()
            settings.beginFrame()
            ui.mt.clear()
            tracks.beginFrame()
            CoverCache.upload()
            login.uploadQr()

            ui.alpha = alpha
            ctx.pushScale(scale, scale, 1f)
            ctx.pushOpacity(alpha)
            ctx.drawShape(LayoutBounds(0f, 0f, ui.lw, ui.lh), ShapeStyle(Color(0f, 0f, 0f, 0.22f)))
            drawWindow(alpha)
            // 胶囊 / 正在播放页 / 菜单浮在内容上面：先把内容的文字画出来。
            // 正在播放页展开着时再把画好的内容截下来，它的磨砂底色要模糊垫在下面的封面（其余的面板都是实心的，用不着）
            ctx.popOpacity()
            ctx.popTransform()
            ctx.noScissor()
            ui.mt.flush(scale)
            if (np.p > 0f) ctx.recaptureBackdrop()
            ctx.pushScale(scale, scale, 1f)
            ctx.pushOpacity(alpha)
            drawFloating()
            ctx.popOpacity()
            ctx.popTransform()
            ctx.noScissor()
            ui.mt.flush(scale)

            if (login.visible) {
                ctx.pushScale(scale, scale, 1f)
                ctx.pushOpacity(alpha)
                login.draw()
                ctx.popOpacity()
                ctx.popTransform()
                ui.mt.flush(scale)
            }
        } finally {
            ctx.end()
        }
    }

    // ---------------------------------------------------------------- 窗口位置和大小

    /** 拖动窗口时改的是哪里 */
    private enum class Grab { MOVE, LEFT, RIGHT, TOP, BOTTOM, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    /** 这一帧窗口的位置（不含打开动画的位移），拖动时用 */
    private var winRect = LayoutBounds()
    private var grab: Grab? = null
    private var grabStart = LayoutBounds()
    private var grabX = 0
    private var grabY = 0
    /** 拖动过程中的窗口；松开时存进设置 */
    private var dragWin: LayoutBounds? = null
    private var lastMoveClick = 0L

    /** 默认大小：像普通的桌面播放器那样居中一块，不铺满屏幕；屏幕太小时最多贴到离边缘一点点（但不小于最小尺寸） */
    private fun defaultWin(): LayoutBounds {
        val w = min(DEFAULT_WIN_W, ui.lw - 52f).coerceIn(min(MIN_WIN_W, ui.lw), ui.lw)
        val h = min(DEFAULT_WIN_H, ui.lh - 40f).coerceIn(min(MIN_WIN_H, ui.lh), ui.lh)
        return LayoutBounds((ui.lw - w) / 2f, (ui.lh - h) / 2f, w, h)
    }

    /** 玩家调过的窗口（按现在的屏幕换算回来，不小于最小尺寸、不超出屏幕） */
    private fun savedWin(): LayoutBounds {
        val f = module.windowFrame() ?: return defaultWin()
        return fitWin(LayoutBounds(f[0] * ui.lw, f[1] * ui.lh, f[2] * ui.lw, f[3] * ui.lh))
    }

    private fun fitWin(b: LayoutBounds): LayoutBounds {
        val w = b.width.coerceIn(min(MIN_WIN_W, ui.lw), ui.lw)
        val h = b.height.coerceIn(min(MIN_WIN_H, ui.lh), ui.lh)
        return LayoutBounds(b.x.coerceIn(0f, ui.lw - w), b.y.coerceIn(0f, ui.lh - h), w, h)
    }

    /** 鼠标在窗口的哪条边 / 哪个角上（可以拖着改大小）；都不是返回 null */
    private fun grabAt(mx: Int, my: Int): Grab? {
        val w = winRect
        if (w.width <= 0f) return null
        val e = EDGE_GRAB
        val inX = mx >= w.x - e && mx <= w.right + e
        val inY = my >= w.y - e && my <= w.bottom + e
        if (!inX || !inY) return null
        val left = mx <= w.x + e
        val right = mx >= w.right - e
        val top = my <= w.y + e
        val bottom = my >= w.bottom - e
        return when {
            top && left -> Grab.TOP_LEFT
            top && right -> Grab.TOP_RIGHT
            bottom && left -> Grab.BOTTOM_LEFT
            bottom && right -> Grab.BOTTOM_RIGHT
            left -> Grab.LEFT
            right -> Grab.RIGHT
            top -> Grab.TOP
            bottom -> Grab.BOTTOM
            else -> null
        }
    }

    private fun beginGrab(g: Grab, mx: Int, my: Int) {
        grab = g
        grabStart = winRect
        grabX = mx
        grabY = my
        dragWin = winRect
    }

    /** 按下鼠标：按在边 / 角上就开始拖着改大小，返回 true（这次点击不再交给别的东西） */
    private fun beginWindowResize(mx: Int, my: Int): Boolean {
        val g = grabAt(mx, my) ?: return false
        beginGrab(g, mx, my)
        return true
    }

    /** 按在顶栏的空白处（没点到任何按钮）：拖着移动窗口；双击恢复默认大小 */
    private fun beginWindowMove(mx: Int, my: Int): Boolean {
        val w = winRect
        if (w.width <= 0f || mx < w.x || mx > w.right || my < w.y || my > w.y + MOVE_STRIP) return false
        val now = System.currentTimeMillis()
        if (now - lastMoveClick < 350L) {
            lastMoveClick = 0L
            module.setWindowFrame(null)
            return true
        }
        lastMoveClick = now
        beginGrab(Grab.MOVE, mx, my)
        return true
    }

    private fun dragWindow(mx: Int, my: Int) {
        val g = grab ?: return
        val s = grabStart
        val dx = (mx - grabX).toFloat()
        val dy = (my - grabY).toFloat()
        var x1 = s.x; var y1 = s.y; var x2 = s.right; var y2 = s.bottom
        if (g == Grab.MOVE) {
            x1 += dx; x2 += dx; y1 += dy; y2 += dy
            val w = s.width; val h = s.height
            val x = x1.coerceIn(0f, ui.lw - w)
            val y = y1.coerceIn(0f, ui.lh - h)
            dragWin = LayoutBounds(x, y, w, h)
            return
        }
        val minW = min(MIN_WIN_W, ui.lw)
        val minH = min(MIN_WIN_H, ui.lh)
        if (g == Grab.LEFT || g == Grab.TOP_LEFT || g == Grab.BOTTOM_LEFT) x1 = (s.x + dx).coerceIn(0f, x2 - minW)
        if (g == Grab.RIGHT || g == Grab.TOP_RIGHT || g == Grab.BOTTOM_RIGHT) x2 = (s.right + dx).coerceIn(x1 + minW, ui.lw)
        if (g == Grab.TOP || g == Grab.TOP_LEFT || g == Grab.TOP_RIGHT) y1 = (s.y + dy).coerceIn(0f, y2 - minH)
        if (g == Grab.BOTTOM || g == Grab.BOTTOM_LEFT || g == Grab.BOTTOM_RIGHT) y2 = (s.bottom + dy).coerceIn(y1 + minH, ui.lh)
        dragWin = LayoutBounds(x1, y1, x2 - x1, y2 - y1)
    }

    /** 松开鼠标：把拖好的窗口存起来（按占屏幕的比例存） */
    private fun endWindowDrag() {
        val w = dragWin
        // 只点了一下、没真的挪动或改大小：不存（不然默认大小会被存成占屏幕的比例，换屏幕比例时跟着变）
        val s = grabStart
        val moved = w != null && (abs(w.x - s.x) > 0.5f || abs(w.y - s.y) > 0.5f || abs(w.width - s.width) > 0.5f || abs(w.height - s.height) > 0.5f)
        if (grab != null && w != null && moved && ui.lw > 0f && ui.lh > 0f) {
            module.setWindowFrame(floatArrayOf(w.x / ui.lw, w.y / ui.lh, w.width / ui.lw, w.height / ui.lh))
        }
        grab = null
        dragWin = null
    }

    /** 鼠标移到能改大小的边 / 角上时边框微微发亮（顶部那条移动用的空白不画任何东西） */
    private fun drawWindowHints() {
        val w = winRect
        val hover = grab ?: grabAt(ui.mx, ui.my)
        val k = edgeGlow.tick(if (hover != null && hover != Grab.MOVE) 1f else 0f).coerceIn(0f, 1f)
        if (k > 0.01f) ui.ctx.drawShape(w, ShapeStyle(Color.TRANSPARENT, Theme.WINDOW_RADIUS, 1.5f, Color(1f, 1f, 1f, 0.35f * k)))
    }

    private val edgeGlow = me.sorihiko.dango.musicui.Spring(300f, 26f)

    /** 这一帧胶囊的位置，和"胶囊 → 整个窗口"之间现在的大小（[drawWindow] 里算好，内容画完之后再画） */
    private var capsule = LayoutBounds()
    /** 胶囊停着（完全露出来）时的位置 */
    private var capRest = LayoutBounds()
    private var island = LayoutBounds()
    private var islandRadius = CAPSULE_H / 2f
    /**
     * 胶囊露出来多少（0 = 完全收起）：主页上有播放台，胶囊的功能重复，滑到窗口底下藏起来；
     * 别的页面再滑回来
     */
    private val capShow = me.sorihiko.dango.musicui.Spring(260f, 26f, if (ScreenState.page == Page.HOME) 0f else 1f)
    private var capAmount = 1f
    /** 胶囊完全收起了：不画、不响应点击 */
    private val capHidden get() = capAmount < 0.01f
    /** 正在播放页这一次从哪里长出来：主页上从播放台的封面，别的页面从胶囊 */
    private var growFrom: LayoutBounds? = null
    /** 这一次展开 / 收起是不是从主页的封面长出来：只在完全收起或完全展开时重新决定，动画中间换页面不会让它跳 */
    private var growHome = ScreenState.page == Page.HOME
    private var lastP = 0f
    /** 这一帧窗口画在哪（打开时有一小段往上移的动画，和 [winRect] 差几像素）：胶囊滑动时按它裁剪 */
    private var winShown = LayoutBounds()

    private fun drawWindow(alpha: Float) {
        val base = dragWin ?: savedWin()
        winRect = base
        val win = LayoutBounds(base.x, base.y + (1f - alpha) * 12f, base.width, base.height)
        winShown = win
        Theme.drawPanel(ui.ctx, win, Theme.WINDOW_RADIUS, Theme.PANEL_WINDOW, Theme.DIALOG_SHADOW, border = Color.TRANSPARENT)

        // 胶囊悬浮在底部中间；内容一直延伸到窗口底部，滚动时从胶囊后面经过。
        // 主页上胶囊往下滑出窗口藏起来（内容的版式按它停着的位置算，不跟着动画变）
        val onHome = ScreenState.page == Page.HOME
        capAmount = capShow.tick(if (onHome) 0f else 1f).coerceIn(0f, 1f)
        if (capHidden) bar.closePanels()
        val capW = min(win.width - 48f, 880f)
        val rest = LayoutBounds(win.x + (win.width - capW) / 2f, win.bottom - 14f - CAPSULE_H, capW, CAPSULE_H)
        val cap = LayoutBounds(rest.x, rest.y + (1f - capAmount) * (CAPSULE_H + 24f), capW, CAPSULE_H)
        capsule = cap
        capRest = rest
        val p = np.p
        // 正在播放页从哪里长出来：主页上从播放台的封面（上一帧画的位置；展开后主页不再画，位置就停在那里）。
        // 只在正在播放页开着时算：关着时胶囊就是胶囊，滑出主页的过程中里面的东西照常画
        if (lastP <= 0f || lastP >= 0.999f) growHome = onHome
        lastP = p
        // home.coverRect 只在主页画的时候更新，离开主页后还是最后画的位置
        growFrom = if (growHome && p > 0f) home.coverRect else null
        // 正在播放页展开着时收缩的目标用胶囊停着的位置：主页上胶囊藏在窗口底下，从主页切到别的页面（点队列）时它还没滑回来
        val from = growFrom ?: if (p > 0f) rest else cap
        val fromRadius = growFrom?.let { it.width * 0.08f } ?: (CAPSULE_H / 2f)
        island = if (p <= 0f) cap else lerpRect(from, win, p)
        islandRadius = fromRadius + (Theme.WINDOW_RADIUS - fromRadius) * p

        // 正在播放页完全展开后盖住整个窗口，下面的内容不用画
        if (p < 0.999f) {
            val topY = win.y + 10f
            val topBar = LayoutBounds(win.x + 16f, topY, win.width - 32f, TOP_H)
            val contentY = topY + TOP_H + 12f
            val content = LayoutBounds(win.x + 24f, contentY, win.width - 48f, win.bottom - 4f - contentY)
            ui.popup = if (capHidden) null else bar.popupRect.takeIf { it.width > 0f }
            ui.blockers.clear()
            top.overlayRects(ui.blockers)
            // 右键菜单（上一帧画的位置）底下的行不响应悬停
            if (trackMenu.rect.width > 0f) ui.blockers += trackMenu.rect
            // 正在播放页展开的过程中，下面的内容不再响应悬停
            ui.occluder = if (p > 0.02f) win else if (capHidden) null else cap
            top.draw(topBar)
            ui.bottomInset = if (onHome) 0f else content.bottom - rest.y + 10f
            drawContent(content, rest)
            ui.occluder = null
            ui.popup = null
            ui.blockers.clear()
        }
        // 正在播放页的底色：先垫一块实心的底（后面的游戏画面透不过来），再把封面放大铺上去，
        // 接下来在 drawFloating 里被磨砂模糊成流动的色块。胶囊本身是实心的，不用垫
        if (p > 0f) {
            // 胶囊没完全升上来时，露在窗口外面的部分不画（裁剪不能套着用：底在这里单独裁，drawFluid 自己合进它的裁剪）
            // 页面上的中日韩文还攒着没画：先画掉，实心的底才盖得住它们（也不会被截进磨砂里）
            ui.flushTextNow()
            val outer = if (capAmount < 1f) win else null
            if (outer != null) ui.beginClip(outer)
            ui.ctx.drawShape(island, ShapeStyle(Theme.PANEL_WINDOW, islandRadius))
            if (outer != null) ui.endClip()
            np.drawFluid(island, islandRadius, 0.5f + 0.5f * p, outer)
        }
    }

    /** 浮在内容上面的东西：胶囊（或者它长成的正在播放页）、顶栏弹出的菜单 */
    private fun drawFloating() {
        val ctx = ui.ctx
        val before = ui.hits.size
        val p = np.p
        val cap = capsule
        val fromCover = growFrom
        // 胶囊收起、正在播放页也没展开：这一块什么都没有
        val shown = p > 0f || !capHidden
        if (shown) {
            // 胶囊滑进 / 滑出窗口底部时，露在窗口外面的部分不画
            val sliding = capAmount < 1f
            if (sliding) ui.beginClip(winShown)
            if (p < 1f && fromCover == null) {
                // 胶囊下面压着一团强调色的光晕
                val glowW = cap.width * 0.6f
                ctx.pushOpacity((1f - p) * capAmount)
                ctx.drawShape(LayoutBounds(cap.x + (cap.width - glowW) / 2f, cap.bottom - 36f, glowW, 32f),
                    ShapeStyle(Color.TRANSPARENT, 16f, shadow = ShadowStyle(RED.copy(a = 0.16f), 30f, Vec2(0f, -6f))))
                ctx.popOpacity()
            }
            // 展开时先铺磨砂（把垫着的封面模糊成颜色），再盖上慢慢淡掉的实心胶囊
            if (p > 0f) ctx.drawGlass(island, NOW_FROST.copy(radius = islandRadius))
            if (p < 1f) {
                ctx.pushOpacity(1f - p)
                Theme.drawPanel(ctx, island, islandRadius, Theme.PANEL_RAISED, if (fromCover == null) CAPSULE_SHADOW else ShadowStyle())
                ctx.popOpacity()
            }
            // 胶囊里的东西在展开的前三分之一淡出；唱片在展开过程中交给正在播放页画（它要变成大封面）。
            // 从主页的封面展开时胶囊是收起的，不画
            if (p < 0.33f && fromCover == null && !capHidden) {
                ctx.pushOpacity((1f - p * 3f) * capAmount)
                bar.draw(cap, p <= 0f)
                ctx.popOpacity()
            }
            if (sliding) ui.endClip()
            if (p > 0f) np.draw(island, fromCover ?: bar.discAt(capRest), bar.discAngle, fromCover != null)
        }
        if (p < 0.999f) top.drawOverlays()

        // 浮层画在最上面，点击也要先轮到它们（点到的是第一个命中的区域）
        val floating = ui.hits.subList(before, ui.hits.size).toList()
        repeat(floating.size) { ui.hits.removeAt(ui.hits.size - 1) }
        // 胶囊 / 正在播放页的空白处也要挡住点击，不然会点到底下那首歌
        ui.hits.addAll(0, if (shown) floating + listOf(island to {}) else floating)
        // 右键菜单在最最上面：画在胶囊和顶栏菜单之后，点击也排在它们前面
        val menuFrom = ui.hits.size
        if (np.open) trackMenu.close()
        trackMenu.draw(winShown)
        val menuHits = ui.hits.subList(menuFrom, ui.hits.size).toList()
        repeat(menuHits.size) { ui.hits.removeAt(ui.hits.size - 1) }
        ui.hits.addAll(0, menuHits)
        drawWindowHints()
    }

    private fun drawContent(area: LayoutBounds, cap: LayoutBounds) {
        // 底部小字只在有提示（读取失败等）时显示
        val foot = I18n.message(Library.status)
        // 提示文字放在胶囊上面，不被它挡住
        if (foot.isNotEmpty()) ui.text(ui.trim(foot, area.width, 10f, Theme.FONT_SEMIBOLD), area.x, area.bottom - ui.bottomInset - 13f, 10f, RED, Theme.FONT_SEMIBOLD)
        val body = LayoutBounds(area.x, area.y, area.width, area.height - (if (foot.isNotEmpty()) 18f else 4f))
        // 滚轮区域：哪一页画了，哪一页才有
        grid.area = LayoutBounds()
        home.area = LayoutBounds()
        tracks.area = LayoutBounds()
        settings.area = LayoutBounds()
        artistPage.area = LayoutBounds()
        rail.area = LayoutBounds()

        val s = ScreenState
        // 在"歌单"页但还没有打开的歌单（刚登录 / 刚换音源，歌单还没读到）：读到了就打开左边当前那一组的第一个
        if (s.page == Page.PLAYLIST && s.libraryMode && s.opened == null) {
            val cloud = CloudDrives.id(MusicSources.selected)
            val first = when (s.libraryTab) {
                0 -> Library.playlists.firstOrNull { it.owned && it.id != cloud }
                1 -> Library.playlists.firstOrNull { !it.owned && !it.album && it.id != cloud }
                else -> Library.albums?.firstOrNull()
            }
            first?.let { openPlaylist(it, null, true) }
        }
        // 设置页的标签切换、列表 / 封面墙切换有自己的过渡动画，不算换页（否则整页会从透明重新淡入，看起来闪一下）
        val key = "${s.page}|${s.opened?.id}|${s.lastQuery}|${s.artist?.source}|${s.artist?.id}|${s.artist?.name}"
        if (key != pageKey) {
            pageKey = key
            ui.pageAt = System.currentTimeMillis()
            tracks.onPageChanged()
        }

        when (s.page) {
            // 播放台的大小按不带底部提示的高度算：提示出现 / 消失时版式不跳
            Page.HOME -> home.draw(body, area.height - 4f)
            Page.RECOMMEND -> {
                val rec = Library.recommend
                val items = if (rec.isNullOrEmpty()) Library.playlists else rec
                val label = if (rec.isNullOrEmpty()) I18n.text("Your playlists") else I18n.text("Recommended playlists")
                grid.draw(body, I18n.text("Recommended"), "$label · ${items.size}", items, Library.recommendLoading && items.isEmpty())
            }
            Page.CHARTS -> {
                val c = Library.charts ?: emptyList()
                grid.draw(body, I18n.text("Charts"), I18n.format("%d charts", c.size), c, Library.chartsLoading)
            }
            Page.PARTY -> ui.itemAnim(0) { party.draw(LayoutBounds(body.x, body.y, body.width, body.height - ui.bottomInset)) }
            Page.SETTINGS -> settings.draw(body)
            Page.ARTIST -> artistPage.draw(body)
            else -> if (s.page == Page.PLAYLIST && s.libraryMode) {
                // "歌单"页：左边一列自己的歌单（只到胶囊上面），右边是选中歌单的歌
                val railW = min(224f, body.width * 0.3f)
                rail.draw(LayoutBounds(body.x, body.y, railW, cap.y - 12f - body.y - (if (foot.isNotEmpty()) 20f else 0f)))
                val right = LayoutBounds(body.x + railW + 18f, body.y, body.width - railW - 18f, body.height)
                if (s.opened != null) tracks.draw(right)
                else ui.text(I18n.text("Pick a playlist on the left"), right.x + 4f, right.y + 8f, 12f, Theme.TEXT_TERTIARY)
            } else tracks.draw(body)
        }
    }

    // ---------------------------------------------------------------- 鼠标

    /** 鼠标在不在顶栏弹出的菜单上 */
    private fun overlayAt(mx: Int, my: Int): Boolean {
        val rects = ArrayList<LayoutBounds>()
        top.overlayRects(rects)
        return rects.any { it.contains(mx, my) }
    }

    fun mouseClicked(mouseButton: Int) {
        if (closingAt != 0L || closed) return
        val mx = ui.mx
        val my = ui.my
        if (login.visible) {
            login.mouseClicked(mx, my, mouseButton)
            return
        }
        // 右键菜单开着：点到外面（左键右键都算）只是关掉它
        if (trackMenu.mouseDown(mx, my)) return
        // 点在菜单里：只交给菜单（不让底下的播放栏、滚动条、窗口边缘先接走），右键不返回上一页
        if (trackMenu.open && trackMenu.rect.contains(mx, my)) {
            if (mouseButton == 0) ui.hits.firstOrNull { it.first.contains(mx, my) }?.second?.invoke()
            return
        }
        if (mouseButton == 0 && beginWindowResize(mx, my)) return
        if (mouseButton == 0 && settings.resetKeyAt(mx, my)) return
        if (settings.bindMouse(mouseButton)) return
        val mouseKey = Keys.mouse(mouseButton)
        if (mouseKey == module.openKey.value) {
            if (!openKeyHeld) {
                openKeyHeld = true
                module.consumeOpenKey()
                close()
            }
            return
        }
        if (module.handleHotkey(mouseKey)) return
        // 右键点在歌曲上（而且没被胶囊、面板盖住）：弹出这首歌的菜单
        if (mouseButton == 1 && !np.open) {
            val under = ui.hits.filter { it.first.contains(mx, my) }
            val topHit = under.firstOrNull()?.first
            // 点在一行里的歌手名 / 专辑名上：最上面的是那个小链接，菜单还是它所在那一行的
            val rowHit = under.getOrNull(1)?.first?.takeIf { r ->
                topHit != null && topHit.x >= r.x && topHit.y >= r.y && topHit.right <= r.right + 0.5f && topHit.bottom <= r.bottom + 0.5f
            }
            val menu = if (topHit == null) null
                else ui.rightHits.firstOrNull { it.first === topHit } ?: rowHit?.let { r -> ui.rightHits.firstOrNull { it.first === r } }
            if (menu != null) {
                menu.second()
                return
            }
        }
        // 鼠标侧键 / 右键：返回上一页
        if (mouseButton == 1 || mouseButton == 3) {
            if (np.open) np.open = false else goBack()
            return
        }
        if (mouseButton != 0) return
        if (np.open) {
            if (np.mouseDown(mx, my)) return
        } else {
            // 胶囊收起时它上一次画的位置已经没东西了，不能再按到它的进度条 / 音量
            if (!capHidden && bar.mouseDown(mx, my)) return
            if (tracks.scrollbarDown(mx, my)) return
        }
        val hit = ui.hits.firstOrNull { it.first.contains(mx, my) }
        settings.onClickElsewhere(hit)
        if (hit == null || hit.first !== top.searchRect) top.searchFocused = false
        if (hit == null || !top.isMenuHit(hit.first)) top.menuOpen = false
        if (hit == null || hit.first !== tracks.filterRect) tracks.filterFocused = false
        if (hit == null || hit.first !== rail.filterRect) rail.filterFocused = false
        if (hit == null || hit.first !== party.codeRect) party.codeFocused = false
        if (hit == null || hit.first !== party.proxyRect) party.commitProxy()
        // 主页的进度胶囊：最上面的点击区域就是它才开始拖（胶囊、顶栏菜单、播放栏的面板盖在上面时不算）
        if (!np.open && hit != null && hit.first === home.seekHit && (capHidden || !bar.popupAt(mx, my)) && !overlayAt(mx, my) && home.mouseDown(mx, my)) return
        if ((hit == null || hit.first === island) && beginWindowMove(mx, my)) return
        hit?.second?.invoke()
    }

    /** 按住鼠标拖动时调用 */
    fun mouseDragged() {
        if (closingAt != 0L || closed) return
        if (grab != null) {
            dragWindow(ui.mx, ui.my)
            return
        }
        if (tracks.sbDragging) {
            tracks.scrollbarDrag((platform.mouseY / ui.scale).toInt())
            return
        }
        if (login.visible) return
        if (np.open) np.mouseDrag(ui.mx) else {
            bar.mouseDrag(ui.mx, ui.my)
            home.mouseDrag(ui.mx)
        }
    }

    fun mouseReleased() {
        if (module.openKey.value < 0) openKeyHeld = false
        endWindowDrag()
        bar.mouseUp()
        np.mouseUp()
        home.mouseUp()
        tracks.scrollbarUp()
        settings.stopDrag()
    }

    /** 滚轮：[wheel] 正数向上；(x, y) 是滚动时鼠标的窗口像素位置 */
    fun scroll(wheel: Int, x: Int, y: Int) {
        if (closingAt != 0L || closed) return
        if (wheel == 0 || login.visible) return
        val lx = (x / ui.scale).toInt()
        val ly = (y / ui.scale).toInt()
        // 按住 Ctrl 滚得快十倍
        val step = (if (wheel > 0) -3 else 3) * (if (platform.ctrlDown) 10 else 1)
        // 右键菜单：在选歌单那一页上翻歌单；别的地方滚动就关掉菜单（下面照常滚）
        if (trackMenu.scroll(wheel, lx, ly)) return
        when {
            np.open -> np.scroll(wheel)
            bar.add.open && bar.add.panelRect.contains(lx, ly) -> bar.add.scroll(wheel)
            // 别的小面板（音量条等）上滚轮不滚下面的列表
            !capHidden && bar.popupAt(lx, ly) -> {}
            settings.area.contains(lx, ly) -> settings.scroll(wheel)
            rail.area.contains(lx, ly) -> rail.scroll(wheel)
            home.area.contains(lx, ly) -> home.scroll(wheel)
            grid.area.contains(lx, ly) -> grid.scroll(wheel)
            artistPage.area.contains(lx, ly) -> artistPage.scroll(wheel)
            tracks.area.contains(lx, ly) -> tracks.scroll(wheel, step)
        }
    }

    // ---------------------------------------------------------------- 键盘

    /** 按键：[keyCode] 是 [Keys] 键码 */
    fun keyTyped(typedChar: Char, keyCode: Int) {
        if (closingAt != 0L || closed) {
            if (keyCode == module.openKey.value) module.consumeOpenKey()
            return
        }
        if (login.visible) {
            login.keyTyped(keyCode)
            return
        }
        // 右键菜单开着：Esc / 退格先关掉它
        if (trackMenu.open && (keyCode == Keys.ESCAPE || keyCode == Keys.BACK)) {
            trackMenu.close()
            return
        }
        // 正在输入 / 录按键的地方先拿走按键
        if (settings.keyTyped(typedChar, keyCode)) return
        if (top.keyTyped(typedChar, keyCode)) return
        if (rail.keyTyped(typedChar, keyCode)) return
        if (party.keyTyped(typedChar, keyCode)) return
        if (tracks.filterKeyTyped(typedChar, keyCode)) return
        if (keyCode != Keys.NONE && keyCode == module.openKey.value) {
            if (!openKeyHeld) {
                openKeyHeld = true
                module.consumeOpenKey()
                close()
            }
            return
        }
        // 自己设的快捷键在播放器里也能用
        if (keyCode != Keys.ESCAPE && keyCode != module.openKey.value && module.handleHotkey(keyCode)) return
        // 正在播放页展开时：Esc / 退格先收起它，歌曲列表的快捷键不响应
        if (np.open) {
            when {
                keyCode == Keys.ESCAPE || keyCode == Keys.BACK -> np.open = false
                keyCode == Keys.SPACE -> MusicPlayer.togglePause()
                keyCode == Keys.RIGHT -> MusicPlayer.seek(MusicPlayer.shownPositionMs + 5000)
                keyCode == Keys.LEFT -> MusicPlayer.seek(MusicPlayer.shownPositionMs - 5000)
            }
            return
        }
        if (tracks.shortcutBefore(keyCode)) return
        when {
            // 其它页面 Ctrl+F 是全网搜索
            platform.ctrlDown && keyCode == Keys.F -> top.searchFocused = true
            keyCode == Keys.SPACE -> MusicPlayer.togglePause()
            keyCode == Keys.BACK -> goBack()
            tracks.coverflowKey(keyCode) -> {}
            keyCode == Keys.RIGHT -> MusicPlayer.seek(MusicPlayer.shownPositionMs + 5000)
            keyCode == Keys.LEFT -> MusicPlayer.seek(MusicPlayer.shownPositionMs - 5000)
            keyCode == Keys.ESCAPE -> close()
        }
    }

    /** 松开打开键后，下一次按下才是关闭；长按重复事件不算新按下。 */
    fun keyReleased(keyCode: Int) {
        if (keyCode == module.openKey.value) openKeyHeld = false
    }
}

/** 播放器窗口最小多大（逻辑像素）：再小顶栏和胶囊就排不下了 */
private const val MIN_WIN_W = 880f
private const val MIN_WIN_H = 480f
/** 默认多大（逻辑像素）：16:9 屏幕上大约占宽 67%、高 79% */
private const val DEFAULT_WIN_W = 950f
private const val DEFAULT_WIN_H = 630f
/** 窗口边缘里外多宽算"按在边上"（可以拖着改大小） */
private const val EDGE_GRAB = 6f
/** 窗口顶部多高算顶栏：按在它的空白处能拖着移动窗口 */
private const val MOVE_STRIP = 62f
/** 顶栏和胶囊的高度 */
private const val TOP_H = 44f
private const val CAPSULE_H = 68f

/** 胶囊下面的阴影：把它从窗口上托起来 */
private val CAPSULE_SHADOW = ShadowStyle(Color(0f, 0f, 0f, 0.30f), 24f, Vec2(0f, -7f))
/**
 * 正在播放页的磨砂：只模糊、压暗，没有边缘的折射和高光。
 * 把垫在下面的封面化成一片流动的颜色，上面的白字看得清
 */
private val NOW_FROST = GlassStyle(
    radius = Theme.WINDOW_RADIUS,
    tint = Color(0.03f, 0.03f, 0.05f, 0.34f),
    maxLuma = 0.30f,
    saturation = 1.75f,
    frost = 1f,
    refraction = 0f,
    bevel = 0f,
    dispersion = 0f,
    highlight = 0f,
    shadow = ShadowStyle(Color(0f, 0f, 0f, 0f), 0f),
    // 磨砂模糊得很开：靠边的地方只取里面的颜色，不把窗口外面的游戏画面混进来
    sampleInset = 96f,
)
