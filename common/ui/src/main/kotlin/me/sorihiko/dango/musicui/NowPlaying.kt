package me.sorihiko.dango.musicui

import me.sorihiko.dango.i18n.I18n

import me.sorihiko.dango.lyrics.LyricLine
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.MusicSources
import me.sorihiko.dango.music.NeteaseTrack
import me.sorihiko.dango.music.Spectrum
import me.sorihiko.dango.music.SystemMedia
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShadowStyle
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.ui.Vec2
import me.sorihiko.dango.utils.Color

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** 两个矩形按 [t]（0..1）插值 */
internal fun lerpRect(a: LayoutBounds, b: LayoutBounds, t: Float): LayoutBounds =
    LayoutBounds(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.width + (b.width - a.width) * t, a.height + (b.height - a.height) * t)

/**
 * 全屏的"正在播放"页：从底部的胶囊长成整个窗口，胶囊里的唱片变成大封面。
 *   背景：封面放大、慢慢转动，再经过液态玻璃模糊成流动的色块（[drawFluid]，要在重新截背景之前画）
 *   左边：大封面（跟着鼓点轻轻跳、暂停时缩小）、歌名 / 歌手、进度条、播放控制
 *   右边：滚动歌词（当前句放大变亮，逐字歌词按字点亮，换句时下面的句子依次跟上来）；没有歌词时左边居中
 *   底部：频谱
 */
internal class NowPlaying(private val screen: MusicScreen, private val bar: PlayerBar) {
    private val ui = screen.ui

    /** 是否展开（关掉播放器再打开还记得） */
    var open: Boolean
        get() = ScreenState.nowPlaying
        set(value) { ScreenState.nowPlaying = value }

    private val anim = Spring(170f, 23f, if (ScreenState.nowPlaying) 1f else 0f)

    /** 展开程度 0..1 */
    var p = if (ScreenState.nowPlaying) 1f else 0f
        private set

    private val beat = Spring(260f, 20f)
    private val coverScale = Spring(170f, 15f, 1f)
    private val lyricSplit = Spring(140f, 22f)
    private val likeOn = Spring(240f, 24f)
    private val likePress = Spring(420f, 13f)
    private val closeHover = Spring(300f, 26f)
    private val queueHover = Spring(300f, 26f)
    private val progKnob = Spring(300f, 26f)

    /** 背景流动用的时钟（秒，已经按速度缩过），见 [drawFluid] */
    private var fluidTime = 0f
    private var fluidLast = 0L

    private var progRect = LayoutBounds()
    private var seeking = false
    private var seekFraction = 0f

    private val bands = FloatArray(Spectrum.BANDS)
    private val bandsNow = FloatArray(Spectrum.BANDS)

    fun tick() {
        val v = anim.tick(if (open) 1f else 0f)
        p = if (!open && v < 0.004f) 0f else v.coerceIn(0f, 1f)
        pulseNow()
    }

    private fun pulseNow(): Float {
        val playing = MusicPlayer.shownState == MusicPlayer.State.PLAYING && !MusicPlayer.external
        return beat.tick(if (playing) MusicPlayer.beatPulse(MusicPlayer.positionMs) else 0f).coerceIn(0f, 1.2f)
    }

    // ---------------------------------------------------------------- 流动的背景

    /**
     * 在 [rect]（圆角 [radius]）里画几张放大、慢慢转动的封面。画完之后外面重新截一次背景，
     * 再在同一个位置画液态玻璃，这些封面就被模糊成流动的色块。只画在圆角里面，不会从玻璃的圆角外露出来
     */
    fun drawFluid(rect: LayoutBounds, radius: Float, alpha: Float, outer: LayoutBounds? = null) {
        val t = MusicPlayer.shownTrack ?: return
        val tex = CoverCache.track(t) ?: return
        val inset = radius * 0.3f + 1.5f
        // [outer]：外面还要再裁一层（胶囊滑出窗口时只画窗口里的部分）；裁剪不能套着用，在这里合成一个
        val inner = rect.expand(-inset, -inset)
        val clip = if (outer != null) inner.intersect(outer) else inner
        if (clip.width < 6f || clip.height < 6f || alpha < 0.01f) return
        val ctx = ui.ctx
        val pulse = beat.x.coerceIn(0f, 1.2f)
        val cx = rect.x + rect.width / 2f
        val cy = rect.y + rect.height / 2f
        val diag = sqrt(rect.width * rect.width + rect.height * rect.height)
        // 游走和转动的幅度都跟着这块的大小走，同样的转速下窗口越大、色块在屏幕上动得越快。
        // 所以转速按大小反过来缩（对角线超过 FLUID_REF_DIAG 就按比例变慢），再整体放慢一点；
        // 时间是一帧一帧累加的，展开 / 拖窗口时转速变了也不会跳
        val now = System.nanoTime()
        val dt = if (fluidLast == 0L) 0f else ((now - fluidLast) / 1e9f).coerceIn(0f, 0.1f)
        fluidLast = now
        fluidTime = (fluidTime + dt * FLUID_SPEED * min(1f, FLUID_REF_DIAG / max(diag, 1f))) % 7200f
        val time = fluidTime
        ui.beginClip(clip)
        ctx.pushOpacity(alpha)
        for (i in 0 until 3) {
            // 第一张在正中、盖住整块；另外两张绕着中心慢慢游走
            val ph = time * (0.31f + i * 0.11f) + i * 2.1f
            val ox = if (i == 0) 0f else cos(ph) * rect.width * 0.24f
            val oy = if (i == 0) 0f else sin(ph * 1.3f) * rect.height * 0.24f
            val s = diag * (1.06f - i * 0.22f) * (1f + 0.035f * pulse)
            ctx.pushTranslate(cx + ox, cy + oy, 0f)
            ctx.pushRotate(time * (5f + i * 3.5f) * (if (i % 2 == 0) 1f else -1f), 0f, 0f, 1f)
            ctx.pushOpacity(if (i == 0) 1f else 0.6f)
            ctx.drawImage(LayoutBounds(-s / 2f, -s / 2f, s, s), tex)
            ctx.popOpacity()
            ctx.popTransform()
            ctx.popTransform()
        }
        ctx.popOpacity()
        ui.endClip()
    }

    // ---------------------------------------------------------------- 绘制

    /**
     * [r] = 这一帧的大小（从胶囊 / 主页的封面长到窗口）；[discFrom] / [discAngle] = 封面从哪里长出来、转角。
     * [squareFrom] = 从主页播放台的方形封面长出来（一开始就是方的），否则从胶囊里的圆唱片
     */
    fun draw(r: LayoutBounds, discFrom: LayoutBounds, discAngle: Float, squareFrom: Boolean = false) {
        this.squareFrom = squareFrom
        val ctx = ui.ctx
        val t = MusicPlayer.shownTrack
        // 内容在长到三分之一以后才淡入
        val a = ((p - 0.35f) / 0.65f).coerceIn(0f, 1f)
        val playing = MusicPlayer.shownState == MusicPlayer.State.PLAYING
        val lyrics = t?.let { NowLyrics.get(it) }
        val hasLyrics = lyrics != null && lyrics.lines.isNotEmpty()
        val split = lyricSplit.tick(if (hasLyrics) 1f else 0f).coerceIn(0f, 1f)
        val pulse = beat.x.coerceIn(0f, 1.2f)

        // 左列：封面 + 歌名 + 进度 + 控制，作为一个整体竖直居中；高度上给底部的频谱留出一点地方
        val pad = 40f
        val leftW = r.width * (1f - 0.54f * split)
        val colCx = r.x + leftW / 2f
        val size = min(leftW - pad * 2f, r.height - 340f).coerceIn(120f, 400f)
        val blockH = size + 180f
        val top = r.y + max(58f, (r.height - blockH) / 2f - 8f)
        // 频谱最高只长到控制按钮下面（播放键放大时也不碰到）
        drawSpectrum(r, a, playing, top + size + 24f + 64f + 64f + 29f + 8f)
        val x0 = colCx - size / 2f
        val k = coverScale.tick(if (playing) 1f else 0.88f) * (1f + 0.02f * pulse)
        val coverTo = LayoutBounds(x0, top, size, size).scaled(k)
        drawCover(t, lerpRect(discFrom, coverTo, p), discAngle, a, pulse)

        if (a > 0.01f) {
            ctx.pushOpacity(a)
            // 收起按钮（左上角，朝下的箭头）
            val cb = LayoutBounds(r.x + 18f, r.y + 14f, 34f, 34f)
            val ch = closeHover.tick(if (ui.hover(cb)) 1f else 0f).coerceIn(0f, 1f)
            ui.card(cb, Color(1f, 1f, 1f, 0.07f + 0.08f * ch), 17f)
            val ccx = cb.x + 17f
            val ccy = cb.y + 17f + 1f + ch
            ui.line(ccx - 5f, ccy - 2.5f, ccx, ccy + 2.5f, 1.8f, Theme.TEXT_PRIMARY)
            ui.line(ccx, ccy + 2.5f, ccx + 5f, ccy - 2.5f, 1.8f, Theme.TEXT_PRIMARY)
            ui.hits += cb to { open = false }

            // 歌名 / 歌手 / 红心
            val ty = top + size + 24f
            val canLike = t != null && MusicPlayer.libraryActions(t) && MusicSources.api(t.source).canLike
            val textW = size - (if (canLike) 38f else 0f)
            ui.text(ui.trim(t?.name ?: I18n.text("Not playing"), textW, 20f, Theme.FONT_DISPLAY), x0, ty, 20f, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
            // 有提示（这首放不了、房主没开成员控制、正在加载…）时，歌手那一行先让给提示
            val note = I18n.message(Library.status).ifEmpty { if (MusicPlayer.external) "" else I18n.message(MusicPlayer.message) }
            if (note.isNotEmpty()) ui.text(ui.trim(note, textW, 12f, Theme.FONT_SEMIBOLD), x0, ty + 30f, 12f, RED, Theme.FONT_SEMIBOLD)
            else ui.text(ui.trim(t?.artists?.joinToString(" / ") ?: "-", textW, 13f), x0, ty + 29f, 13f, Color(1f, 1f, 1f, 0.66f))
            if (t != null && canLike) {
                Library.ensureLiked(t)
                val lb = LayoutBounds(x0 + size - 32f, ty + 6f, 32f, 32f)
                val on = likeOn.tick(if (Library.isLiked(t)) 1f else 0f).coerceIn(0f, 1f)
                val lk = 1f + likePress.tick(0f) * 0.16f
                if (ui.hover(lb)) ui.card(lb, Color(1f, 1f, 1f, 0.09f), 16f)
                ui.icon("♥", lb.x + 16f, lb.y + 16f, 17f * lk, mixColor(Color(1f, 1f, 1f, 0.6f), RED, on))
                ui.hits += lb to { likePress.v -= 7f; Library.toggleLike(t) }
            }

            // 进度条：鼠标移上去变粗、出现圆钮；下面两头标时间
            val dur = MusicPlayer.shownDurationMs
            val pos = MusicPlayer.shownPositionMs
            progRect = LayoutBounds(x0, ty + 64f, size, 4f)
            val kn = progKnob.tick(if (seeking || progRect.expand(0f, 8f).contains(ui.mx, ui.my)) 1f else 0f).coerceIn(0f, 1.2f)
            val thick = 4f + 2f * kn.coerceAtMost(1f)
            val lane = LayoutBounds(progRect.x, progRect.y + 2f - thick / 2f, progRect.width, thick)
            ui.card(lane, Color(1f, 1f, 1f, 0.16f), thick / 2f)
            if (dur > 0) {
                val f = if (seeking) seekFraction else (pos.toDouble() / dur).coerceIn(0.0, 1.0).toFloat()
                ui.card(LayoutBounds(lane.x, lane.y, max(thick, lane.width * f), lane.height), Color(1f, 1f, 1f, 0.92f), thick / 2f)
                if (kn > 0.01f) {
                    val ks = 13f * kn
                    ctx.drawShape(LayoutBounds(lane.x + lane.width * f - ks / 2f, progRect.y + 2f - ks / 2f, ks, ks), ShapeStyle(Color(1f, 1f, 1f, 1f), ks / 2f))
                }
            }
            val left = fmtTime(if (seeking && dur > 0) (seekFraction * dur).toLong() else pos)
            val right = fmtTime(dur)
            ui.text(left, x0, progRect.y + 13f, 10f, Color(1f, 1f, 1f, 0.72f), Theme.FONT_SEMIBOLD)
            ui.text(right, x0 + size - ui.width(right, 10f, Theme.FONT_SEMIBOLD), progRect.y + 13f, 10f, Color(1f, 1f, 1f, 0.45f), Theme.FONT_SEMIBOLD)

            // 控制：播放模式 / 上一首 / 播放 / 下一首 / 队列（封面太小时两头的按钮让位）
            val cy = progRect.y + 64f
            bar.drawTransport(colCx, cy, max(min(80f, size * 0.29f), 54f), 58f)
            if (size >= 236f) {
                bar.drawModeButton(LayoutBounds(x0 - 2f, cy - 16f, 32f, 32f), cy)
                val qb = LayoutBounds(x0 + size - 30f, cy - 16f, 32f, 32f)
                val qh = queueHover.tick(if (ui.hover(qb)) 1f else 0f).coerceIn(0f, 1f)
                if (qh > 0.01f) ui.card(qb, Color(1f, 1f, 1f, 0.09f * qh), 16f)
                ui.icon("≡", qb.x + 16f, cy, 15f, Theme.TEXT_PRIMARY)
                ui.hits += qb to {
                    open = false
                    screen.go(Page.QUEUE)
                }
            }
            ctx.popOpacity()

            // 右列：歌词
            if (lyrics != null && split > 0.02f) {
                val lx = r.x + leftW + 4f
                drawLyrics(LayoutBounds(lx, r.y + 56f, r.right - pad - lx, r.height - 56f - 104f), lyrics, a * split)
            }
        }
    }

    /**
     * 封面：展开时从胶囊里的圆唱片长成方的大封面（圆的淡出、方的淡入，转角慢慢转正），
     * 后面一团强调色的光，跟着鼓点亮一下
     */
    private var squareFrom = false

    private fun drawCover(t: NeteaseTrack?, rect: LayoutBounds, discAngle: Float, a: Float, pulse: Float) {
        val ctx = ui.ctx
        val sq = if (squareFrom) 1f else ((p - 0.12f) / 0.5f).coerceIn(0f, 1f)
        if (a > 0.01f) {
            ctx.drawShape(rect.expand(-8f, -8f), ShapeStyle(Color.TRANSPARENT, 16f,
                shadow = ShadowStyle(RED.copy(a = (0.30f + 0.22f * pulse.coerceAtMost(1f)) * a), 44f + 14f * pulse, Vec2(0f, -12f))))
        }
        if (sq < 1f) {
            ctx.pushOpacity(1f - sq)
            val ang = (if (discAngle > 180f) discAngle - 360f else discAngle) * (1f - sq)
            bar.drawDisc(rect, t, ang)
            ctx.popOpacity()
        }
        if (sq > 0f) {
            ctx.pushOpacity(sq)
            val tex = t?.let { CoverCache.trackRoundedLarge(it, 0.06f) ?: CoverCache.trackRounded(it, 0.06f) }
            ui.drawCover(rect, tex, rect.width * 0.06f)
            ctx.drawShape(rect, ShapeStyle(Color.TRANSPARENT, rect.width * 0.06f, 1f, Color(1f, 1f, 1f, 0.10f)))
            ctx.popOpacity()
        }
    }

    /** 底部的频谱：低音在中间、高音在两边，一排往上长的细条；[ceiling] 以上不长（不盖住控制按钮） */
    private fun drawSpectrum(r: LayoutBounds, a: Float, playing: Boolean, ceiling: Float) {
        val got = playing && !MusicPlayer.external && Spectrum.at(MusicPlayer.positionMs, bandsNow)
        val up = 1f - exp(-ui.frameDt / 40f)
        val down = 1f - exp(-ui.frameDt / 170f)
        var any = false
        for (i in bands.indices) {
            val target = if (got) bandsNow[i] else 0f
            bands[i] += (target - bands[i]) * (if (target > bands[i]) up else down)
            if (bands[i] > 0.01f) any = true
        }
        if (!any || a <= 0.01f) return
        val n = Spectrum.BANDS * 2
        val x0 = r.x + 38f
        val step = (r.width - 76f) / n
        val bw = max(2f, step * 0.5f)
        val base = r.bottom - 18f
        val maxH = min(min(88f, r.height * 0.15f), base - 3f - ceiling)
        if (maxH <= 4f) return
        val c = RED
        ui.ctx.pushOpacity(a)
        for (i in 0 until n) {
            val b = if (i < Spectrum.BANDS) Spectrum.BANDS - 1 - i else i - Spectrum.BANDS
            val v = bands[b]
            val h = 3f + v * v * maxH
            val col = Color(c.r + (1f - c.r) * 0.4f, c.g + (1f - c.g) * 0.4f, c.b + (1f - c.b) * 0.4f, 0.12f + 0.38f * v)
            ui.card(LayoutBounds(x0 + i * step + (step - bw) / 2f, base - h, bw, h), col, bw / 2f)
        }
        ui.ctx.popOpacity()
    }

    // ---------------------------------------------------------------- 歌词

    private var wrapSrc: List<LyricLine>? = null
    private var wrapW = 0f
    private val wraps = HashMap<Int, List<String>>()
    /** 每一句现在画在哪（往目标位置追），和它"是当前句"的程度 */
    private val shownY = HashMap<Int, Float>()
    private val activeness = HashMap<Int, Float>()
    /** 滚轮手动翻歌词的偏移；停手几秒后自己回到当前句 */
    private var manual = 0f
    private var manualAt = 0L

    private fun drawLyrics(area: LayoutBounds, lyrics: Lyrics, alpha: Float) {
        val lines = lyrics.lines
        if (lines.isEmpty() || alpha < 0.02f || area.width < 90f || area.height < 60f) return
        if (wrapSrc !== lines || abs(wrapW - area.width) > 0.5f) {
            wrapSrc = lines
            wrapW = area.width
            wraps.clear()
            shownY.clear()
            activeness.clear()
        }
        val pos = MusicPlayer.shownPositionMs
        val idx = lyrics.indexAt(pos)
        val anchor = idx.coerceAtLeast(0)
        if (manual != 0f && System.currentTimeMillis() - manualAt > 2600L) {
            manual = ui.approach(manual, 0f, 140f)
            if (abs(manual) < 0.5f) manual = 0f
        }
        fun rows(i: Int): List<String> = wraps.getOrPut(i) { ui.wrap2(lines[i].text, area.width - 16f, SIZE_ON, Theme.FONT_SEMIBOLD) }
        fun height(i: Int): Float = rows(i).size * LINE_H + (if (lines[i].translation.isNullOrBlank()) 0f else TRANS_H) + GAP

        // 当前句的顶在区域的三分之一处，其它句子往上往下排，一直排到看不见为止
        // （至少前 9 句、后 14 句；手动翻歌词时范围跟着翻到的地方走）
        val base = area.y + area.height * 0.34f
        var anchorY = base + manual
        var from = anchor
        var top = anchorY
        while (from > 0 && (top > area.y - 80f || from > anchor - 9)) {
            from--
            top -= height(from)
        }
        var to = anchor
        var bot = anchorY + height(anchor)
        while (to < lines.size - 1 && (bot < area.bottom + 80f || to < anchor + 14)) {
            to++
            bot += height(to)
        }
        // 翻到头了：第一句最低到基准线，最后一句最高到基准线，不再往空白里翻
        val lastTop = bot - height(to)
        val shift = if (from == 0 && top > base) base - top else if (to == lines.size - 1 && lastTop < base) base - lastTop else 0f
        if (shift != 0f) {
            manual += shift
            anchorY += shift
        }
        val ys = FloatArray(to - from + 1)
        var y = anchorY
        for (i in anchor..to) {
            ys[i - from] = y
            y += height(i)
        }
        y = anchorY
        for (i in anchor - 1 downTo from) {
            y -= height(i)
            ys[i - from] = y
        }
        shownY.keys.retainAll { it in from..to }
        activeness.keys.retainAll { it in from..to }

        ui.beginClip(area)
        for (i in from..to) {
            val target = ys[i - from]
            val cur = shownY[i]
            // 越靠下的句子跟得越慢：换句时一句一句依次跟上来
            val lag = 85f + (i - anchor + 1).coerceIn(0, 8) * 26f
            val ny = if (cur == null || abs(cur - target) > area.height * 1.5f) target else ui.approach(cur, target, lag)
            shownY[i] = ny
            val on = ui.approach(activeness[i] ?: 0f, if (i == idx) 1f else 0f, 110f)
            activeness[i] = on
            val rs = rows(i)
            val h = height(i) - GAP
            if (ny + h < area.y - 4f || ny > area.bottom + 4f) continue
            // 靠近上下边缘时淡出
            val edge = (min(ny - area.y + 14f, area.bottom - (ny + h) + 14f) / 70f).coerceIn(0f, 1f)
            val dist = abs(i - anchor)
            val la = (max(0.14f, 0.46f - dist * 0.06f) * (1f - on) + on) * edge * edge * (3f - 2f * edge) * alpha
            if (la < 0.015f) continue
            val size = SIZE + (SIZE_ON - SIZE) * on
            val x = area.x + 6f
            val line = lines[i]
            val sung = if (i == idx) sungChars(line, pos) else null
            val rowChars = max(1, rs.sumOf { it.length })
            val wordChars = max(1, line.words?.sumOf { it.text.length } ?: 1)
            var before = 0
            for ((ri, row) in rs.withIndex()) {
                val ry = ny + ri * LINE_H
                if (sung == null) {
                    ui.text(row, x, ry, size, Color(1f, 1f, 1f, la), Theme.FONT_SEMIBOLD)
                } else {
                    // 逐字歌词：整句先画暗的，唱到哪就把哪之前的部分再画一遍亮的
                    val start = wordChars * before.toFloat() / rowChars
                    val len = wordChars * row.length.toFloat() / rowChars
                    val fill = ((sung - start) / max(0.001f, len)).coerceIn(0f, 1f)
                    ui.text(row, x, ry, size, Color(1f, 1f, 1f, la * 0.42f), Theme.FONT_SEMIBOLD)
                    if (fill > 0.001f) {
                        val fw = ui.width(row, size, Theme.FONT_SEMIBOLD) * fill
                        ui.beginClip(LayoutBounds(x - 2f, ry - 6f, fw + 2f, LINE_H + 8f).intersect(area))
                        ui.text(row, x, ry, size, Color(1f, 1f, 1f, la), Theme.FONT_SEMIBOLD)
                        ui.beginClip(area)
                    }
                }
                before += row.length
            }
            val tr = line.translation
            if (!tr.isNullOrBlank()) {
                ui.text(ui.trim(tr, area.width - 16f, 13f), x, ny + rs.size * LINE_H + 1f, 13f, Color(1f, 1f, 1f, la * 0.62f))
            }
            // 点一句歌词：跳到那一句
            val hit = LayoutBounds(area.x, ny - 4f, area.width, h + 8f).intersect(area)
            if (hit.height > 8f) ui.hits += hit to {
                MusicPlayer.seek(line.timeMs)
                manual = 0f
            }
        }
        ui.endClip()
    }

    // ---------------------------------------------------------------- 鼠标

    /** 按在进度条上开始拖，返回 true */
    fun mouseDown(mx: Int, my: Int): Boolean {
        if (p < 0.9f || !progRect.expand(0f, 8f).contains(mx, my)) return false
        if (MusicPlayer.shownDurationMs > 0) {
            seeking = true
            seekFraction = fractionAt(mx)
        }
        return true
    }

    fun mouseDrag(mx: Int) {
        if (seeking) seekFraction = fractionAt(mx)
    }

    /** 松开鼠标：拖进度条的话现在才跳过去 */
    fun mouseUp() {
        if (!seeking) return
        seeking = false
        val dur = MusicPlayer.shownDurationMs
        if (dur > 0) MusicPlayer.seek((seekFraction * dur).toLong())
    }

    private fun fractionAt(x: Int): Float =
        if (progRect.width <= 0f) 0f else ((x - progRect.x) / progRect.width).coerceIn(0f, 1f)

    /** 滚轮：手动翻歌词 */
    fun scroll(wheel: Int) {
        // 翻到头的限制在画歌词时按内容算
        manual += if (wheel > 0) 78f else -78f
        manualAt = System.currentTimeMillis()
    }
}

/** 逐字歌词的这一句唱到了第几个字（带小数）；不是逐字歌词返回 null */
internal fun sungChars(line: LyricLine, pos: Long): Float? {
    val words = line.words ?: return null
    if (words.isEmpty()) return null
    var chars = 0f
    for (w in words) {
        val len = w.text.length
        if (pos >= w.startMs + w.durMs) {
            chars += len
        } else {
            if (pos > w.startMs) chars += len * (pos - w.startMs).toFloat() / max(1L, w.durMs)
            break
        }
    }
    return chars
}

/** 歌词字号：平常 / 当前句 */
private const val SIZE = 18f
private const val SIZE_ON = 23f
private const val LINE_H = 31f
/** 翻译那一行的高度、两句之间的间隔 */
private const val TRANS_H = 21f
private const val GAP = 15f

/** 背景流动的整体速度（1 = 原来的速度） */
private const val FLUID_SPEED = 0.6f
/** 背景这块的对角线超过这个大小（逻辑像素）后，转速按比例变慢，色块在屏幕上的移动速度就不再随窗口变大 */
private const val FLUID_REF_DIAG = 400f

/**
 * 播放器界面（正在播放页、主页）自己拉的歌词：歌词模块关着时这里也要有歌词。
 * 拉不到的 30 秒后再试。
 */
internal object NowLyrics {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Dango-NowLyrics").apply { isDaemon = true } }
    /** key -> Lyrics，或者拉不到时记下的时间（System.nanoTime） */
    private val cache = ConcurrentHashMap<String, Any>()
    private val pending = ConcurrentHashMap.newKeySet<String>()

    fun get(t: NeteaseTrack): Lyrics? {
        val key = t.key
        val v = cache[key]
        if (v is Lyrics) return v
        if (v is Long && System.nanoTime() - v < 30_000_000_000L) return null
        if (!pending.add(key)) return null
        worker.execute {
            try {
                // 别的播放器放的、音源里配不上的歌：没有可查的 ID
                val result = if (t.nativeId.startsWith(SystemMedia.PLACEHOLDER_PREFIX)) null else MusicSources.api(t.source).lyrics(t)
                if (cache.size > 60) cache.clear()
                cache[key] = result ?: System.nanoTime()
            } catch (_: Exception) {
                cache[key] = System.nanoTime()
            } finally {
                pending.remove(key)
            }
        }
        return null
    }
}
