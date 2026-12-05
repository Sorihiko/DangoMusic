package me.sorihiko.dango.musicui

import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.NeteaseTrack
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color

import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 主页的背景：垫在播放台下面的两层字。
 *   漂浮的字：颜文字（>w<、x_x、QwQ……），有远有近（近的大、在焦点上的亮），慢慢往上飘、左右轻轻摆，
 *            原来各种语言写的"团子"还留着（[DANGO]），换回去改 [FLOATERS]；
 *            鼠标靠近会被推开，放歌时跟着鼓点弹一下。
 *   歌词：每换一句，这一句拆成一个个字（英文按单词）落到播放台左边或右边的空地上（一句左一句右，不从封面后面穿过），
 *        横着排（按那一边的宽度折行）、斜着往下的台阶，或者竖着排（只有中日文的短句），
 *        一句一个颜色（封面主色、封面第二色，或带一点主色的白），换歌时跟着封面一起渐变；
 *        每个字的大小和深浅都有点不一样，从旁边飘进来、被弹簧拉回原位；
 *        所有歌词字在一个慢慢漂移的"镜头"下面，鼓点让镜头推一下、晃一下。
 *        下一句来了，上一句四散飘走、淡出。暂停时歌词飘走，漂浮的字还在。
 * 坐标都是相对背景区域左上角的，画的时候再加上区域的位置。
 */
internal class HomeBackdrop(private val ui: Ui) {

    private class Glyph(val ch: String, val z: Float, val size: Float, val w: Float, val alpha: Float, val red: Boolean, var x: Float, var y: Float) {
        var vx = 0f
        var vy = 0f
        var sway = 0f
        var pop = 1f
    }

    private class Token(
        /** [tone]：0 = 封面主色，1 = 第二色，2 = 偏白（见 [tones]）；画的时候才取颜色，跟着封面的强调色渐变 */
        val text: String, val size: Float, val w: Float, val font: String, val tone: Int, val alpha: Float,
        var hx: Float, var hy: Float, var x: Float, var y: Float, var zoom: Float, val born: Long, var out: Long, val exitDir: Float,
    ) {
        var vx = 0f
        var vy = 0f
        var pop = 1f
    }

    private val rnd = Random()
    private val glyphs = ArrayList<Glyph>()
    private val tokens = ArrayList<Token>()
    private var w = 0f
    private var h = 0f

    /** 上一次落到背景上的是哪首歌的哪一句（换句时才落新的） */
    private var lineKey = ""
    private var lastPulse = 0f

    // 歌词的镜头：弹回原位，加上这一句自己慢慢的推拉和平移
    private var camX = 0f
    private var camY = 0f
    private var camZ = 1f
    private var camVx = 0f
    private var camVy = 0f
    private var camVz = 0f
    private var driftX = 0f
    private var driftY = 0f
    private var driftZ = 0f
    private var camAt = 0L

    /** 歌词不进的那一列（相对背景区域的坐标）：播放台中间的封面和进度胶囊 */
    private var keepOut: LayoutBounds? = null
    /** 上一句落在左边：两边都放得下时一句左一句右 */
    private var leftSide = false

    /** 在 [area] 里画背景（调用方已经设好裁剪）；[keep] = 歌词不进的区域（同一套坐标），落下来的新一句排在它左边或右边 */
    fun draw(area: LayoutBounds, track: NeteaseTrack?, playing: Boolean, keep: LayoutBounds? = null) {
        val dt = (ui.frameDt / 1000f).coerceIn(0f, 0.05f)
        val now = System.currentTimeMillis()
        fit(area.width, area.height)
        keepOut = keep?.let { LayoutBounds(it.x - area.x, it.y - area.y, it.width, it.height) }

        // 鼠标在背景外面时当它在很远的地方
        val inside = area.contains(ui.mx, ui.my)
        val px = if (inside) ui.mx - area.x else -1e4f
        val py = if (inside) ui.my - area.y else -1e4f

        // 鼓点：节拍包络突然往上跳就算一下
        val live = playing && !MusicPlayer.external
        val pulse = if (live) MusicPlayer.beatPulse(MusicPlayer.positionMs) else 0f
        if (pulse > lastPulse + 0.25f) hit(pulse)
        lastPulse = pulse

        // 歌词：换句时把新的一句落下来；暂停 / 没歌 / 外部播放时已经落下的飘走
        val lyrics = if (live && track != null) NowLyrics.get(track) else null
        val lines = lyrics?.lines
        if (lines.isNullOrEmpty()) {
            leaveAll(now)
            lineKey = ""
        } else {
            val idx = lyrics.indexAt(MusicPlayer.shownPositionMs)
            val key = "${track?.key}|$idx"
            if (key != lineKey) {
                lineKey = key
                val text = lines.getOrNull(idx)?.text?.trim().orEmpty()
                say(text, now)
            }
        }

        // 镜头每帧都走（没有歌词时鼓点给的速度也要衰减掉，不然下一句一来就被甩出去）
        val life = min(1f, (now - camAt) / 9000f)
        camVz += ((1f + driftZ * life + sin(now / 1900f) * 0.015f) - camZ) * 9f * dt
        camVx += (driftX * life - camX) * 10f * dt
        camVy += (driftY * life - camY) * 10f * dt
        val camDamp = 0.02f.pow(dt)
        camVz *= camDamp; camVx *= camDamp; camVy *= camDamp
        camZ += camVz * dt; camX += camVx * dt; camY += camVy * dt

        drawGlyphs(area, dt, px, py)
        if (tokens.isNotEmpty()) drawTokens(area, dt, now, px, py)
    }

    // ---------------------------------------------------------------- 漂浮的字

    private fun fit(nw: Float, nh: Float) {
        if (nw <= 1f || nh <= 1f) return
        if (w > 0f && h > 0f && (nw != w || nh != h)) {
            // 区域变了：按比例挪过去，不重新撒
            for (g in glyphs) {
                g.x *= nw / w
                g.y *= nh / h
            }
            for (t in tokens) {
                t.hx *= nw / w; t.x *= nw / w
                t.hy *= nh / h; t.y *= nh / h
            }
        }
        w = nw
        h = nh
        val want = (w * h / 22000f).roundToInt().coerceIn(10, 36)
        while (glyphs.size < want) glyphs += makeGlyph(true)
        while (glyphs.size > want) glyphs.removeAt(glyphs.size - 1)
    }

    private fun makeGlyph(anywhere: Boolean): Glyph {
        // 远的字比近的多
        val z = rnd.nextFloat().pow(1.3f)
        val size = 13f + z * 33f
        val red = rnd.nextFloat() < 0.1f
        val ch = FLOATERS[rnd.nextInt(FLOATERS.size)]
        // 在焦点深度上的字最清楚，离焦点越远越淡
        val focus = (1f - abs(z - FOCUS) * 1.4f).coerceAtLeast(0f)
        val alpha = (0.05f + 0.13f * focus) * (if (red) 1.3f else 1f)
        val g = Glyph(ch, z, size, ui.width(ch, size, Theme.FONT_SEMIBOLD), alpha, red,
            rnd.nextFloat() * w, if (anywhere) rnd.nextFloat() * h else h + size)
        g.vx = (rnd.nextFloat() - 0.5f) * 6f
        g.vy = -(4f + rnd.nextFloat() * 10f) * (0.4f + z)
        g.sway = rnd.nextFloat() * 6.283f
        return g
    }

    private fun drawGlyphs(area: LayoutBounds, dt: Float, px: Float, py: Float) {
        val keep = 0.95f.pow(dt * 60f)
        val relax = 1f - 0.98f.pow(dt * 60f)
        for (g in glyphs) {
            // 鼠标推开：近的字被推得更远
            val dx = g.x - px
            val dy = g.y - py
            val d2 = dx * dx + dy * dy
            if (d2 < 150f * 150f) {
                val d = max(1f, sqrt(d2))
                val f = (1f - d / 150f) * 700f * (0.3f + g.z)
                g.vx += dx / d * f * dt
                g.vy += dy / d * f * dt
            }
            g.vx *= keep
            g.vy += (-(4f + g.z * 14f) - g.vy) * relax
            g.sway += dt * (0.4f + g.z * 0.5f)
            g.x += (g.vx + sin(g.sway) * 6f) * dt
            g.y += g.vy * dt
            g.pop += (1f - g.pop) * min(1f, dt * 6f)
            val s = g.size * g.pop
            // 飘出一边就从另一边回来
            if (g.y < -s) { g.y = h + s * 0.5f; g.x = rnd.nextFloat() * w }
            if (g.y > h + s) { g.y = -s * 0.5f; g.x = rnd.nextFloat() * w }
            if (g.x < -s) g.x = w + s * 0.5f else if (g.x > w + s) g.x = -s * 0.5f
            // 靠近边缘时淡出：不会被裁剪切成半个字
            val edge = min(min(g.x - g.w * g.pop / 2f, w - g.x - g.w * g.pop / 2f), min(g.y - s / 2f, h - g.y - s / 2f))
            val a = g.alpha * (edge / 24f).coerceIn(0f, 1f)
            if (a < 0.004f) continue
            val c = if (g.red) RED else INK
            ui.text(g.ch, area.x + g.x - g.w * g.pop / 2f, area.y + g.y - s / 2f, s, c.copy(a = a), Theme.FONT_SEMIBOLD)
        }
    }

    /** 一下鼓点：随机挑一种动法，大约一半的字跟着动；歌词字弹一下，镜头推一下、晃一下 */
    private fun hit(strength: Float) {
        val s = strength.coerceIn(0.2f, 1f)
        val move = rnd.nextInt(4)
        val cx = w / 2f
        val cy = h / 2f
        for (g in glyphs) {
            if (rnd.nextFloat() > 0.55f) continue
            when (move) {
                0 -> {
                    val dx = g.x - cx
                    val dy = g.y - cy
                    val d = max(1f, hypot(dx, dy))
                    g.vx += dx / d * 120f * s
                    g.vy += dy / d * 120f * s
                }
                1 -> g.pop = 1f + 0.45f * s
                2 -> g.vy -= 110f * s
                else -> g.vx += (if (rnd.nextBoolean()) -1f else 1f) * 90f * s
            }
        }
        for (t in tokens) {
            t.pop = 1f + 0.12f * s * (0.5f + rnd.nextFloat())
            if (move == 2) t.vy -= 30f * s else if (move != 1) t.vx += (rnd.nextFloat() - 0.5f) * 60f * s
        }
        camVz += 0.2f * s
        camVx += (rnd.nextFloat() - 0.5f) * 110f * s
        camVy += (rnd.nextFloat() - 0.5f) * 75f * s
    }

    // ---------------------------------------------------------------- 歌词

    /** 已经落下的字都开始飘走 */
    private fun leaveAll(now: Long) {
        for (t in tokens) if (t.out > now) t.out = now
    }

    /**
     * 一句歌词拆开：中日韩文一个字一块，别的文字（英文、俄文、带重音的拉丁字母……）和数字一个单词一块，空格单独记下来（只占位置）。
     * 单独的标点（括号、逗号、引号）不飘，当成空格
     */
    private fun tokenize(text: String): List<String> {
        val out = ArrayList<String>()
        for (m in TOKEN.findAll(text)) {
            val t = if (m.value.codePoints().anyMatch(Character::isLetterOrDigit)) m.value else " "
            // 连着的空白只留一个
            if (t.isBlank() && (out.isEmpty() || out.last().isBlank())) continue
            out += t
            if (out.size >= 48) break
        }
        return out
    }

    private fun say(text: String, now: Long) {
        leaveAll(now)
        if (text.isEmpty() || w <= 1f || h <= 1f) return
        val r = Random(rnd.nextLong())
        val parts = tokenize(text)
        val real = parts.filter { it.isNotBlank() }
        if (real.isEmpty()) return

        // 排在播放台左边或右边的空地里：两边都够宽就一句左一句右，只有一边够宽就放那边，都不够才用整个背景
        val ko = keepOut
        val left = if (ko != null) 10f to (ko.x - BAND_GAP) else null
        val right = if (ko != null) (ko.right + BAND_GAP) to (w - 10f) else null
        fun roomy(b: Pair<Float, Float>?) = b != null && b.second - b.first >= MIN_BAND
        val band = when {
            roomy(left) && roomy(right) -> {
                leftSide = !leftSide
                if (leftSide) left!! else right!!
            }
            roomy(left) -> left!!
            roomy(right) -> right!!
            else -> (w * 0.07f) to (w * 0.93f)
        }
        val bx = band.first
        val bw = band.second - band.first
        val top0 = h * 0.12f
        val tall = h * 0.76f

        // 一句一个形状、一个颜色、一个基准字号；每个字的大小和深浅在这上面随机一点（先抽好，缩小重排时不变）
        val en = BooleanArray(parts.size) { i -> parts[i].isNotBlank() && parts[i].codePoints().noneMatch(::isCjk) }
        val jitter = FloatArray(parts.size) { 0.86f + r.nextFloat() * 0.3f }
        val alphas = FloatArray(parts.size) { (0.3f + r.nextFloat() * 0.5f) * LYRIC_ALPHA }
        val vertical = parts.indices.none { en[it] } && real.size <= 16 && tall > 200f
        val shapes = if (vertical) arrayOf("row", "row", "stair", "column", "column") else arrayOf("row", "row", "stair")
        val shape = shapes[r.nextInt(shapes.size)]
        val tone = r.nextInt(3)
        class Piece(val text: String, val size: Float, val font: String, val tw: Float, val alpha: Float)
        fun pieces(base: Float): List<Piece?> = parts.mapIndexed { i, p ->
            if (p.isBlank()) null else {
                val font = if (en[i]) Theme.FONT_REGULAR else Theme.FONT_SEMIBOLD
                val str = if (en[i]) p.lowercase() else p
                var size = (base * jitter[i] * (if (en[i]) 0.62f else 1f)).roundToInt().toFloat()
                var tw = ui.width(str, size, font)
                // 一个词比这一边还宽：单独缩小
                if (tw > bw * 0.96f) {
                    size = max(9f, size * bw * 0.96f / tw)
                    tw = ui.width(str, size, font)
                }
                Piece(str, size, font, tw, alphas[i])
            }
        }
        var base = 24f + r.nextFloat() * 18f
        val placed = ArrayList<Triple<Piece, Float, Float>>()
        if (shape == "column") {
            // 竖排：一列放不下就分几列，从左往右；列太多这一边排不下就整体缩小
            var ps = pieces(base)
            var step = base * 1.08f
            var perCol = max(1, (tall / step).toInt())
            var cols = (real.size + perCol - 1) / perCol
            repeat(4) {
                if (cols * base * 1.35f <= bw) return@repeat
                base *= 0.85f
                ps = pieces(base)
                step = base * 1.08f
                perCol = max(1, (tall / step).toInt())
                cols = (real.size + perCol - 1) / perCol
            }
            val rows = min(perCol, real.size)
            val y0 = top0 + r.nextFloat() * max(0f, tall - rows * step) + step / 2f
            var n = 0
            for (p in ps) {
                if (p == null) continue
                val c = n / perCol
                val x = bx + bw / 2f + (c - (cols - 1) / 2f) * base * 1.35f
                placed += Triple(p, x, y0 + (n % perCol) * step)
                n++
            }
        } else {
            // 横排：按这一边的宽度折行；太高就整体缩小再排
            var ps = pieces(base)
            // 台阶形每行往右错一点：折行时每行的宽度扣掉它自己错开的那一截，错开以后也不出这一边
            val stairStep = if (shape == "stair") min(bw * 0.1f, 24f) else 0f
            fun adv(i: Int, b: Float): Float = ps[i]?.let { it.tw * 0.92f + it.size * 0.12f } ?: b * 0.45f
            fun wrap(b: Float): List<List<Int>> {
                val lines = ArrayList<ArrayList<Int>>()
                var cur = ArrayList<Int>()
                var used = 0f
                for (i in parts.indices) {
                    if (ps[i] == null && cur.isEmpty()) continue
                    val a = adv(i, b)
                    if (ps[i] != null && cur.isNotEmpty() && used + a > max(bw * 0.96f - stairStep * lines.size, bw * 0.5f)) {
                        while (cur.isNotEmpty() && ps[cur.last()] == null) cur.removeAt(cur.size - 1)
                        lines += cur
                        cur = ArrayList()
                        used = 0f
                    }
                    cur += i
                    used += a
                }
                while (cur.isNotEmpty() && ps[cur.last()] == null) cur.removeAt(cur.size - 1)
                if (cur.isNotEmpty()) lines += cur
                return lines
            }
            var lines = wrap(base)
            repeat(4) {
                if (lines.size * base * 1.3f <= tall) return@repeat
                base *= 0.85f
                ps = pieces(base)
                lines = wrap(base)
            }
            val lineH = base * 1.3f
            val y0 = top0 + r.nextFloat() * max(0f, tall - lines.size * lineH) + lineH / 2f
            // 一句一种对齐（靠左 / 居中 / 靠右）；台阶形每行再往右错一点，行里的字一个比一个低
            val align = r.nextInt(3)
            for ((k, line) in lines.withIndex()) {
                val lw = line.sumOf { adv(it, base).toDouble() }.toFloat()
                // 错开的那一截不让这一行超出这一边（放得下的行照样错开 k 格）
                val indent = min(k * stairStep, max(0f, bw - lw))
                val slack = max(0f, bw - lw - stairStep * (lines.size - 1))
                var u = bx + indent + when (align) {
                    0 -> 0f
                    1 -> slack / 2f
                    else -> slack
                }
                val ly = y0 + k * lineH
                for (i in line) {
                    val a = adv(i, base)
                    val p = ps[i]
                    if (p != null) {
                        val f = (u + a / 2f - bx) / max(1f, bw)
                        val y = ly + (if (shape == "stair") (f - 0.5f) * base * 0.5f else (r.nextFloat() - 0.5f) * base * 0.12f)
                        placed += Triple(p, u + a / 2f, y)
                    }
                    u += a
                }
            }
        }
        if (placed.isEmpty()) return
        for ((n, item) in placed.withIndex()) {
            val (p, x, y) = item
            // 从旁边一点的地方飘进来，一个接一个出现
            val from = r.nextFloat() * 6.283f
            val dist = 30f + r.nextFloat() * 70f
            tokens += Token(p.text, p.size, p.tw, p.font, tone, p.alpha, x, y, x + cos(from) * dist, y + sin(from) * dist,
                1.25f + r.nextFloat() * 0.35f, now + (n * (40f + r.nextFloat() * 50f)).toLong(), now + 9000L, r.nextFloat() * 6.283f)
        }
        // 每一句都是一个新镜头：慢慢推拉、平移
        driftX = (r.nextFloat() - 0.5f) * 30f
        driftY = (r.nextFloat() - 0.5f) * 20f
        driftZ = (r.nextFloat() - 0.5f) * 0.05f
        camAt = now
    }

    private fun drawTokens(area: LayoutBounds, dt: Float, now: Long, px: Float, py: Float) {
        tokens.removeAll { now >= it.out + FADE_OUT }

        val damp = 0.08f.pow(dt)
        val tones = tones()
        val ox = w / 2f
        val oy = h / 2f
        for (t in tokens) {
            if (now < t.born) continue
            // 鼠标把字拨开，弹簧再拉回去
            val dx = t.x - px
            val dy = t.y - py
            val d2 = dx * dx + dy * dy
            if (d2 < 170f * 170f) {
                val d = max(1f, sqrt(d2))
                val f = (1f - d / 170f) * 1800f
                t.vx += dx / d * f * dt
                t.vy += dy / d * f * dt
            }
            val leaving = now > t.out
            if (leaving) {
                t.vx += cos(t.exitDir) * 120f * dt
                t.vy += sin(t.exitDir) * 120f * dt - 80f * dt
            } else {
                t.vx += (t.hx - t.x) * 7f * dt
                t.vy += (t.hy - t.y) * 7f * dt
            }
            t.vx *= damp
            t.vy *= damp
            t.x += t.vx * dt
            t.y += t.vy * dt
            t.zoom += (1f - t.zoom) * min(1f, dt * 6f)
            t.pop += (1f - t.pop) * min(1f, dt * 7f)
            val fadeIn = ((now - t.born) / 450f).coerceIn(0f, 1f)
            val fadeOut = 1f - ((now - t.out) / FADE_OUT.toFloat()).coerceIn(0f, 1f)
            val a = t.alpha * fadeIn * fadeOut
            if (a < 0.005f) continue
            val k = t.zoom * t.pop * (if (leaving) 1f + (1f - fadeOut) * 0.15f else 1f) * camZ
            val s = t.size * k
            // 镜头推近、平移会把靠边的字推出背景区域、被裁掉半个：还没飘走的字拦在区域里面
            // 飘走时随着淡出慢慢放开，不会一下子跳出去
            val rx = ox + (t.x - ox) * camZ + camX
            val ry = oy + (t.y - oy) * camZ + camY
            val hw = t.w * k / 2f + EDGE
            val hh = s / 2f + EDGE
            val cx = if (w > hw * 2f) rx.coerceIn(hw, w - hw) else w / 2f
            val cy = if (h > hh * 2f) ry.coerceIn(hh, h - hh) else h / 2f
            val sx = rx + (cx - rx) * fadeOut
            val sy = ry + (cy - ry) * fadeOut
            ui.text(t.text, area.x + sx - t.w * k / 2f, area.y + sy - s / 2f, s, tones[t.tone].copy(a = a), t.font)
        }
    }

    /**
     * 歌词的三种颜色，都从封面来（[Accent] 已经调成深色背景上看得清的亮度）。
     * 封面只有一种颜色时第二色和主色一样：这时换成掺了白的主色，三种颜色还是分得开。
     * 按两色差多少慢慢过渡，不是一刀切：换封面时两个颜色各自渐变，不会在某一帧突然跳色
     */
    private fun tones(): Array<Color> {
        val first = Accent.color
        val other = Accent.second
        val apart = abs(other.r - first.r) + abs(other.g - first.g) + abs(other.b - first.b)
        val second = mixColor(mixColor(first, LIGHT, 0.45f), other, ((apart - 0.06f) / 0.24f).coerceIn(0f, 1f))
        return arrayOf(first, second, mixColor(LIGHT, first, 0.14f))
    }
}

/** 原来漂浮的字：各种语言的"团子"（先留着，换回去把 [FLOATERS] 改成它） */
@Suppress("unused")
private val DANGO = arrayOf("团子", "団子", "だんご", "ダンゴ", "Dango", "dango", "당고", "Данго", "ดังโงะ")
/** 颜文字：只用 ASCII，哪种字体都画得出来 */
private val KAOMOJI = arrayOf(">w<", "x_x", "QwQ", "OwO", "UwU", "^_^", "T_T", ">_<", "o.O", "=w=", "-_-", "^w^", ":3", ";_;", "XD", "(>w<)", "(x_x)", "(^_^)")
/** 漂浮的字从这一组里挑：[KAOMOJI] 或 [DANGO] */
private val FLOATERS = KAOMOJI
/** 在焦点上的深度（0 = 最远，1 = 最近） */
private const val FOCUS = 0.42f
/** 歌词字整体再淡一点：它们垫在播放台下面，不能抢了歌名和按钮 */
private const val LYRIC_ALPHA = 0.62f
/** 歌词字飘走用多久（毫秒） */
private const val FADE_OUT = 1100L
/** 歌词和播放台中间那一列之间至少隔多远；一边比这窄就不往那边放 */
private const val BAND_GAP = 28f
private const val MIN_BAND = 110f
/** 歌词字离背景区域的边至少多远 */
private const val EDGE = 6f
private val INK = Color(0.925f, 0.918f, 0.9f, 1f)
/** 歌词偏白的那种颜色的底色 */
private val LIGHT = Color(0.97f, 0.96f, 0.95f, 1f)
/** 长音符和浊点这些假名里的符号：Unicode 里不算假名，但要跟假名一样一个字一块 */
private const val KANA_MARKS = "\\u30FC\\uFF70\\uFF9E\\uFF9F\\u309B\\u309C\\u30A0"
/** 单词里的字符：字母、附加符号、数字、撇号，但不含汉字 / 假名 / 谚文（这些一个字一块） */
private const val WORD = "[\\p{L}\\p{M}\\p{N}'’&&[^\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}$KANA_MARKS]]"
private val TOKEN = Regex("$WORD+(?:[-.]$WORD+)*|\\s+|.")

private fun isCjk(cp: Int): Boolean {
    if (cp == 0x30FC || cp == 0xFF70 || cp == 0xFF9E || cp == 0xFF9F || cp == 0x309B || cp == 0x309C || cp == 0x30A0) return true
    val s = Character.UnicodeScript.of(cp)
    return s == Character.UnicodeScript.HAN || s == Character.UnicodeScript.HIRAGANA ||
        s == Character.UnicodeScript.KATAKANA || s == Character.UnicodeScript.HANGUL
}
