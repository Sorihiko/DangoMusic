package me.sorihiko.dango.musicui

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.i18n.I18n

import me.sorihiko.dango.music.CloudDrives
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.MusicSource
import me.sorihiko.dango.music.MusicSources
import me.sorihiko.dango.music.NeteasePlaylist
import me.sorihiko.dango.music.NeteaseTrack
import me.sorihiko.dango.music.Spectrum
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShadowStyle
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.ui.Vec2
import me.sorihiko.dango.utils.Color

import java.util.Calendar
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 主页：只有一个"播放台"，直接摆在窗口的玻璃上，上下居中：
 *   一行小小的状态字 → 很大的歌手名 → 中间一块空地 → 歌名 → 波形进度胶囊（时间在正中间，能点能拖）
 *   → 播放模式 / 上一首 / 半透明的大播放键 / 下一首 / 队列
 *   中间那块空地放封面（后面一团从封面取色的光），点封面展开正在播放页
 * 没有歌在放时，换成问候语、四张封面拼的方块和一个"播放我喜欢的"按钮。
 * 背景是漂浮的字和正在唱的歌词（见 [HomeBackdrop]），垫在播放台下面、不跟着滚动。
 * 主页不显示底部胶囊（功能和播放台重复）；窗口太矮放不下时可以滚动。
 */
internal class HomePage(private val screen: MusicScreen, private val bar: PlayerBar) {
    private val ui = screen.ui

    /** 本帧画了主页的区域（滚轮用），没画就是空的 */
    var area = LayoutBounds()
    private var clip = LayoutBounds()

    // 平滑滚动（逻辑像素）
    private var target = 0f
    private var pos = 0f
    private var maxScroll = 0f

    /** 每个可点的块自己的悬停动画（按名字记） */
    private val hovers = HashMap<String, Spring>()
    private val beat = Spring(260f, 20f)
    private val coverPress = Spring(420f, 16f)
    private val playPress = Spring(420f, 13f)
    private val playMorph = Spring(320f, 26f)

    // 封面后面那团光：只在放歌时往前走
    private var auraTime = 0f
    private var auraNanos = 0L
    private var energy = 0f
    private val bandsNow = FloatArray(Spectrum.BANDS)
    /** 这一帧 [bandsNow] 里是不是真的频谱（没在放、刚拖了进度时没有） */
    private var bandsLive = false

    // 进度胶囊里的波浪：每根细条现在多高（0..1，弹簧一样追着目标走），波往前走到哪了
    private val waveH = FloatArray(SEEK_BARS) { 0.14f }
    private var wavePhase = 0f

    // 进度胶囊：按住拖动，松开才真正跳过去
    private var seekRect = LayoutBounds()
    private var seeking = false
    private var seekFraction = 0f
    /** 进度胶囊这一帧登记的点击区域：点击时最上面的区域就是它，才开始拖（没画就是 null） */
    var seekHit: LayoutBounds? = null
        private set

    /** 播放台上的播放模式按钮自己的动画（底部胶囊上也有一个，同一帧里各算各的） */
    private val modeAnim = PlayerBar.Anim()

    private val backdrop = HomeBackdrop(ui)

    /** 本帧播放台上封面的位置（没画就是 null）：正在播放页从这里展开 */
    var coverRect: LayoutBounds? = null
        private set

    /** 没有歌时点了"播放我喜欢的"，但歌单还没读到：读到了就放（离开主页或别的歌先放起来就作废） */
    private var pendingPlay = 0L
    /** 上一次画主页的时间：隔了好一阵才又画，说明中间离开过主页 */
    private var drawnAt = 0L

    fun tick() {
        pos = ui.approach(pos, target, 70f)
    }

    fun resetScroll() {
        target = 0f
        pos = 0f
        pendingPlay = 0L
    }

    fun scroll(wheel: Int) {
        target = (target + (if (wheel > 0) -110f else 110f)).coerceIn(0f, maxScroll)
    }

    private fun hot(key: String, b: LayoutBounds): Float =
        hovers.getOrPut(key) { Spring(300f, 26f) }.tick(if (ui.hover(b) && area.contains(ui.mx, ui.my)) 1f else 0f).coerceIn(0f, 1f)

    /** 登记点击区域：只算露在页面里的那一部分；返回登记的区域（整个看不见时是 null） */
    private fun hit(b: LayoutBounds, action: () -> Unit): LayoutBounds? {
        val v = b.intersect(area)
        if (v.width <= 1f || v.height <= 1f) return null
        ui.hits += v to action
        return v
    }

    private fun centered(s: String, cx: Float, y: Float, size: Float, color: Color, font: String = Theme.FONT_REGULAR) =
        ui.text(s, cx - ui.width(s, size, font) / 2f, y, size, color, font)

    private fun greeting(): String {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return I18n.text(when {
            h < 5 -> "Up late"
            h < 12 -> "Good morning"
            h < 18 -> "Good afternoon"
            else -> "Good evening"
        })
    }

    // ---------------------------------------------------------------- 整页

    /** [fullH]：不扣掉底部提示的高度，播放台按它定大小、上下居中（提示出现时版式不跳） */
    fun draw(page: LayoutBounds, fullH: Float = page.height) {
        area = page
        seekRect = LayoutBounds()
        seekHit = null
        coverRect = null
        val w = page.width
        val cloudId = CloudDrives.id(MusicSources.selected)
        val liked = Library.playlists.firstOrNull { it.owned && it.id != cloudId }   // 第一个自己的歌单就是"我喜欢的音乐"
        val t = MusicPlayer.shownTrack
        val playing = MusicPlayer.shownState == MusicPlayer.State.PLAYING

        // 点了"播放我喜欢的"之后歌单读到了：开始放。
        // 中间离开过主页（上一帧没画主页）、或者别的歌已经放起来了，就不放了，免得把正在听的换掉
        val now = System.currentTimeMillis()
        if (now - drawnAt > 500L || t != null) pendingPlay = 0L
        drawnAt = now
        if (pendingPlay != 0L) {
            val tracks = Library.tracks(pendingPlay)
            if (tracks != null) {
                if (tracks.isNotEmpty()) MusicPlayer.playQueue(tracks, if (MusicPlayer.shuffle) tracks.indices.random() else 0, null)
                pendingPlay = 0L
            } else if (!Library.loadingTracks(pendingPlay)) pendingPlay = 0L
        }

        // 封面（没歌时是四张封面拼的方块）按剩下的高度放大：其余部分的高度是固定的。
        // 放歌时的封面封顶小一些（210），给两边的歌词多留点地方；四张封面拼的方块还是最大 320
        val cx = page.x + w / 2f
        val artistSize = (w * 0.036f).coerceIn(30f, 46f)
        val head = 22f + artistSize * 1.2f + (if (t == null) 0f else ARTIST_LINE) + 20f
        val rest = if (t == null) 30f + 54f + 16f else 20f + (if (deckCanLike(t)) LIKE_ROW else 0f) + SEEK_H + 16f + PLAY_S
        val room = fullH - 24f - head - rest
        val coverS = if (t == null) min(w * 0.5f, room).coerceIn(140f, 320f) else min(w * 0.3f, room).coerceIn(120f, 210f)
        val deckH = head + coverS + rest
        maxScroll = max(0f, deckH + 24f - fullH)
        target = target.coerceIn(0f, maxScroll)
        pos = pos.coerceIn(0f, maxScroll)
        val top = page.y + max(12f, (fullH - deckH) / 2f) - pos

        clip = LayoutBounds(page.x - 10f, page.y - 6f, page.width + 20f, page.height + 6f)
        // 背景的字先画出来，播放台的封面和按钮才盖得住它们。背景铺满窗口的左右和底部（内容区两边各留了 24、底下 8）
        val back = LayoutBounds(page.x - 24f, page.y - 6f, page.width + 48f, page.height + 14f)
        // 歌词避开播放台中间那一列（封面和进度胶囊里宽的那个，两边再留一点）
        val keepW = max(coverS, min(w - 8f, 480f).coerceAtLeast(200f)) + 40f
        ui.beginClip(back)
        backdrop.draw(back, t, playing, if (t == null) null else LayoutBounds(cx - keepW / 2f, back.y, keepW, back.height))
        ui.flushTextNow()
        ui.beginClip(clip)
        ui.headerAnim {
            if (t == null) drawIdle(cx, top, w, artistSize, coverS, liked)
            else drawDeck(cx, top, w, artistSize, coverS, t, playing)
        }
        ui.endClip()
    }

    // ---------------------------------------------------------------- 中间：播放台

    /** 圆按钮的皮：深色半透明的圆 + 一圈细边（像烟色玻璃）；返回悬停程度 */
    private fun roundSkin(key: String, b: LayoutBounds, on: Boolean = false): Float {
        val h = hot(key, b)
        ui.ctx.drawShape(b, ShapeStyle(Color(0.03f + 0.06f * h, 0.03f + 0.06f * h, 0.04f + 0.06f * h, 0.30f + 0.10f * h), b.height / 2f, 1f,
            if (on) RED.copy(a = 0.55f) else Color(1f, 1f, 1f, 0.19f + 0.10f * h)))
        return h
    }

    /** 播放台上能不能点红心（排版算高度和画按钮都用它，两边要一致） */
    private fun deckCanLike(t: NeteaseTrack): Boolean = MusicPlayer.libraryActions(t) && MusicSources.api(t.source).canLike

    private fun drawDeck(cx: Float, top: Float, colW: Float, artistSize: Float, coverS: Float, t: NeteaseTrack, playing: Boolean) {
        val ctx = ui.ctx
        var y = top
        val maxW = min(colW, 640f)

        // 状态字 + 很大的歌名，下面一行小一点的歌手（点歌手去歌手页）
        centered(I18n.text(if (playing) "NOW PLAYING" else "PAUSED"), cx, y, 12f, Color(1f, 1f, 1f, 0.6f), Theme.FONT_SEMIBOLD)
        y += 22f
        val title = ui.trim(t.name.ifEmpty { "-" }, maxW, artistSize, Theme.FONT_MEDIUM)
        centered(title, cx + 1f, y + 3f, artistSize, Color(0f, 0f, 0f, 0.35f), Theme.FONT_MEDIUM)
        centered(title, cx, y, artistSize, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
        y += artistSize * 1.2f + 4f
        val artist = ui.trim(t.artists.joinToString(", ").ifEmpty { "-" }, maxW, ARTIST_SIZE, Theme.FONT_MEDIUM)
        val aw = ui.width(artist, ARTIST_SIZE, Theme.FONT_MEDIUM)
        val ab = LayoutBounds(cx - aw / 2f, y, aw, ARTIST_SIZE * 1.35f)
        val canOpen = t.artists.isNotEmpty() && t.source == MusicSources.selected && MusicSources.api(t.source).hasArtists
        val ah = if (canOpen) hot("deck:artist", ab) else 0f
        ui.text(artist, ab.x, y + 1f, ARTIST_SIZE, mixColor(Theme.TEXT_SECONDARY, RED, ah), Theme.FONT_MEDIUM)
        if (canOpen) hit(ab) { screen.openArtist(ArtistRef(t.source, t.artistIds.firstOrNull().orEmpty(), t.artists.first())) }
        y += ARTIST_SIZE * 1.35f + 20f

        // 封面：后面一团光，点它展开正在播放页（按下去缩一点）
        val box = LayoutBounds(cx - coverS / 2f, y, coverS, coverS)
        coverRect = box
        drawAura(box, playing)
        val ch = hot("deck:cover", box)
        val cover = box.scaled(1f + coverPress.tick(0f) * 0.04f + 0.012f * ch)
        ctx.drawShape(cover.expand(-10f, -10f), ShapeStyle(Color.TRANSPARENT, 16f, shadow = ShadowStyle(Color(0f, 0f, 0f, 0.55f), 34f, Vec2(0f, -16f))))
        ui.drawCover(cover, CoverCache.trackRoundedLarge(t, 0.08f) ?: CoverCache.trackRounded(t, 0.08f), coverS * 0.08f)
        ctx.drawShape(cover, ShapeStyle(Color.TRANSPARENT, coverS * 0.08f, 1f, Color(1f, 1f, 1f, 0.08f + 0.10f * ch)))
        hit(box) {
            coverPress.v -= 5f
            screen.openNowPlaying()
        }
        y += coverS + 20f

        // 封面下面居中一个红心小圆按钮（音源不支持红心就没有这一行）
        if (deckCanLike(t)) {
            val small = 28f
            Library.ensureLiked(t)
            val lb = LayoutBounds(cx - small / 2f, y, small, small)
            val liked = Library.isLiked(t)
            roundSkin("deck:like", lb, liked)
            ui.icon("♥", lb.x + small / 2f, lb.y + small / 2f, 12f, if (liked) RED else Color(1f, 1f, 1f, 0.9f))
            hit(lb) { Library.toggleLike(t) }
            y += LIKE_ROW
        }

        // 波形进度胶囊
        val seekW = min(colW - 8f, 480f).coerceAtLeast(200f)
        drawSeek(LayoutBounds(cx - seekW / 2f, y, seekW, SEEK_H))
        y += SEEK_H + 16f

        // 播放模式 / 上一首 / 播放 / 下一首 / 队列：大小错开（小 - 中 - 大 - 中 - 小）
        val cy = y + PLAY_S / 2f
        val side = 44f
        val gap = 20f
        val prevB = LayoutBounds(cx - PLAY_S / 2f - gap - side, cy - side / 2f, side, side)
        val nextB = LayoutBounds(cx + PLAY_S / 2f + gap, cy - side / 2f, side, side)
        bar.drawModeButton(LayoutBounds(prevB.x - gap - 32f, cy - 16f, 32f, 32f), cy, modeAnim)
        roundSkin("deck:prev", prevB)
        ui.card(LayoutBounds(prevB.x + side / 2f - 7.5f, cy - 6f, 2.4f, 12f), Theme.TEXT_PRIMARY, 1.2f)
        ui.icon("◀", prevB.x + side / 2f + 1.5f, cy, 13f, Theme.TEXT_PRIMARY)
        hit(prevB) { MusicPlayer.prev() }
        roundSkin("deck:next", nextB)
        ui.icon("▶", nextB.x + side / 2f - 1.5f, cy, 13f, Theme.TEXT_PRIMARY)
        ui.card(LayoutBounds(nextB.x + side / 2f + 5.1f, cy - 6f, 2.4f, 12f), Theme.TEXT_PRIMARY, 1.2f)
        hit(nextB) { MusicPlayer.next() }

        // 播放键：一块半透明的白，不是强调色
        val pb0 = LayoutBounds(cx - PLAY_S / 2f, cy - PLAY_S / 2f, PLAY_S, PLAY_S)
        val ph = hot("deck:play", pb0)
        val pb = pb0.scaled(1f + playPress.tick(0f) * 0.12f + 0.04f * ph)
        ctx.drawShape(pb, ShapeStyle(Color(1f, 1f, 1f, 0.13f + 0.07f * ph), pb.height / 2f, 1f, Color(1f, 1f, 1f, 0.26f + 0.14f * ph)))
        val m = playMorph.tick(if (playing) 1f else 0f).coerceIn(0f, 1f)
        if (m > 0.01f) {
            ctx.pushOpacity(m)
            val bh = 20f * (0.55f + 0.45f * m)
            ui.card(LayoutBounds(cx - 7.5f, cy - bh / 2f, 5f, bh), Theme.TEXT_PRIMARY, 1.8f)
            ui.card(LayoutBounds(cx + 2.5f, cy - bh / 2f, 5f, bh), Theme.TEXT_PRIMARY, 1.8f)
            ctx.popOpacity()
        }
        if (m < 0.99f) {
            ctx.pushOpacity(1f - m)
            ui.icon("▶", cx + 2f, cy, 22f * (1f - 0.35f * m), Theme.TEXT_PRIMARY)
            ctx.popOpacity()
        }
        hit(pb0) {
            playPress.v -= 6f
            MusicPlayer.togglePause()
        }

        val qb = LayoutBounds(nextB.right + gap, cy - 16f, 32f, 32f)
        val qh = hot("deck:queue", qb)
        if (qh > 0.01f) ui.card(qb, Color(1f, 1f, 1f, 0.09f * qh), 16f)
        ui.icon("≡", qb.x + 16f, cy, 14f, Color(1f, 1f, 1f, 0.9f))
        hit(qb) { screen.go(Page.QUEUE) }
    }

    /**
     * 封面后面的光：两团从封面取色的柔光打底，上面三片慢慢绕着封面游走的光瓣。
     * 只在放歌时动（暂停就停在那一帧），低音和鼓点让它们往外鼓、亮一下
     */
    private fun drawAura(cover: LayoutBounds, playing: Boolean) {
        val ctx = ui.ctx
        val now = System.nanoTime()
        val dt = if (auraNanos == 0L) 0f else ((now - auraNanos) / 1e9f).coerceIn(0f, 0.1f)
        auraNanos = now
        val live = playing && !MusicPlayer.external
        if (playing) auraTime += dt
        val pulse = beat.tick(if (live) MusicPlayer.beatPulse(MusicPlayer.positionMs) else 0f).coerceIn(0f, 1.2f)
        var level = 0f
        bandsLive = live && Spectrum.at(MusicPlayer.positionMs, bandsNow)
        if (bandsLive) {
            for (i in 0 until 8) level += bandsNow[i]
            level /= 8f
        }
        energy += (level - energy) * (1f - exp(-ui.frameDt / (if (level > energy) 45f else 140f)))

        val s = cover.width
        val cx = cover.x + s / 2f
        val cy = cover.y + s / 2f
        val a = RED
        val b = Accent.second
        fun blob(x: Float, y: Float, r: Float, c: Color, alpha: Float) {
            ctx.drawShape(LayoutBounds(x - r * 0.4f, y - r * 0.4f, r * 0.8f, r * 0.8f),
                ShapeStyle(Color.TRANSPARENT, r * 0.4f, shadow = ShadowStyle(c.copy(a = alpha.coerceIn(0f, 1f)), r * 0.9f, Vec2(0f, 0f))))
        }
        blob(cx, cy, s * 0.62f, a, 0.42f)
        blob(cx + s * 0.08f, cy + s * 0.08f, s * 0.5f, b, 0.30f)
        val pump = 1f + energy * 0.22f + pulse * 0.16f
        for (i in 0 until 3) {
            val ang = auraTime * (0.27f + i * 0.05f) + i * 2.094f
            val dist = s * (0.44f + 0.07f * sin(auraTime * 0.43f + i * 1.7f)) * pump
            val r = s * 0.30f * (1f + 0.065f * sin(auraTime * 0.31f + i))
            blob(cx + cos(ang) * dist * 1.25f, cy + sin(ang) * dist * 0.8f, r, if (i % 2 == 0) a else b, 0.26f + 0.16f * energy + 0.18f * pulse)
        }
    }

    /**
     * 进度胶囊：里面一排细条是一道会动的波浪，放过的部分染上强调色、垫一层淡淡的同色，时间写在正中间的小牌子上。
     * 没有游标：点哪跳到哪，按住能拖。要在 [drawAura] 之后画（用它这一帧取的频谱、低音和鼓点）
     */
    private fun drawSeek(b: LayoutBounds) {
        val ctx = ui.ctx
        seekRect = b
        val h = hot("deck:seek", b)
        val r = b.height / 2f
        ctx.drawShape(b, ShapeStyle(Color(0.03f, 0.03f, 0.04f, 0.30f), r, 1f, Color(1f, 1f, 1f, 0.19f + 0.08f * h)))
        val dur = MusicPlayer.shownDurationMs
        val posMs = MusicPlayer.shownPositionMs
        val f = if (seeking) seekFraction else if (dur > 0) (posMs.toFloat() / dur).coerceIn(0f, 1f) else 0f

        // 波浪：一道往右走的波，上面再叠一道慢慢涨落的；放歌时低音把整道波抬高、鼓点让它跳一下，
        // 每根条再跟着它那一段频率（左低右高）的响度动；进度那一点附近鼓起一点。
        // 暂停 / 没有频谱时波慢下来、压得很低，像在轻轻呼吸
        val n = SEEK_BARS
        val inner = b.width - 40f
        val maxH = b.height - 16f
        val cy = b.y + b.height / 2f
        val playing = MusicPlayer.shownState == MusicPlayer.State.PLAYING
        wavePhase += ui.frameDt / 1000f * (if (playing) 1f else 0.3f)
        val amp = if (bandsLive) 0.22f + 0.5f * energy + 0.3f * beat.x.coerceIn(0f, 1.2f) else 0.1f
        val head = 20f + inner * f
        for (i in 0 until n) {
            val roll = sin(i * 0.30f - wavePhase * 3.1f) * 0.5f + 0.5f
            val swell = 0.55f + 0.45f * sin(i * 0.085f + wavePhase * 0.8f)
            var target = 0.14f + amp * roll * swell
            if (bandsLive) target += 0.28f * bandsNow[min(Spectrum.BANDS - 1, i * Spectrum.BANDS / n)]
            val d = (20f + inner * i / (n - 1) - head) / 22f
            target = (target + 0.18f * exp(-d * d)).coerceIn(0.1f, 1f)
            // 往上快、往下慢，像音量表
            waveH[i] += (target - waveH[i]) * (1f - exp(-ui.frameDt / (if (target > waveH[i]) 50f else 160f)))
        }
        fun bars(color: Color) {
            for (i in 0 until n) {
                val bh = max(3f, maxH * waveH[i])
                val bx = b.x + 20f + inner * i / (n - 1) - 1f
                ui.card(LayoutBounds(bx, cy - bh / 2f, 2f, bh), color, 1f)
            }
        }
        bars(Color(1f, 1f, 1f, 0.30f))
        if (f > 0.001f) {
            // 放过的部分：只画到进度那里为止（裁剪不能套着用，画完换回整页的裁剪）
            // 波形两头各留了 20：进度按波形那一段算，放完了才盖满整个胶囊
            val fw = if (f >= 0.999f) b.width else 20f + inner * f
            ui.beginClip(LayoutBounds(b.x, b.y, fw, b.height).intersect(clip))
            ctx.drawShape(b, ShapeStyle(RED.copy(a = 0.26f), r))
            bars(RED)
            ui.beginClip(clip)
        }

        // 正中间的时间牌
        val left = fmtTime(if (seeking && dur > 0) (seekFraction * dur).toLong() else posMs)
        val right = " / " + fmtTime(dur)
        val lw = ui.width(left, 15f, Theme.FONT_MEDIUM)
        val rw = ui.width(right, 15f, Theme.FONT_MEDIUM)
        val chip = LayoutBounds(b.x + (b.width - lw - rw - 20f) / 2f, cy - 13f, lw + rw + 20f, 26f)
        ctx.drawShape(chip, ShapeStyle(Color(0.03f, 0.03f, 0.04f, 0.80f), 9f, 1f, Color(1f, 1f, 1f, 0.19f)))
        ui.text(left, chip.x + 10f, cy - 15f * 0.39f - 0.5f, 15f, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
        ui.text(right, chip.x + 10f + lw, cy - 15f * 0.39f - 0.5f, 15f, Color(1f, 1f, 1f, 0.5f), Theme.FONT_MEDIUM)
        // 胶囊本身也是一块点击区域（真正的拖动在 mouseDown 里），不然点它会点到下面去
        seekHit = hit(b) {}
    }

    /** 没有歌在放：问候语、四张封面拼的方块、一个"开始听"的大按钮 */
    private fun drawIdle(cx: Float, top: Float, colW: Float, artistSize: Float, coverS: Float, liked: NeteasePlaylist?) {
        val ctx = ui.ctx
        var y = top
        // 问候的是玩家自己：用游戏里的名字，不是音乐平台账号的昵称
        val nick = try { DangoClient.platform.playerName } catch (_: Exception) { "" }
        centered(I18n.text("Pick something to play"), cx, y, 12f, Color(1f, 1f, 1f, 0.6f), Theme.FONT_SEMIBOLD)
        y += 22f
        val hello = ui.trim(greeting() + (if (nick.isNotEmpty()) I18n.text(", ") + nick else ""), min(colW, 640f), artistSize, Theme.FONT_MEDIUM)
        centered(hello, cx + 1f, y + 3f, artistSize, Color(0f, 0f, 0f, 0.35f), Theme.FONT_MEDIUM)
        centered(hello, cx, y, artistSize, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
        y += artistSize * 1.2f + 20f

        // 四张封面：推荐歌单的前四张（没有就用自己的歌单）
        val box = LayoutBounds(cx - coverS / 2f, y, coverS, coverS)
        drawAura(box, false)
        ctx.drawShape(box.expand(-10f, -10f), ShapeStyle(Color.TRANSPARENT, 16f, shadow = ShadowStyle(Color(0f, 0f, 0f, 0.5f), 34f, Vec2(0f, -16f))))
        ctx.drawShape(box, ShapeStyle(Color(1f, 1f, 1f, 0.05f), 20f, 1f, Color(1f, 1f, 1f, 0.10f)))
        val four = (Library.recommend.orEmpty() + Library.playlists).filter { it.coverUrl.isNotEmpty() }.take(4)
        val tile = (coverS - 18f) / 2f
        for (i in 0 until 4) {
            val tb = LayoutBounds(box.x + 6f + (i % 2) * (tile + 6f), box.y + 6f + (i / 2) * (tile + 6f), tile, tile)
            val p = four.getOrNull(i)
            ui.drawCover(tb, p?.let { CoverCache.playlistRoundedLarge(it, 0.12f) }, 14f)
            if (p != null) hit(tb) { screen.openPlaylist(p, Page.HOME) }
        }
        y += coverS + 30f

        // 开始听：有"我喜欢的音乐"就直接放它，没有就去推荐页
        val label = I18n.text(if (liked != null) "Play liked songs" else "Browse recommendations")
        val pw = ui.width(label, 15f, Theme.FONT_SEMIBOLD) + 54f + 28f
        val pb = LayoutBounds(cx - pw / 2f, y, pw, 54f)
        val h = hot("idle:start", pb)
        ctx.drawShape(pb, ShapeStyle(Color(1f, 1f, 1f, 0.13f + 0.07f * h), 27f, 1f, Color(1f, 1f, 1f, 0.26f + 0.14f * h)))
        val disc = LayoutBounds(pb.x + 7f, pb.y + 7f, 40f, 40f)
        ui.card(disc, Color(1f, 1f, 1f, 0.94f), 20f)
        ui.icon("▶", disc.x + 21.5f, disc.y + 20f, 15f, Color(0.07f, 0.07f, 0.09f, 1f))
        ui.text(label, disc.right + 12f, pb.y + 27f - 15f * 0.39f - 0.5f, 15f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        if (pendingPlay != 0L) ui.progressBar(LayoutBounds(pb.x + 24f, pb.bottom + 10f, pb.width - 48f, 3f), null)
        hit(pb) {
            if (liked == null) screen.go(Page.RECOMMEND)
            else {
                pendingPlay = liked.id
                Library.loadTracks(liked.id)
            }
        }
    }

    // ---------------------------------------------------------------- 鼠标

    /** 按在进度胶囊上开始拖，返回 true */
    fun mouseDown(mx: Int, my: Int): Boolean {
        if (seekRect.width <= 0f || !seekRect.contains(mx, my) || !area.contains(mx, my)) return false
        if (MusicPlayer.shownDurationMs > 0) {
            seeking = true
            seekFraction = fractionAt(mx)
        }
        return true
    }

    fun mouseDrag(mx: Int) {
        if (seeking) seekFraction = fractionAt(mx)
    }

    /** 松开鼠标：拖进度的话现在才跳过去 */
    fun mouseUp() {
        if (!seeking) return
        seeking = false
        val dur = MusicPlayer.shownDurationMs
        if (dur > 0) MusicPlayer.seek((seekFraction * dur).toLong())
    }

    private fun fractionAt(x: Int): Float =
        if (seekRect.width <= 40f) 0f else ((x - seekRect.x - 20f) / (seekRect.width - 40f)).coerceIn(0f, 1f)
}

/** 进度胶囊和播放键的大小 */
private const val SEEK_H = 56f
private const val PLAY_S = 64f
/** 大字歌名下面那行歌手的字号，和这一行占的高度（含跟歌名之间的空） */
private const val ARTIST_SIZE = 17f
private const val ARTIST_LINE = 4f + ARTIST_SIZE * 1.35f
/** 封面下面红心那一行（圆按钮 + 下面的空），不能点红心的音源没有这一行 */
private const val LIKE_ROW = 28f + 14f
/** 进度胶囊里有几根细条 */
private const val SEEK_BARS = 64
