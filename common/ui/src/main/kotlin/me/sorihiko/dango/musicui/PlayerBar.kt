package me.sorihiko.dango.musicui

import me.sorihiko.dango.i18n.I18n

import me.sorihiko.dango.module.impls.music.NeteaseMusicModule
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.MusicSources
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShadowStyle
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.ui.Vec2
import me.sorihiko.dango.utils.Color

import kotlin.math.abs
import kotlin.math.max

/**
 * 底部悬浮的胶囊播放条：左边一张旋转的唱片（点它展开正在播放页）和当前歌曲（红心 / 加到歌单），中间播放模式 / 上一首 / 播放 / 下一首 / 队列，
 * 右边音质 / 均衡器 / 变速变调 + 音量（一个小喇叭，鼠标移上去才在上面弹出竖着的音量条），底部进度条
 */
internal class PlayerBar(private val screen: MusicScreen, private val module: NeteaseMusicModule) {
    private val ui = screen.ui
    /** 变速变调、均衡器的按钮和面板（同时只开一个） */
    val tune = TunePanel(ui).also { t -> t.onOpen = { eq.open = false; add.open = false; quality.open = false } }
    val eq: EqPanel = EqPanel(ui).also { e -> e.onOpen = { tune.open = false; add.open = false; quality.open = false } }
    /** 红心旁边的"+"：加到自建歌单 */
    val add: AddPanel = AddPanel(ui).also { a -> a.onOpen = { tune.open = false; eq.open = false; quality.open = false } }
    /** 右边的音质标签：给当前这首换音质 */
    val quality: QualityPanel = QualityPanel(ui).also { q -> q.onOpen = { tune.open = false; eq.open = false; add.open = false } }
    /** 开着的那个面板（没开是空的）：画下面的内容时鼠标在这里不算悬停 */
    val popupRect: LayoutBounds get() = listOf(eq.panelRect, tune.panelRect, add.panelRect, quality.panelRect, volPop).firstOrNull { it.width > 0f } ?: LayoutBounds()

    /** (mx, my) 在不在任何一个面板上（正在收起的也算） */
    fun popupAt(mx: Int, my: Int): Boolean =
        listOf(eq.panelRect, tune.panelRect, add.panelRect, quality.panelRect, volPop).any { it.width > 0f && it.contains(mx, my) }

    private var lastSubtitle = ""
    private var subtitleAt = 0L
    private var lastSkipNotice = 0L
    private var lastBlockedNotice = 0L
    private var failedMembers = emptySet<String>()
    private var progRect = LayoutBounds()
    /** 小喇叭按钮、弹出的音量条（没弹出是空的）、条里那道竖槽 */
    private var volBtn = LayoutBounds()
    private var volPop = LayoutBounds()
    private var volTrack = LayoutBounds()
    private val volOpen = Spring(320f, 26f)
    private val volHover = Spring(300f, 26f)
    /** 鼠标最后一次在喇叭 / 音量条上的时间：从喇叭往上挪到音量条的路上离开一下不会马上收起 */
    private var volSeenAt = 0L
    /** 正在拖进度条：拖的时候只移动显示的位置，松开才真正跳过去（拖动过程中不反复重新解码） */
    private var seeking = false
    private var seekFraction = 0f
    /** 正在拖音量条（只有按在弹出的音量条上开始的拖动才改音量） */
    private var volDragging = false

    /** 一个按钮的动画：悬停底圈渐显、点击先缩再弹回、开关类按钮的选中颜色渐变 */
    internal class Anim {
        val hover = Spring(300f, 26f)
        val press = Spring(420f, 13f)
        val on = Spring(240f, 24f)
    }
    private val prevA = Anim()
    private val playA = Anim()
    private val nextA = Anim()
    private val queueA = Anim()
    private val modeA = Anim()
    private val likeA = Anim()
    /** 播放 ↔ 暂停图标的过渡 */
    private val playMorph = Spring(320f, 26f)
    /** 进度条上的圆钮：鼠标移上去时渐显 */
    private val progKnob = Spring(300f, 26f)

    /** 胶囊左边那张唱片的位置和转角：正在播放页展开时，封面从这里长出去 */
    fun discAt(bar: LayoutBounds) = LayoutBounds(bar.x + 10f, bar.y + (bar.height - 48f) / 2f, 48f, 48f)
    var discAngle = 0f
        private set
    private var spinNanos = 0L
    private var spinSpeed = 0f
    private val discBeat = Spring(300f, 18f)
    private val discHover = Spring(300f, 22f)

    /** 弹出的小面板（变速变调 / 均衡器 / 加到歌单 / 音质）有没有开着的 */
    val panelOpen: Boolean get() = tune.open || eq.open || add.open || quality.open

    /**
     * 把播放器那边的事（房主不让控制、这首放不了跳过了、房间里有人放不了）变成界面上的提示。
     * 每帧调一次，不管胶囊这一帧画没画（正在播放页展开时胶囊不画）
     */
    fun pollNotices() {
        val key = MusicPlayer.shownTrack?.key
        // 一起听：房主没开"允许成员控制"时点了切歌 / 暂停 / 拖进度
        val blockedAt = MusicPlayer.blockedNotice
        if (lastBlockedNotice != blockedAt) {
            lastBlockedNotice = blockedAt
            if (blockedAt != 0L) Library.showTemporaryStatus(I18n.text("The host has turned off member control. You can only follow the host's music."), 3_000L)
        }
        val skipAt = MusicPlayer.skipNotice
        if (lastSkipNotice != skipAt) {
            lastSkipNotice = skipAt
            val remaining = 5_000_000_000L - (System.nanoTime() - skipAt)
            // 重开界面不重放过期事件，也不延长仍在显示的提示。
            if (skipAt != 0L && remaining > 0L) Library.showTemporaryStatus(
                I18n.text("This song could not be played. Skipped to the next song."), remaining / 1_000_000L)
        }
        val failures = me.sorihiko.dango.party.ListenParty.members.filter {
            it.failedTrack.isNotEmpty() && it.failedTrack == key
        }.map { it.uid + ":" + it.failedTrack }.toSet()
        if ((failures - failedMembers).isNotEmpty()) {
            Library.showTemporaryStatus(I18n.text("Someone in the room cannot play this song. Check the room member list; account access, region or network may be the cause."), 8_000L)
        }
        failedMembers = failures
    }

    /** 收起播放栏上弹出的小面板 */
    fun closePanels() {
        tune.open = false
        eq.open = false
        add.open = false
        quality.open = false
    }

    /**
     * 画胶囊里的内容（玻璃底由外面画）。
     * [showDisc] = false 时不画唱片：正在播放页展开的过程中，唱片由那边画（它要变成大封面）
     */
    fun draw(bar: LayoutBounds, showDisc: Boolean) {
        val ctx = ui.ctx
        val t = MusicPlayer.shownTrack
        val playing = MusicPlayer.shownState == MusicPlayer.State.PLAYING
        // 上面一排放唱片、歌名、按钮和音量（中线在 [cy]），下面是进度条
        val cy = bar.y + 27f

        // 左：旋转的唱片（圆形封面），放歌时转，暂停时慢慢停下；跟着鼓点往外冒一圈光
        val disc = discAt(bar)
        val nowNanos = System.nanoTime()
        val sdt = if (spinNanos == 0L) 0f else ((nowNanos - spinNanos) / 1e9f).coerceIn(0f, 0.1f)
        spinNanos = nowNanos
        spinSpeed += ((if (playing) 30f else 0f) - spinSpeed) * (1f - kotlin.math.exp(-sdt / 0.5f))
        discAngle = (discAngle + spinSpeed * sdt) % 360f
        val pulse = discBeat.tick(if (playing && !MusicPlayer.external) MusicPlayer.beatPulse(MusicPlayer.positionMs) else 0f).coerceIn(0f, 1.2f)
        val hov = discHover.tick(if (t != null && ui.hover(disc)) 1f else 0f).coerceIn(0f, 1f)
        if (showDisc) {
            if (pulse > 0.02f) {
                val ring = disc.scaled(1.08f + 0.16f * pulse)
                ctx.drawShape(ring, ShapeStyle(Color.TRANSPARENT, ring.height / 2f, 1.5f, RED.copy(a = 0.6f * pulse.coerceAtMost(1f))))
            }
            drawDisc(disc.scaled(1f + 0.08f * hov), t, discAngle)
        }
        // 点唱片：展开正在播放页
        if (t != null) ui.hits += disc to { screen.openNowPlaying() }

        // 歌名 / 歌手
        val infoX = disc.right + 12f
        val cx = bar.x + bar.width / 2f
        // 左边界：播放模式按钮（中间那组最左边）再留一点空
        val leftLimit = cx - 98f - 16f - 10f
        // 歌名后面的小按钮：红心、加到歌单的 +；放不下（窗口太窄）就不显示，免得压到播放模式按钮
        val likeWanted = t != null && MusicPlayer.libraryActions(t) && MusicSources.api(t.source).canLike
        val addWanted = add.available(t)
        val room = leftLimit - infoX - 40f - 12f
        val likeShown = likeWanted && room >= 32f
        val addShown = addWanted && room >= (if (likeShown) 64f else 32f)
        if (!addShown) add.open = false
        val extras = (if (likeShown) 32f else 0f) + (if (addShown) 32f else 0f)
        val infoW = (leftLimit - infoX - extras - (if (extras > 0f) 12f else 8f)).coerceIn(40f, 200f)
        val titleY = bar.y + 14f
        val subY = bar.y + 31f
        val title = t?.name ?: I18n.text("Not playing")
        ui.text(ui.trim(title, infoW, 13f, Theme.FONT_SEMIBOLD), infoX, titleY, 13f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        if (t != null) ui.hits += LayoutBounds(infoX, titleY - 3f, infoW, 18f) to { screen.openNowPlaying() }
        val sub = when {
            t == null -> "-"
            !MusicPlayer.external && MusicPlayer.message.isNotEmpty() -> I18n.message(MusicPlayer.message)
            else -> t.artists.joinToString(" / ")
        }
        if (sub != lastSubtitle) { lastSubtitle = sub; subtitleAt = System.nanoTime() }
        val overflow = ui.width(sub, 11f) - infoW
        if (MusicPlayer.message.isNotEmpty() && overflow > 0f) {
            val seconds = (System.nanoTime() - subtitleAt) / 1e9
            val travel = overflow / 28.0
            val phase = seconds % (travel * 2 + 3)
            val offset = when {
                phase < 1.5 -> 0f
                phase < 1.5 + travel -> ((phase - 1.5) * 28).toFloat()
                phase < 3 + travel -> overflow
                else -> (overflow - (phase - 3 - travel) * 28).toFloat()
            }
            // 裁剪不能套着用：胶囊滑进滑出时外面有一层窗口的裁剪，画完换回去，不能直接关掉
            val outer = ui.mt.clip
            val sc = LayoutBounds(infoX, subY - 4f, infoW, 20f)
            ui.beginClip(outer?.let { sc.intersect(it) } ?: sc)
            ui.text(sub, infoX - offset, subY, 11f, Theme.TEXT_SECONDARY)
            if (outer != null) ui.beginClip(outer) else ui.endClip()
        } else if (t != null && MusicPlayer.message.isEmpty()) {
            // 歌手名可以点，打开歌手页
            drawArtistLinks(screen, t, infoX, subY, infoW, 11f, Theme.TEXT_SECONDARY)
        } else ui.text(ui.trim(sub, infoW, 11f), infoX, subY, 11f, Theme.TEXT_SECONDARY)

        // 红心：支持收藏的音源（网易云、酷狗）登录了才有
        if (t != null && likeShown) {
            Library.ensureLiked(t)
            val likeB = LayoutBounds(infoX + infoW + 8f, cy - 14f, 28f, 28f)
            val k = button(likeB, likeA)
            val on = likeA.on.tick(if (Library.isLiked(t)) 1f else 0f).coerceIn(0f, 1f)
            ui.icon("♥", likeB.x + 14f, likeB.y + 14f, 15f * k, mixColor(Theme.TEXT_SECONDARY, RED, on))
            ui.hits += likeB to { likeA.press.v -= 7f; Library.toggleLike(t) }
        }
        // 加到歌单（红心右边；没有红心就在红心的位置）
        if (t != null && addShown) {
            val ax = infoX + infoW + 8f + (if (likeShown) 32f else 0f)
            add.drawButton(LayoutBounds(ax, cy - 14f, 28f, 28f), t)
        }

        // 中：播放模式 / 上一首 / 播放 / 下一首 / 队列
        drawModeButton(LayoutBounds(cx - 98f - 16f, cy - 16f, 32f, 32f), cy)
        drawTransport(cx, cy, 54f, 40f)
        val queueB = LayoutBounds(cx + 98f - 16f, cy - 16f, 32f, 32f)
        val kQueue = button(queueB, queueA)
        val q = queueA.on.tick(if (ScreenState.page == Page.QUEUE) 1f else 0f)
        ui.icon("≡", queueB.x + queueB.width / 2f, cy, 14f * kQueue, mixColor(Theme.TEXT_PRIMARY, RED, q))
        ui.hits += queueB to {
            queueA.press.v -= 7f
            if (ScreenState.page == Page.QUEUE) screen.goBackOrHome() else screen.go(Page.QUEUE)
        }

        // 进度条：在胶囊底部，右边标时间；鼠标移上去变粗、出现圆钮
        val dur = MusicPlayer.shownDurationMs
        val pos = MusicPlayer.shownPositionMs
        val timeW = ui.width("00:00 / 00:00", 9.5f, Theme.FONT_SEMIBOLD)
        progRect = LayoutBounds(infoX, bar.bottom - 13f, bar.right - 30f - timeW - 12f - infoX, 3f)
        val kn = progKnob.tick(if (seeking || progRect.expand(0f, 6f).contains(ui.mx, ui.my)) 1f else 0f).coerceIn(0f, 1.2f)
        val l = fmtTime(if (seeking && dur > 0) (seekFraction * dur).toLong() else pos)
        ui.text(l, progRect.right + 12f, progRect.y - 3.5f, 9.5f, Theme.TEXT_PRIMARY.copy(a = 0.9f), Theme.FONT_SEMIBOLD)
        ui.text(" / " + fmtTime(dur), progRect.right + 12f + ui.width(l, 9.5f, Theme.FONT_SEMIBOLD), progRect.y - 3.5f, 9.5f, Theme.TEXT_TERTIARY, Theme.FONT_SEMIBOLD)
        val thick = 3f + 2f * kn.coerceAtMost(1f)
        val lane = LayoutBounds(progRect.x, progRect.y + 1.5f - thick / 2f, progRect.width, thick)
        ui.card(lane, Color(1f, 1f, 1f, 0.10f), thick / 2f)
        if (dur > 0) {
            val f = if (seeking) seekFraction else (pos.toDouble() / dur).coerceIn(0.0, 1.0).toFloat()
            ui.card(LayoutBounds(lane.x, lane.y, max(thick, lane.width * f), lane.height), RED, thick / 2f)
            if (kn > 0.01f) {
                val kx = lane.x + lane.width * f
                val ks = 12f * kn
                ctx.drawShape(LayoutBounds(kx - ks / 2f, progRect.y + 1.5f - ks / 2f, ks, ks), ShapeStyle(RED, ks / 2f))
            }
        }

        // 右：音质、均衡器、变速变调 + 小喇叭
        val vy = cy
        val rightEdge = bar.right - 30f - 14f
        val qualityW = if (quality.available) quality.buttonWidth() + 4f else 0f
        volBtn = LayoutBounds(rightEdge + 14f - 32f, vy - 14f, 32f, 28f)
        val tuneX = volBtn.x - BTN_STEP
        // 变速变调紧挨着音量，均衡器再往左一个
        tune.drawButton(LayoutBounds(tuneX, vy - 14f, 32f, 28f), vy)
        eq.drawButton(LayoutBounds(tuneX - BTN_STEP, vy - 14f, 32f, 28f), vy)
        // 和均衡器之间留 4，和均衡器、调音之间的间距一样
        if (qualityW > 0f) quality.drawButton(tuneX - BTN_STEP - qualityW, vy)
        drawVolume(bar, vy)
        tune.drawPanel(bar)
        eq.drawPanel(bar)
        add.drawPanel(bar)
        quality.drawPanel(bar)
    }

    /**
     * 小喇叭和它上面弹出的竖音量条：鼠标在喇叭上、在音量条上（或者两者之间）时弹出，正在拖的时候也不收；
     * 只有按在弹出的音量条上才能拖。条从下往上填强调色，上面一个白色圆钮，下面标着百分比
     */
    private fun drawVolume(bar: LayoutBounds, cy: Float) {
        val ctx = ui.ctx
        val b = volBtn
        val vol = MusicPlayer.volume.coerceIn(0f, 1f)
        val now = System.currentTimeMillis()
        // 弹出条和喇叭之间的空隙也算在里面，鼠标往上挪的时候不会断
        val zone = if (volPop.width > 0f) LayoutBounds(volPop.x, volPop.y, volPop.width, b.bottom - volPop.y) else LayoutBounds()
        val over = b.contains(ui.mx, ui.my) || zone.contains(ui.mx, ui.my)
        if (over || volDragging) volSeenAt = now
        // 别的小面板开着时不弹（会叠在一起），点开别的面板时已经弹出的也收起来
        if (panelOpen && !volDragging) volSeenAt = 0L
        val a = volOpen.tick(if (volDragging || now - volSeenAt < 250L) 1f else 0f).coerceIn(0f, 1f)

        // 喇叭按钮：和旁边的均衡器 / 变速变调按钮一个样子
        val h = volHover.tick(if (over || a > 0.5f) 1f else 0f).coerceIn(0f, 1f)
        ui.card(b, mixColor(Color(1f, 1f, 1f, 0.07f), Theme.CARD_HOVER, h), 9f)
        speaker(b.x + b.width / 2f - 6.5f, cy, vol > 0.5f, if (vol <= 0.001f) Theme.TEXT_TERTIARY else Theme.TEXT_PRIMARY)
        ui.hits += b to {}

        if (a < 0.01f) {
            volPop = LayoutBounds()
            volTrack = LayoutBounds()
            return
        }
        val w = 46f
        val ph = 168f
        val pop = LayoutBounds(b.x + b.width / 2f - w / 2f, bar.y - 10f - ph + (1f - a) * 8f, w, ph)
        volPop = pop
        ctx.pushOpacity(a)
        Theme.drawPanel(ctx, pop, 16f)
        // 竖槽、从下往上的填充、圆钮
        val track = LayoutBounds(pop.x + w / 2f - 3f, pop.y + 18f, 6f, ph - 18f - 40f)
        volTrack = track
        ui.card(track, Theme.TRACK, 3f)
        val fill = track.height * vol
        ui.card(LayoutBounds(track.x, track.bottom - max(6f, fill), track.width, max(6f, fill)), RED, 3f)
        val ky = track.bottom - fill
        val ks = if (volDragging || track.expand(12f, 10f).contains(ui.mx, ui.my)) 15f else 13f
        ctx.drawShape(LayoutBounds(pop.x + w / 2f - ks / 2f, ky - ks / 2f, ks, ks), ShapeStyle(Theme.TEXT_PRIMARY, ks / 2f,
            shadow = ShadowStyle(Color(0f, 0f, 0f, 0.35f), 6f, Vec2(0f, -1f))))
        // 百分比
        val label = "${(vol * 100f).toInt()}%"
        ui.text(label, pop.x + (w - ui.width(label, 11f, Theme.FONT_SEMIBOLD)) / 2f, pop.bottom - 26f, 11f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        ctx.popOpacity()
        // 整个弹出条和它下面到胶囊的空隙都挡住点击（真正的拖动在 mouseDown 里）
        ui.hits += LayoutBounds(pop.x, pop.y, pop.width, max(pop.height, bar.y - pop.y)) to {}
    }

    /** 唱片：圆形封面转到 [angle] 度，外面一圈细边，中间一个小孔 */
    fun drawDisc(b: LayoutBounds, t: me.sorihiko.dango.music.NeteaseTrack?, angle: Float) {
        val ctx = ui.ctx
        val r = b.width / 2f
        ctx.pushTranslate(b.x + r, b.y + r, 0f)
        ctx.pushRotate(angle, 0f, 0f, 1f)
        ui.drawCover(LayoutBounds(-r, -r, b.width, b.height), t?.let { CoverCache.trackRounded(it, 0.5f) }, r)
        ctx.popTransform()
        ctx.popTransform()
        ctx.drawShape(b, ShapeStyle(Color.TRANSPARENT, r, 1f, Color(1f, 1f, 1f, 0.14f)))
        val hr = b.width * 0.075f
        ctx.drawShape(LayoutBounds(b.x + r - hr, b.y + r - hr, hr * 2f, hr * 2f), ShapeStyle(Color(0.06f, 0.06f, 0.08f, 0.85f), hr, 1f, Color(1f, 1f, 1f, 0.22f)))
    }

    /**
     * 上一首 / 播放 / 下一首：中心在 ([cx], [cy])，两边的按钮离中心 [gap]，播放键直径 [playSize]。
     * 胶囊和正在播放页都用它（大小不一样）。点击区域固定，动画只改画出来的样子
     */
    fun drawTransport(cx: Float, cy: Float, gap: Float, playSize: Float) {
        val ctx = ui.ctx
        val s = playSize / 48f
        val g = max(0.9f, s)
        val bs = 32f * max(1f, s)
        val playB = LayoutBounds(cx - playSize / 2f, cy - playSize / 2f, playSize, playSize)
        val prevB = LayoutBounds(cx - gap - bs / 2f, cy - bs / 2f, bs, bs)
        val nextB = LayoutBounds(cx + gap - bs / 2f, cy - bs / 2f, bs, bs)
        val kPrev = button(prevB, prevA) * g
        val kPlay = drawPlayDisc(playB) * g
        val kNext = button(nextB, nextA) * g
        // 播放 ↔ 暂停：两个图标交叉淡入淡出，暂停的两道竖条从中间长出来，三角形收小淡出
        val p = playMorph.tick(if (MusicPlayer.shownState == MusicPlayer.State.PLAYING) 1f else 0f).coerceIn(0f, 1f)
        if (p > 0.01f) {
            ctx.pushOpacity(p)
            val bh = 16f * kPlay * (0.55f + 0.45f * p)
            ui.card(LayoutBounds(cx - 6f * kPlay, cy - bh / 2f, 4f * kPlay, bh), Theme.TEXT_PRIMARY, 1.5f)
            ui.card(LayoutBounds(cx + 2f * kPlay, cy - bh / 2f, 4f * kPlay, bh), Theme.TEXT_PRIMARY, 1.5f)
            ctx.popOpacity()
        }
        if (p < 0.99f) {
            ctx.pushOpacity(1f - p)
            ui.icon("▶", cx + 1.5f * kPlay, cy, 18f * kPlay * (1f - 0.35f * p), Theme.TEXT_PRIMARY)
            ctx.popOpacity()
        }
        // ⏮ = 竖条 + ◀，⏭ = ▶ + 竖条（围绕按钮中心缩放）；组合的中心比按钮中心偏 1.25，挪回来
        val pc = prevB.x + prevB.width / 2f - 1.25f * kPrev
        ui.card(LayoutBounds(pc - 6f * kPrev, cy - 5.5f * kPrev, 2.2f * kPrev, 11f * kPrev), Theme.TEXT_PRIMARY, 1f)
        ui.icon("◀", pc + 2.5f * kPrev, cy, 12f * kPrev, Theme.TEXT_PRIMARY)
        val nc = nextB.x + nextB.width / 2f + 1.25f * kNext
        ui.icon("▶", nc - 2.5f * kNext, cy, 12f * kNext, Theme.TEXT_PRIMARY)
        ui.card(LayoutBounds(nc + 3.8f * kNext, cy - 5.5f * kNext, 2.2f * kNext, 11f * kNext), Theme.TEXT_PRIMARY, 1f)
        ui.hits += prevB to { prevA.press.v -= 7f; MusicPlayer.prev() }
        ui.hits += playB to { playA.press.v -= 7f; MusicPlayer.togglePause() }
        ui.hits += nextB to { nextA.press.v -= 7f; MusicPlayer.next() }
    }

    /**
     * 播放模式按钮，图标用线条画：顺序 = 两条平行的右箭头，单曲循环 = 圆圈箭头里一个 1，随机 = 两条交叉的箭头。
     * 不是顺序时图标是红色
     */
    fun drawModeButton(b: LayoutBounds, cy: Float, a: Anim = modeA) {
        val k = button(b, a)
        val shuffle = MusicPlayer.shuffle
        val one = MusicPlayer.repeatOne
        val o = a.on.tick(if (shuffle || one) 1f else 0f).coerceIn(0f, 1f)
        val c = mixColor(Theme.TEXT_PRIMARY, RED, o)
        val mx = b.x + b.width / 2f
        // 和上一首 / 下一首的竖条一样粗：着色器的抗锯齿往里淡出 1 像素，太细会整条发虚
        val t = 2.2f * k
        when {
            one -> {
                // 带缺口的圆弧：从右侧稍下方开始顺时针绕到顶部偏右，缺口留在右上方，箭头在终点顺着圆弧方向
                val r = 7.5f * k
                val from = 10.0
                val to = 280.0
                val steps = 9
                for (i in 0 until steps) {
                    val a1 = Math.toRadians(from + (to - from) * i / steps)
                    val a2 = Math.toRadians(from + (to - from) * (i + 1) / steps)
                    segment(mx + (Math.cos(a1) * r).toFloat(), cy + (Math.sin(a1) * r).toFloat(),
                        mx + (Math.cos(a2) * r).toFloat(), cy + (Math.sin(a2) * r).toFloat(), t, c)
                }
                val end = Math.toRadians(to)
                // 顺时针方向的切线：(-sin, cos)
                val dir = Math.toDegrees(Math.atan2(Math.cos(end), -Math.sin(end))).toFloat()
                arrowHead(mx + (Math.cos(end) * r).toFloat(), cy + (Math.sin(end) * r).toFloat(), dir, 3.8f * k, t, c)
                val size = 9f * k
                ui.text("1", mx - ui.width("1", size, Theme.FONT_SEMIBOLD) / 2f, cy - size * 0.39f - 0.3f, size, c, Theme.FONT_SEMIBOLD)
            }
            shuffle -> {
                // 两条 S 形交叉的线：左右两端水平，中间斜着交叉，右端的箭头朝右
                val left = mx - 8f * k
                val bend1 = mx - 3.5f * k
                val bend2 = mx + 3f * k
                val right = mx + 7.5f * k
                val dy = 4.5f * k
                for (sign in floatArrayOf(-1f, 1f)) {
                    val y1 = cy + sign * dy
                    val y2 = cy - sign * dy
                    segment(left, y1, bend1, y1, t, c)
                    segment(bend1, y1, bend2, y2, t, c)
                    segment(bend2, y2, right, y2, t, c)
                    arrowHead(right, y2, 0f, 3.8f * k, t, c)
                }
            }
            else -> {
                // 两条平行的右箭头
                for (dy in floatArrayOf(-3.5f * k, 3.5f * k)) {
                    segment(mx - 8f * k, cy + dy, mx + 7.5f * k, cy + dy, t, c)
                    arrowHead(mx + 7.5f * k, cy + dy, 0f, 3.8f * k, t, c)
                }
            }
        }
        ui.hits += b to {
            a.press.v -= 7f
            Library.showTemporaryStatus(I18n.text(module.cyclePlayMode()), 1_500L)
        }
    }

    /**
     * 画一条从 (x1, y1) 到 (x2, y2)、粗 [thick] 的线：两头各多出半个线宽做成胶囊，
     * 再短的线段也画得出来（圆角不会超过宽度的一半），相邻线段在接缝处自然重叠成圆角
     */
    private fun segment(x1: Float, y1: Float, x2: Float, y2: Float, thick: Float, color: Color) {
        // 水平 / 竖直的线对齐到屏幕像素：界面缩放不是整数时，几条平行线会落在像素格的不同位置，
        // 有的实、有的被抗锯齿摊开，看着粗细不一样
        if (abs(y1 - y2) < 0.01f || abs(x1 - x2) < 0.01f) {
            ui.crispLine(x1, y1, x2, y2, thick, color)
            return
        }
        val len = Math.hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
        val ang = Math.toDegrees(Math.atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())).toFloat()
        val ctx = ui.ctx
        ctx.pushTranslate((x1 + x2) / 2f, (y1 + y2) / 2f, 0f)
        ctx.pushRotate(ang, 0f, 0f, 1f)
        val full = len + thick
        ui.card(LayoutBounds(-full / 2f, -thick / 2f, full, thick), color, thick / 2f)
        ctx.popTransform()
        ctx.popTransform()
    }

    /** 箭头尖在 (x, y)，朝 [degrees] 方向（0 = 向右），两边各一道 [size] 长的斜线 */
    private fun arrowHead(x: Float, y: Float, degrees: Float, size: Float, thick: Float, color: Color) {
        for (side in floatArrayOf(-1f, 1f)) {
            val a = Math.toRadians((degrees + 180f + side * 42f).toDouble())
            segment(x, y, x + (Math.cos(a) * size).toFloat(), y + (Math.sin(a) * size).toFloat(), thick, color)
        }
    }

    /**
     * 播放键：实心的强调色圆；正在播放时外面一圈一圈地往外扩散。
     * 返回当前的缩放（悬停放大、点击回弹），里面的图标按它缩放
     */
    private fun drawPlayDisc(b: LayoutBounds): Float {
        val ctx = ui.ctx
        val hover = playA.hover.tick(if (ui.hover(b)) 1f else 0f).coerceIn(0f, 1f)
        val k = 1f + playA.press.tick(0f) * 0.14f + hover * 0.06f
        if (MusicPlayer.shownState == MusicPlayer.State.PLAYING) {
            val phase = (System.nanoTime() / 1e9 % 2.8 / 2.8).toFloat()
            if (phase < 0.7f) {
                val ring = b.scaled(k * (1f + 0.4f * phase / 0.7f))
                ctx.drawShape(ring, ShapeStyle(Color.TRANSPARENT, ring.height / 2f, 1.5f, RED.copy(a = 0.7f * (1f - phase / 0.7f))))
            }
        }
        val disc = b.scaled(k)
        ctx.drawShape(disc, ShapeStyle(RED, disc.height / 2f))
        return k
    }

    /** 圆形按钮的底：悬停时渐显、跟着点击回弹；返回当前的缩放，图标按它缩放 */
    private fun button(b: LayoutBounds, a: Anim): Float {
        val h = a.hover.tick(if (ui.hover(b)) 1f else 0f).coerceIn(0f, 1f)
        val k = 1f + a.press.tick(0f) * 0.14f + h * 0.04f
        if (h > 0.01f) {
            val d = b.scaled(k)
            ui.ctx.drawShape(d, ShapeStyle(Theme.CARD_HOVER.copy(a = Theme.CARD_HOVER.a * h), d.height / 2f))
        }
        return k
    }

    /** 小喇叭图标：方块 + 喇叭口，右边一道声波；loud = 再加一道 */
    private fun speaker(x: Float, cy: Float, loud: Boolean, color: Color) {
        ui.card(LayoutBounds(x, cy - 2.5f, 3.5f, 5f), color, 1f)
        ui.card(LayoutBounds(x + 3f, cy - 5f, 3.5f, 10f), color, 1.2f)
        ui.card(LayoutBounds(x + 8.5f, cy - 2.5f, 1.4f, 5f), color, 0.7f)
        if (loud) ui.card(LayoutBounds(x + 11.5f, cy - 4.5f, 1.4f, 9f), color, 0.7f)
    }

    /** 点在进度条 / 弹出的音量条上就处理掉，返回 true；按在进度条 / 音量条上开始拖动 */
    fun mouseDown(mx: Int, my: Int): Boolean {
        if (tune.mouseDown(mx, my)) return true
        if (eq.mouseDown(mx, my)) return true
        if (add.mouseDown(mx, my)) return true
        if (quality.mouseDown(mx, my)) return true
        if (progRect.expand(0f, 6f).contains(mx, my)) {
            if (MusicPlayer.shownDurationMs > 0) {
                seeking = true
                seekFraction = fractionAt(mx)
            }
            return true
        }
        if (volPop.width > 0f && volPop.contains(mx, my)) {
            if (volTrack.expand(14f, 10f).contains(mx, my)) {
                setVolumeAt(my)
                volDragging = true
            }
            return true
        }
        return false
    }

    /** 按住拖动：拖进度条时跟着鼠标走（拖出条外也算），否则拖音量 */
    fun mouseDrag(mx: Int, my: Int) {
        if (tune.dragging) {
            tune.mouseDrag(mx)
            return
        }
        if (eq.dragging) {
            eq.mouseDrag(my)
            return
        }
        if (seeking) {
            seekFraction = fractionAt(mx)
            return
        }
        // 拖出音量条外也跟着走（上下夹在两头），别处开始的拖动经过这里不算
        if (volDragging) setVolumeAt(my)
    }

    /** 松开鼠标：拖进度条的话现在才跳过去 */
    fun mouseUp() {
        tune.mouseUp()
        eq.mouseUp()
        volDragging = false
        if (!seeking) return
        seeking = false
        val dur = MusicPlayer.shownDurationMs
        if (dur > 0) MusicPlayer.seek((seekFraction * dur).toLong())
    }

    private fun fractionAt(x: Int): Float =
        if (progRect.width <= 0f) 0f else ((x - progRect.x) / progRect.width).coerceIn(0f, 1f)

    private fun setVolumeAt(y: Int) {
        // 音量条还没画出来（高度是 0）时算出来是 NaN
        if (volTrack.height <= 0f) return
        val v = ((volTrack.bottom - y) / volTrack.height).coerceIn(0f, 1f)
        module.setVolume(v)
        MusicPlayer.volume = v
    }
}

/** 右边小按钮的间隔（按钮 32 宽） */
private const val BTN_STEP = 36f
/** 弹出的音量条的玻璃：和别的小面板一样，圆角小一点 */
