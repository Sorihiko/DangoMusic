package me.sorihiko.dango.musicui

import me.sorihiko.dango.i18n.I18n

import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.music.CloudDrives
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.MusicSource
import me.sorihiko.dango.music.MusicSources
import me.sorihiko.dango.music.NativeAccounts
import me.sorihiko.dango.music.NeteaseApi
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
 * 主页：一个居中的"播放台"，版式参考 SoundCloud-Desktop 的主页。没有大卡片，直接摆在窗口的玻璃上：
 *   中间：一行小小的状态字 → 很大的歌手名 → 封面（后面一团从封面取色的光，放歌时慢慢游动、跟着鼓点亮）
 *         → 歌名 → 波形进度胶囊（时间在正中间，能点能拖）→ 播放模式 / 上一首 / 半透明的大播放键 / 下一首 / 队列
 *   左边（够宽才有）：自己的歌单 + 正在唱的这一句歌词（大字，逐字点亮）
 *   右边（够宽才有）：接下来要放的三首 + 快捷入口 + 下一句歌词
 *   下面：一条横向的封面架（推荐 / 你的歌单 / 排行榜）
 * 没有歌在放时，中间换成问候语、四张封面拼的方块和一个"开始听"的按钮。
 * 整页可以滚动，滚到底部时从胶囊后面经过。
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
    private val lyricFade = Spring(160f, 24f, 1f)
    private var lyricIndex = -2
    private var lyricKey = ""

    // 封面后面那团光：只在放歌时往前走
    private var auraTime = 0f
    private var auraNanos = 0L
    private var energy = 0f
    private val bandsNow = FloatArray(Spectrum.BANDS)

    // 进度胶囊：按住拖动，松开才真正跳过去
    private var seekRect = LayoutBounds()
    private var seeking = false
    private var seekFraction = 0f
    /** 进度胶囊这一帧登记的点击区域：点击时最上面的区域就是它，才开始拖（没画就是 null） */
    var seekHit: LayoutBounds? = null
        private set

    /** 播放台上的播放模式按钮自己的动画（底部胶囊上也有一个，同一帧里各算各的） */
    private val modeAnim = PlayerBar.Anim()

    // 封面架：选中的那一栏和横向滚动
    private var shelfTab = 0
    private var shelfTarget = 0f
    private var shelfPos = 0f

    /** 没有歌时点了"播放我喜欢的"，但歌单还没读到：读到了就放（离开主页或别的歌先放起来就作废） */
    private var pendingPlay = 0L
    /** 上一次画主页的时间：隔了好一阵才又画，说明中间离开过主页 */
    private var drawnAt = 0L

    fun tick() {
        pos = ui.approach(pos, target, 70f)
        shelfPos = ui.approach(shelfPos, shelfTarget, 90f)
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

    /** [fullH]：不扣掉底部提示的高度，播放台按它定大小（提示出现时版式不跳） */
    fun draw(page: LayoutBounds, fullH: Float = page.height) {
        area = page
        seekRect = LayoutBounds()
        seekHit = null
        val x = page.x
        val w = page.width
        val source = MusicSources.selected
        val cloudId = CloudDrives.id(source)
        val playlists = Library.playlists.filterNot { it.id == cloudId }
        val liked = playlists.firstOrNull { it.owned }   // 第一个自己的歌单就是"我喜欢的音乐"
        val t = MusicPlayer.shownTrack
        val playing = MusicPlayer.shownState == MusicPlayer.State.PLAYING
        val lyrics = t?.let { NowLyrics.get(it) }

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

        target = target.coerceIn(0f, maxScroll)
        pos = pos.coerceIn(0f, maxScroll)
        clip = LayoutBounds(page.x - 10f, page.y - 6f, page.width + 20f, page.height + 6f)
        ui.beginClip(clip)
        val top = page.y - pos + 4f

        // 三栏：够宽时两边各一栏，中间是播放台；窄了只留中间
        val wide = w >= 1040f
        val gapX = 30f
        val sideW = if (wide) (w * 0.24f).coerceIn(236f, 300f) else 0f
        val centerX = x + (if (wide) sideW + gapX else 0f)
        val centerW = w - (if (wide) (sideW + gapX) * 2f else 0f)
        val cx = centerX + centerW / 2f
        val visibleH = fullH - ui.bottomInset
        val artistSize = (w * 0.036f).coerceIn(30f, 46f)
        val coverS = min(centerW * 0.5f, visibleH * 0.36f).coerceIn(140f, 250f)
        val deckH = 14f + 8f + artistSize * 1.2f + 20f + coverS + 20f + 26f + 14f + SEEK_H + 16f + PLAY_S

        ui.headerAnim {
            if (t == null) drawIdle(cx, top, centerW, artistSize, coverS, liked)
            else drawDeck(cx, top, centerW, artistSize, coverS, t, playing)
        }
        if (wide) {
            val rows = if (deckH >= 500f) 5 else 4
            val leftH = 36f + rows * ROW_STEP - 8f + 16f + 64f
            ui.itemAnim(1) { drawLeft(LayoutBounds(x, top + max(0f, (deckH - leftH) / 2f), sideW, leftH), rows, playlists, liked, lyrics) }
            val rightH = 36f + 3 * ROW_STEP - 8f + 14f + 118f + 14f + 44f
            ui.itemAnim(2) { drawRight(LayoutBounds(x + w - sideW, top + max(0f, (deckH - rightH) / 2f), sideW, rightH), liked, lyrics) }
        }
        var y = top + deckH
        if (!wide && t != null) {
            // 窄窗口：歌词缩成播放台下面的两行
            y += 12f
            drawLyricStrip(cx, y, min(centerW, 560f), lyrics)
            y += 44f
        }
        y += 30f

        // 封面架
        val shelfH = drawShelf(x, y, w, playlists)
        y += shelfH
        ui.endClip()

        maxScroll = max(0f, (y + pos - page.y) + ui.bottomInset - page.height)
    }

    // ---------------------------------------------------------------- 中间：播放台

    /** 圆按钮的皮：深色半透明的圆 + 一圈细边（像烟色玻璃）；返回悬停程度 */
    private fun roundSkin(key: String, b: LayoutBounds, on: Boolean = false): Float {
        val h = hot(key, b)
        ui.ctx.drawShape(b, ShapeStyle(Color(0.03f + 0.06f * h, 0.03f + 0.06f * h, 0.04f + 0.06f * h, 0.30f + 0.10f * h), b.height / 2f, 1f,
            if (on) RED.copy(a = 0.55f) else Color(1f, 1f, 1f, 0.19f + 0.10f * h)))
        return h
    }

    private fun drawDeck(cx: Float, top: Float, colW: Float, artistSize: Float, coverS: Float, t: NeteaseTrack, playing: Boolean) {
        val ctx = ui.ctx
        var y = top
        val maxW = min(colW, 640f)

        // 状态字 + 很大的歌手名（点它去歌手页）
        centered(I18n.text(if (playing) "NOW PLAYING" else "PAUSED"), cx, y, 12f, Color(1f, 1f, 1f, 0.6f), Theme.FONT_SEMIBOLD)
        y += 22f
        val artist = ui.trim(t.artists.joinToString(", ").ifEmpty { "-" }, maxW, artistSize, Theme.FONT_MEDIUM)
        val aw = ui.width(artist, artistSize, Theme.FONT_MEDIUM)
        val ab = LayoutBounds(cx - aw / 2f, y, aw, artistSize * 1.2f)
        val canOpen = t.artists.isNotEmpty() && t.source == MusicSources.selected && MusicSources.api(t.source).hasArtists
        val ah = if (canOpen) hot("deck:artist", ab) else 0f
        ui.text(artist, ab.x + 1f, y + 3f, artistSize, Color(0f, 0f, 0f, 0.35f), Theme.FONT_MEDIUM)
        ui.text(artist, ab.x, y, artistSize, mixColor(Theme.TEXT_PRIMARY, RED, ah), Theme.FONT_MEDIUM)
        if (canOpen) hit(ab) { screen.openArtist(ArtistRef(t.source, t.artistIds.firstOrNull().orEmpty(), t.artists.first())) }
        y += artistSize * 1.2f + 20f

        // 封面：后面一团光，点它展开正在播放页（按下去缩一点）
        val box = LayoutBounds(cx - coverS / 2f, y, coverS, coverS)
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

        // 歌名，后面两个小圆按钮：红心、歌词（展开正在播放页）
        val canLike = !MusicPlayer.external && MusicSources.api(t.source).canLike
        val small = 28f
        val extras = (if (canLike) small + 6f else 0f) + small + 10f
        val title = ui.trim(t.name, maxW - extras, 20f, Theme.FONT_MEDIUM)
        val tw = ui.width(title, 20f, Theme.FONT_MEDIUM)
        var bx = cx - (tw + extras) / 2f
        ui.text(title, bx, y + 2f, 20f, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
        bx += tw + 10f
        if (canLike) {
            Library.ensureLiked(t)
            val lb = LayoutBounds(bx, y, small, small)
            val liked = Library.isLiked(t)
            roundSkin("deck:like", lb, liked)
            ui.icon("♥", lb.x + small / 2f, lb.y + small / 2f, 12f, if (liked) RED else Color(1f, 1f, 1f, 0.9f))
            hit(lb) { Library.toggleLike(t) }
            bx += small + 6f
        }
        val ob = LayoutBounds(bx, y, small, small)
        roundSkin("deck:lyrics", ob)
        ui.icon("♫", ob.x + small / 2f, ob.y + small / 2f, 12f, Color(1f, 1f, 1f, 0.9f))
        hit(ob) { screen.openNowPlaying() }
        y += 26f + 14f

        // 波形进度胶囊
        val seekW = min(colW - 8f, 480f).coerceAtLeast(200f)
        drawSeek(LayoutBounds(cx - seekW / 2f, y, seekW, SEEK_H), t)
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
        if (live && Spectrum.at(MusicPlayer.positionMs, bandsNow)) {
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
     * 进度胶囊：里面一排细条当波形，放过的部分染上强调色、垫一层淡淡的同色，时间写在正中间的小牌子上。
     * 没有游标：点哪跳到哪，按住能拖
     */
    private fun drawSeek(b: LayoutBounds, t: NeteaseTrack) {
        val ctx = ui.ctx
        seekRect = b
        val h = hot("deck:seek", b)
        val r = b.height / 2f
        ctx.drawShape(b, ShapeStyle(Color(0.03f, 0.03f, 0.04f, 0.30f), r, 1f, Color(1f, 1f, 1f, 0.19f + 0.08f * h)))
        val dur = MusicPlayer.shownDurationMs
        val posMs = MusicPlayer.shownPositionMs
        val f = if (seeking) seekFraction else if (dur > 0) (posMs.toFloat() / dur).coerceIn(0f, 1f) else 0f

        // 每首歌的波形不一样：用歌的 key 当种子
        val seed = (t.key.hashCode() and 0xFFFF) / 65535f * 6.283f
        val n = 64
        val inner = b.width - 40f
        val maxH = b.height - 16f
        val cy = b.y + b.height / 2f
        fun bars(color: Color) {
            for (i in 0 until n) {
                val p = (24f + (sin(i * 0.21f + seed) * 0.5f + 0.5f) * 34f + (sin(i * 1.7f + 1.3f + seed * 2f) * 0.5f + 0.5f) * 22f +
                    (sin(i * 0.63f + seed * 3f) * 0.5f + 0.5f) * 20f) / 100f
                val bh = max(3f, maxH * p.coerceIn(0.14f, 1f))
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
        val source = MusicSources.selected
        val nick = if (source != MusicSource.NETEASE) NativeAccounts.get(source)?.nickname.orEmpty() else if (NeteaseApi.loggedIn) NeteaseApi.nickname else ""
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

    // ---------------------------------------------------------------- 两边

    /** 列表里的一行：小封面 + 两行字 + 右边一小段字；[framed] = 带边框（"接下来"那一列） */
    private fun row(key: String, b: LayoutBounds, thumb: () -> Unit, title: String, sub: String, tail: String, framed: Boolean, current: Boolean) {
        val h = hot(key, b)
        ui.ctx.drawShape(b, ShapeStyle(Color(1f, 1f, 1f, if (current) 0.09f else 0.03f * (if (framed) 1f else h) + 0.03f * h), 13f, 1f,
            Color(1f, 1f, 1f, if (current) 0.20f else if (framed) 0.10f + 0.04f * h else 0f)))
        thumb()
        val tx = b.x + 10f + ROW_THUMB + 12f
        val tailW = if (tail.isEmpty()) 0f else ui.width(tail, 11f) + 10f
        val tw = b.right - 10f - tailW - tx
        ui.text(ui.trim(title, tw, 13f, Theme.FONT_SEMIBOLD), tx, b.y + b.height / 2f - 15f, 13f, Color(1f, 1f, 1f, 0.9f), Theme.FONT_SEMIBOLD)
        ui.text(ui.trim(sub, tw, 11.5f), tx, b.y + b.height / 2f + 3f, 11.5f, Color(1f, 1f, 1f, 0.5f))
        if (tail.isNotEmpty()) ui.text(tail, b.right - 10f - ui.width(tail, 11f), b.y + b.height / 2f - 5f, 11f, Color(1f, 1f, 1f, 0.35f))
    }

    /** 左边：自己的歌单（点了去"歌单"页），下面是正在唱的这一句 */
    private fun drawLeft(b: LayoutBounds, rows: Int, playlists: List<NeteasePlaylist>, liked: NeteasePlaylist?, lyrics: Lyrics?) {
        ui.text(I18n.text("Your playlists"), b.x, b.y, 20f, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
        var y = b.y + 36f
        if (playlists.isEmpty()) {
            val msg = if (Library.playlistsLoading) I18n.text("Loading...") else I18n.text("Log in to see your playlists")
            ui.text(ui.trim(msg, b.width, 12f), b.x + 2f, y + 4f, 12f, Color(1f, 1f, 1f, 0.4f))
        }
        for (p in playlists.take(rows)) {
            val rb = LayoutBounds(b.x, y, b.width, ROW_H)
            val heart = p === liked
            val tb = LayoutBounds(rb.x + 10f, rb.y + (ROW_H - ROW_THUMB) / 2f, ROW_THUMB, ROW_THUMB)
            row("home:pl:${p.id}", rb, {
                if (heart) {
                    ui.card(tb, RED.copy(a = 0.24f), 9f)
                    ui.icon("♥", tb.x + ROW_THUMB / 2f, tb.y + ROW_THUMB / 2f, 16f, RED)
                } else ui.drawCover(tb, if (p.coverUrl.isEmpty()) null else CoverCache.playlistRounded(p, 0.2f), 9f)
            }, p.name, if (p.trackCount > 0) I18n.format("%d songs", p.trackCount) else "", "", framed = false, current = false)
            hit(rb) { screen.openPlaylist(p, null, true) }
            y += ROW_STEP
        }
        y = b.y + 36f + rows * ROW_STEP - 8f + 16f
        drawCurrentLyric(b.x, y, b.width, lyrics)
    }

    /** 右边：接下来要放的三首、快捷入口、下一句歌词 */
    private fun drawRight(b: LayoutBounds, liked: NeteasePlaylist?, lyrics: Lyrics?) {
        ui.text(I18n.text("Up next"), b.x, b.y, 20f, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
        var y = b.y + 36f
        val queue = MusicPlayer.queue
        val from = MusicPlayer.index + 1
        // 电台按顺序往下放、不绕回；普通队列放完最后一首回到第一首
        val radio = MusicPlayer.radio != null
        val count = if (radio) min(3, queue.size - from) else min(3, queue.size - 1)
        if (MusicPlayer.external || queue.isEmpty() || count <= 0) {
            ui.text(I18n.text("The queue is empty"), b.x + 2f, y + 4f, 12f, Color(1f, 1f, 1f, 0.4f))
        } else if (MusicPlayer.shuffle && !radio) {
            // 随机播放：下一首是到时候随机挑的，列出队列里接下来的几首是错的
            ui.text(ui.trim(I18n.text("Shuffle is on"), b.width, 12f), b.x + 2f, y + 4f, 12f, Color(1f, 1f, 1f, 0.4f))
        } else {
            for (r in 0 until count) {
                val i = (from + r) % queue.size
                val t = queue[i]
                val rb = LayoutBounds(b.x, y + r * ROW_STEP, b.width, ROW_H)
                val tb = LayoutBounds(rb.x + 10f, rb.y + (ROW_H - ROW_THUMB) / 2f, ROW_THUMB, ROW_THUMB)
                row("home:next:$r", rb, { ui.drawCover(tb, CoverCache.trackRounded(t, 0.2f), 9f) }, t.name, t.artists.joinToString(" / "),
                    fmtTime(t.durationMs), framed = true, current = false)
                hit(rb) { MusicPlayer.playIndex(i) }
            }
        }
        y += 3 * ROW_STEP - 8f + 14f

        // 快捷入口：一张小卡片，里面几颗药丸
        val card = LayoutBounds(b.x, y, b.width, 118f)
        ui.ctx.drawShape(card, ShapeStyle(Color(1f, 1f, 1f, 0.025f), 14f, 1f, Color(1f, 1f, 1f, 0.09f)))
        ui.text(I18n.text("Shortcuts"), card.x + 12f, card.y + 12f, 12.5f, Color(1f, 1f, 1f, 0.8f), Theme.FONT_SEMIBOLD)
        class Chip(val key: String, val glyph: String, val label: String, val accent: Boolean, val action: () -> Unit)
        val chips = ArrayList<Chip>()
        if (liked != null) chips += Chip("liked", "♥", I18n.text("Liked songs"), true) { screen.openPlaylist(liked, null, true) }
        chips += Chip("rec", "♪", I18n.text("Recommended"), false) { screen.go(Page.RECOMMEND) }
        chips += Chip("charts", "▤", I18n.text("Charts"), false) { screen.go(Page.CHARTS) }
        chips += Chip("party", "♬", I18n.text("Listen Together"), false) { screen.go(Page.PARTY) }
        CloudDrives.entry(MusicSources.selected)?.let { c -> chips += Chip("cloud", "☁", I18n.text("Cloud drive"), false) { screen.openPlaylist(c, null, true) } }
        var px = card.x + 10f
        var py = card.y + 38f
        for (c in chips) {
            val cw = ui.width(c.label, 11.5f, Theme.FONT_MEDIUM) + 38f
            if (px + cw > card.right - 10f && px > card.x + 10f) {
                px = card.x + 10f
                py += 36f
            }
            if (py + 30f > card.bottom - 6f) break
            val cb = LayoutBounds(px, py, cw, 30f)
            val h = hot("home:chip:${c.key}", cb)
            ui.ctx.drawShape(cb, ShapeStyle(Color(1f, 1f, 1f, 0.045f + 0.045f * h), 15f, 1f, Color(1f, 1f, 1f, 0.08f + 0.08f * h)))
            ui.icon(c.glyph, cb.x + 16f, cb.y + 15f, 11f, if (c.accent) RED else Color(1f, 1f, 1f, 0.7f + 0.3f * h))
            ui.text(c.label, cb.x + 27f, cb.y + 15f - 11.5f * 0.39f - 0.5f, 11.5f, Color(1f, 1f, 1f, 0.65f + 0.35f * h), Theme.FONT_MEDIUM)
            hit(cb, c.action)
            px += cw + 6f
        }
        y += card.height + 14f

        // 下一句歌词：一条细线下面，小一号、淡一点
        val lines = lyrics?.lines
        if (!lines.isNullOrEmpty()) {
            val next = lines.getOrNull(lyrics.indexAt(MusicPlayer.shownPositionMs) + 1)
            if (next != null && next.text.isNotBlank()) {
                ui.ctx.drawShape(LayoutBounds(b.x, y, b.width, 1f), ShapeStyle(Color(1f, 1f, 1f, 0.08f)))
                ui.wrap2(next.text, b.width, 13f).forEachIndexed { i, s -> ui.text(s, b.x, y + 10f + i * 18f, 13f, Color(1f, 1f, 1f, 0.6f)) }
            }
        }
    }

    /** 正在唱的这一句：大字、最多两行，逐字歌词按唱到哪亮到哪；换句时淡入 */
    private fun drawCurrentLyric(x: Float, y: Float, w: Float, lyrics: Lyrics?) {
        val lines = lyrics?.lines ?: return
        if (lines.isEmpty()) return
        val pos = MusicPlayer.shownPositionMs
        val idx = lyrics.indexAt(pos)
        val key = MusicPlayer.shownTrack?.key.orEmpty()
        if (idx != lyricIndex || key != lyricKey) {
            lyricIndex = idx
            lyricKey = key
            lyricFade.x = 0f
            lyricFade.v = 0f
        }
        if (idx < 0) return
        val line = lines[idx]
        val a = lyricFade.tick(1f).coerceIn(0f, 1f)
        val size = 22f
        val lineH = 28f
        val rows = ui.wrap2(line.text, w, size, Theme.FONT_SEMIBOLD)
        val sung = sungChars(line, pos)
        val rowChars = max(1, rows.sumOf { it.length })
        val wordChars = max(1, line.words?.sumOf { it.text.length } ?: 1)
        var before = 0
        for ((ri, row) in rows.withIndex()) {
            val ry = y + ri * lineH + (1f - a) * 6f
            if (sung == null) {
                ui.text(row, x, ry, size, Color(1f, 1f, 1f, a), Theme.FONT_SEMIBOLD)
            } else {
                val start = wordChars * before.toFloat() / rowChars
                val len = wordChars * row.length.toFloat() / rowChars
                val fill = ((sung - start) / max(0.001f, len)).coerceIn(0f, 1f)
                ui.text(row, x, ry, size, Color(1f, 1f, 1f, a * 0.42f), Theme.FONT_SEMIBOLD)
                if (fill > 0.001f) {
                    ui.beginClip(LayoutBounds(x - 2f, ry - 6f, ui.width(row, size, Theme.FONT_SEMIBOLD) * fill + 2f, lineH + 8f).intersect(clip))
                    ui.text(row, x, ry, size, Color(1f, 1f, 1f, a), Theme.FONT_SEMIBOLD)
                    ui.beginClip(clip)
                }
            }
            before += row.length
        }
    }

    /** 窄窗口用的两行歌词：这一句（亮）、下一句（淡），居中 */
    private fun drawLyricStrip(cx: Float, y: Float, w: Float, lyrics: Lyrics?) {
        val lines = lyrics?.lines ?: return
        if (lines.isEmpty()) return
        val idx = lyrics.indexAt(MusicPlayer.shownPositionMs)
        lines.getOrNull(idx)?.let { centered(ui.trim(it.text, w, 15f, Theme.FONT_SEMIBOLD), cx, y, 15f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD) }
        lines.getOrNull(idx + 1)?.let { centered(ui.trim(it.text, w, 12f), cx, y + 22f, 12f, Color(1f, 1f, 1f, 0.4f)) }
    }

    // ---------------------------------------------------------------- 下面的封面架

    /**
     * 一排选项（推荐 / 你的歌单 / 排行榜）+ 一条横向的小封面。放不下时两头有箭头，点一下滑过去几张。
     * 返回占的高度
     */
    private fun drawShelf(x: Float, y: Float, w: Float, playlists: List<NeteasePlaylist>): Float {
        val ctx = ui.ctx
        class Tab(val label: String, val items: List<NeteasePlaylist>?, val loading: Boolean, val more: () -> Unit)
        val tabs = listOf(
            Tab(I18n.text("Recommended"), Library.recommend, Library.recommendLoading) { screen.go(Page.RECOMMEND) },
            Tab(I18n.text("Your playlists"), playlists, Library.playlistsLoading) { screen.openLibrary() },
            Tab(I18n.text("Charts"), Library.charts, Library.chartsLoading) { screen.go(Page.CHARTS) },
        )
        shelfTab = shelfTab.coerceIn(0, tabs.size - 1)
        // 排行榜还没读：马上读；上次读失败了隔 30 秒再试，不要每帧都发请求
        if (shelfTab == 2 && Library.charts == null && !Library.chartsLoading &&
            System.currentTimeMillis() - Library.chartsFailedAt > 30_000L) Library.loadCharts()

        // 选项：选中的是实心的白色药丸
        var px = x
        tabs.forEachIndexed { i, tab ->
            val pw = ui.width(tab.label, 12f, Theme.FONT_SEMIBOLD) + 26f
            val pb = LayoutBounds(px, y, pw, 30f)
            val on = i == shelfTab
            val h = hot("shelf:tab:$i", pb)
            if (on) ui.card(pb, Color(1f, 1f, 1f, 0.94f), 15f) else if (h > 0.01f) ui.card(pb, Color(1f, 1f, 1f, 0.07f * h), 15f)
            ui.text(tab.label, pb.x + 13f, pb.y + 15f - 12f * 0.39f - 0.5f, 12f,
                if (on) Color(0.07f, 0.07f, 0.09f, 1f) else Color(1f, 1f, 1f, 0.6f + 0.4f * h), Theme.FONT_SEMIBOLD)
            hit(pb) {
                if (shelfTab != i) {
                    shelfTab = i
                    shelfTarget = 0f
                    shelfPos = 0f
                }
            }
            px += pw + 6f
        }
        val tab = tabs[shelfTab]
        val more = I18n.text("See all")
        val mw = ui.width(more, 11f, Theme.FONT_SEMIBOLD) + 22f
        val mb = LayoutBounds(x + w - mw, y + 3f, mw, 24f)
        val mh = hot("shelf:more", mb)
        ui.card(mb, Color(1f, 1f, 1f, 0.05f + 0.06f * mh), 12f)
        ui.text(more, mb.x + 11f, mb.y + 12f - 11f * 0.39f - 0.5f, 11f, Color(1f, 1f, 1f, 0.6f + 0.4f * mh), Theme.FONT_SEMIBOLD)
        hit(mb, tab.more)

        // 一条封面
        val card = 100f
        val gap = 14f
        val sy = y + 44f
        val stripH = card + 40f
        val items = tab.items.orEmpty()
        val strip = LayoutBounds(x, sy - 4f, w, stripH + 8f)
        if (items.isEmpty()) {
            if (tab.loading || tab.items == null) {
                for (i in 0 until max(1, (w / (card + gap)).toInt())) ui.card(LayoutBounds(x + i * (card + gap), sy, card, card), Theme.CARD, 12f)
            } else ui.text(I18n.text("No playlists"), x + 2f, sy + 6f, 12f, Color(1f, 1f, 1f, 0.4f))
            return 44f + stripH
        }
        val total = items.size * (card + gap) - gap
        val maxX = max(0f, total - w)
        shelfTarget = shelfTarget.coerceIn(0f, maxX)
        shelfPos = shelfPos.coerceIn(0f, maxX)
        val view = strip.intersect(clip)
        // 箭头盖在封面上面，它们的点击要排在这些封面的前面
        val hitsBefore = ui.hits.size
        ui.beginClip(view)
        val first = max(0, (shelfPos / (card + gap)).toInt())
        val last = min(items.size - 1, ((shelfPos + w) / (card + gap)).toInt())
        for (i in first..last) {
            val p = items[i]
            val cb = LayoutBounds(x + i * (card + gap) - shelfPos, sy, card, card)
            val cell = LayoutBounds(cb.x, cb.y, card, stripH)
            val h = hot("shelf:${shelfTab}:${p.id}", cell)
            ui.drawCover(cb, CoverCache.playlistRounded(p, 0.12f), 12f)
            if (h > 0.01f) {
                // 鼠标移上去：封面压暗，中间一个播放的三角
                ctx.drawShape(cb, ShapeStyle(Color(0f, 0f, 0f, 0.45f * h), 12f))
                ctx.pushOpacity(h)
                ui.icon("▶", cb.x + card / 2f + 1.5f, cb.y + card / 2f, 18f, Theme.TEXT_PRIMARY)
                ctx.popOpacity()
            }
            ctx.drawShape(cb, ShapeStyle(Color.TRANSPARENT, 12f, 1f, Color(1f, 1f, 1f, 0.08f + 0.12f * h)))
            ui.wrap2(p.name, card, 11.5f).forEachIndexed { li, line -> ui.text(line, cb.x + 1f, cb.bottom + 7f + li * 14f, 11.5f, Color(1f, 1f, 1f, 0.85f)) }
            val v = cell.intersect(view).intersect(area)
            if (v.width > 1f && v.height > 1f) ui.hits += v to {
                if (shelfTab == 1) screen.openPlaylist(p, null, true) else screen.openPlaylist(p, Page.HOME)
            }
        }
        ui.beginClip(clip)

        // 两头的箭头：那一边还有东西才出现
        fun arrow(key: String, left: Boolean, shown: Boolean) {
            if (!shown) return
            val ab = LayoutBounds(if (left) x + 4f else x + w - 34f, sy + card / 2f - 15f, 30f, 30f)
            val h = hot(key, ab)
            ctx.drawShape(ab, ShapeStyle(Color(0.06f, 0.06f, 0.08f, 0.78f + 0.12f * h), 15f, 1f, Color(1f, 1f, 1f, 0.12f + 0.10f * h)))
            val ax = ab.x + 15f + (if (left) -1f else 1f)
            val d = if (left) 1f else -1f
            ui.line(ax + 2.5f * d, ab.y + 10f, ax - 2.5f * d, ab.y + 15f, 1.6f, Theme.TEXT_PRIMARY)
            ui.line(ax - 2.5f * d, ab.y + 15f, ax + 2.5f * d, ab.y + 20f, 1.6f, Theme.TEXT_PRIMARY)
            val v = ab.intersect(area)
            if (v.width > 1f && v.height > 1f) ui.hits.add(hitsBefore, v to {
                shelfTarget = (shelfTarget + (if (left) -1f else 1f) * (card + gap) * max(1, ((w / (card + gap)).toInt() - 1))).coerceIn(0f, maxX)
            })
        }
        arrow("shelf:left", true, shelfTarget > 1f)
        arrow("shelf:right", false, shelfTarget < maxX - 1f)
        return 44f + stripH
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
/** 两边列表的一行 */
private const val ROW_H = 58f
private const val ROW_STEP = 66f
private const val ROW_THUMB = 42f
