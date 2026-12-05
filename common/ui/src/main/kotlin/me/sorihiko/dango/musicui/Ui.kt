package me.sorihiko.dango.musicui

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.font.MixedText
import me.sorihiko.dango.gfx.GuiCanvas
import me.sorihiko.dango.gfx.Texture
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** 播放器界面的强调色：跟着当前歌曲的封面变（见 [Accent]）；名字是以前固定用网易云红时留下的 */
internal val RED: Color get() = Accent.color

/** 一块可点击区域和点下去要做的事 */
internal typealias Hit = Pair<LayoutBounds, () -> Unit>

internal fun fmtTime(ms: Long): String {
    val s = max(0L, ms / 1000)
    return "${s / 60}:${"%02d".format(s % 60)}"
}

/** 输入框光标：每半秒闪一次 */
internal fun caretVisible(): Boolean = (System.currentTimeMillis() / 500) % 2 == 0L

/**
 * 播放器界面共用的绘制工具和每帧状态（鼠标位置、缩放、点击区域、切页动画）。
 * 各个页面 / 部件都通过它来画东西、登记点击区域。
 */
internal class Ui {

    val ctx: GuiCanvas get() = ScreenState.context!!

    /** 界面缩放：按 1280×800 的逻辑分辨率画，再整体缩放到窗口 */
    var scale = 1f
    var lw = 0f
    var lh = 0f
    var mx = 0
    var my = 0
    /** 上一帧到这一帧的毫秒数（动画用） */
    var frameDt = 16f
    /** 当前页面开始入场动画的时间 */
    var pageAt = 0L

    /** 这一帧登记的点击区域，按登记顺序优先 */
    val hits = mutableListOf<Hit>()
    /**
     * 右键能弹菜单的区域（歌曲列表的行）：和 [hits] 里的某一项是同一个 LayoutBounds 对象。
     * 右键时先按 [hits] 找到最上面的区域，是这里登记过的才弹菜单，所以被胶囊、面板盖住的行不会弹
     */
    val rightHits = mutableListOf<Hit>()

    /** 中英混排：英文用菜单字体，中日韩 / 符号用系统字体（玻璃层画完后统一画） */
    val mt = MixedText()

    // ---------------------------------------------------------------- 文字

    /** y 是文字顶部 */
    fun text(s: String, x: Float, y: Float, size: Float, color: Color, font: String = Theme.FONT_REGULAR) =
        mt.text(ctx, s, x, y, size, color, font)

    /** 图标符号（⌂ ≡ ♫ ♥ ↻ ⇄ ▶ ◀ …），按中心点放 */
    fun icon(s: String, cx: Float, cy: Float, size: Float, color: Color) =
        mt.icon(ctx, s, cx, cy, size, color)

    fun width(s: String, size: Float, font: String = Theme.FONT_REGULAR): Float = mt.width(s, size, font)

    fun trim(s: String, maxW: Float, size: Float, font: String = Theme.FONT_REGULAR): String =
        mt.trim(s, maxW, size, font)

    fun wrap2(s: String, maxW: Float, size: Float, font: String = Theme.FONT_REGULAR): List<String> =
        mt.wrap2(s, maxW, size, font)

    // ---------------------------------------------------------------- 裁剪

    private fun scissor(b: LayoutBounds) {
        ctx.scissor(
            (b.x * scale).toInt(),
            (DangoClient.platform.windowHeight - b.bottom * scale).toInt(),
            max(0, (b.width * scale).toInt()),
            max(0, (b.height * scale).toInt()),
        )
    }

    fun beginClip(b: LayoutBounds) {
        mt.clip = b
        scissor(b)
    }

    fun endClip() {
        mt.clip = null
        ctx.noScissor()
    }

    /** 这一帧的整体透明度（打开 / 关闭播放器的淡入淡出），[flushTextNow] 重新压回去时用 */
    var alpha = 1f

    /**
     * 中日韩文字平时记下来、一层画完才统一画，所以总在这一层所有形状的上面。
     * 要让后面画的形状盖住前面的字（主页背景的字垫在播放台下面），先调这个把记下的字画掉。
     * 只能在最外层调用：变换栈上只有整体缩放和整体透明度（[alpha]）
     */
    fun flushTextNow() {
        ctx.popOpacity()
        ctx.popTransform()
        ctx.noScissor()
        mt.flush(scale)
        ctx.pushScale(scale, scale, 1f)
        ctx.pushOpacity(alpha)
        mt.clip?.let { scissor(it) }
    }

    // ---------------------------------------------------------------- 图形 / 控件

    /**
     * 浮在内容上面的东西（底部播放栏）占的地方：画内容时，鼠标在这里不算悬停在下面的内容上。
     * 画播放栏本身时设回 null
     */
    var occluder: LayoutBounds? = null
    /** 内容区底部被播放栏盖住的高度：能滚动的页面多留这么多，最后一项才能滚到播放栏上面 */
    var bottomInset = 0f

    /** 播放栏上弹出的小面板（变速变调 / 均衡器 / 加到歌单 / 音质）：画它下面的东西时，鼠标在这里也不算悬停 */
    var popup: LayoutBounds? = null

    /** 顶栏弹出的浮层（音源菜单、歌单下拉）：同样挡住下面内容的悬停 */
    val blockers = ArrayList<LayoutBounds>()

    fun hover(b: LayoutBounds) = b.contains(mx, my) && occluder?.contains(mx, my) != true && popup?.contains(mx, my) != true &&
        blockers.none { it.contains(mx, my) }

    /** 对齐到屏幕像素：逻辑坐标 × 缩放取整再换回来 */
    fun snap(v: Float): Float {
        val sc = scale.takeIf { it > 0f } ?: 1f
        return Math.round(v * sc) / sc
    }

    /** 把一段逻辑长度取整成整数个屏幕像素（至少 [minPx] 个） */
    fun snapLength(v: Float, minPx: Float = 1f): Float {
        val sc = scale.takeIf { it > 0f } ?: 1f
        return max(minPx, Math.round(v * sc).toFloat()) / sc
    }

    /**
     * 水平或竖直的细线（图标用），两头圆头：粗细取整到整像素，线的中心对齐像素。
     * 界面缩放不是整数时，几条平行细线才会一样粗、一样实（不然有的被抗锯齿摊开、看着又虚又细）
     */
    fun crispLine(x1: Float, y1: Float, x2: Float, y2: Float, thick: Float, color: Color) {
        val sc = scale.takeIf { it > 0f } ?: 1f
        val px = max(1f, Math.round(thick * sc).toFloat())
        val t = px / sc
        if (abs(y1 - y2) <= abs(x1 - x2)) {
            val y = (Math.round(y1 * sc - px / 2f) + px / 2f) / sc
            val l = min(x1, x2); val r = max(x1, x2)
            card(LayoutBounds(l - t / 2f, y - t / 2f, r - l + t, t), color, t / 2f)
        } else {
            val x = (Math.round(x1 * sc - px / 2f) + px / 2f) / sc
            val top = min(y1, y2); val bottom = max(y1, y2)
            card(LayoutBounds(x - t / 2f, top - t / 2f, t, bottom - top + t), color, t / 2f)
        }
    }

    /**
     * 画一条从 (x1, y1) 到 (x2, y2)、粗 [thick] 的线（图标用）：两头各多出半个线宽做成胶囊，
     * 相邻线段在接缝处自然重叠成圆角；水平 / 竖直的线对齐到屏幕像素
     */
    fun line(x1: Float, y1: Float, x2: Float, y2: Float, thick: Float, color: Color) {
        if (abs(y1 - y2) < 0.01f || abs(x1 - x2) < 0.01f) {
            crispLine(x1, y1, x2, y2, thick, color)
            return
        }
        val len = Math.hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
        val ang = Math.toDegrees(Math.atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())).toFloat()
        ctx.pushTranslate((x1 + x2) / 2f, (y1 + y2) / 2f, 0f)
        ctx.pushRotate(ang, 0f, 0f, 1f)
        val full = len + thick
        card(LayoutBounds(-full / 2f, -thick / 2f, full, thick), color, thick / 2f)
        ctx.popTransform()
        ctx.popTransform()
    }

    fun card(b: LayoutBounds, color: Color, radius: Float = 10f) =
        ctx.drawShape(b, ShapeStyle(color, radius))

    fun drawCover(b: LayoutBounds, tex: Texture?, radius: Float = 8f) {
        if (tex != null) ctx.drawImage(b, tex) else card(b, Theme.TRACK, radius)
    }

    /** 胶囊按钮：可选左侧图标 */
    fun pill(b: LayoutBounds, fill: Color, label: String, glyph: String? = null, action: () -> Unit) {
        ctx.drawShape(b, ShapeStyle(if (hover(b)) fill.copy(a = fill.a * 0.85f) else fill, b.height / 2f))
        val tw = width(label, 12f, Theme.FONT_SEMIBOLD) + (if (glyph != null) 18f else 0f)
        var tx = b.x + (b.width - tw) / 2f
        if (glyph != null) {
            icon(glyph, tx + 6f, b.y + b.height / 2f, 12f, Theme.TEXT_PRIMARY)
            tx += 18f
        }
        text(label, tx, b.y + b.height / 2f - 12f * 0.39f - 0.5f, 12f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        hits += b to action
    }

    /**
     * 进度条：[fraction] 为 0..1 时按比例填充；为 null（不知道总量）时一段红色来回滑动，表示还在加载。
     */
    fun progressBar(b: LayoutBounds, fraction: Float?) {
        ctx.drawShape(b, ShapeStyle(Theme.TRACK, b.height / 2f))
        if (fraction != null) {
            val w = b.width * fraction.coerceIn(0f, 1f)
            if (w > 0.5f) ctx.drawShape(LayoutBounds(b.x, b.y, max(b.height, w), b.height), ShapeStyle(RED, b.height / 2f))
            return
        }
        val t = (System.currentTimeMillis() % 1400L) / 1400f
        val e = if (t < 0.5f) 2f * t * t else 1f - (-2f * t + 2f) * (-2f * t + 2f) / 2f
        val seg = b.width * 0.35f
        val start = -seg + (b.width + seg) * e
        val l = max(0f, start)
        val r = min(b.width, start + seg)
        if (r - l > 0.5f) ctx.drawShape(LayoutBounds(b.x + l, b.y, r - l, b.height), ShapeStyle(RED, b.height / 2f))
    }

    /** 每个开关自己的弹簧（按 [toggleSwitch] 的 key 记） */
    private val switchAnim = HashMap<Any, Spring>()

    /**
     * iOS 风格开关，动画按 [key]（比如这个开关对应的设置值）记：圆钮用弹簧滑过去，稍微冲过一点再回来，
     * 滑动时沿运动方向拉长一点（液体感），底色在灰和红之间渐变。
     */
    fun toggleSwitch(b: LayoutBounds, on: Boolean, clip: LayoutBounds, key: Any, action: () -> Unit) {
        val target = if (on) 1f else 0f
        val anim = switchAnim.getOrPut(key) { Spring(380f, 24f, target) }
        val p = anim.tick(target)
        val pc = p.coerceIn(0f, 1f)
        val off = Color(1f, 1f, 1f, if (hover(b)) 0.24f else 0.16f)
        val fill = Color(off.r + (RED.r - off.r) * pc, off.g + (RED.g - off.g) * pc, off.b + (RED.b - off.b) * pc, off.a + (RED.a - off.a) * pc)
        ctx.drawShape(b, ShapeStyle(fill, b.height / 2f))
        val k = b.height - 4f
        val stretch = min(6f, abs(anim.v) * 0.9f)
        val travel = b.width - 4f - k
        val kx = b.x + 2f + travel * p.coerceIn(-0.08f, 1.08f) - (if (anim.v > 0f) stretch else 0f)
        ctx.drawShape(LayoutBounds(kx, b.y + 2f, k + stretch, k), ShapeStyle(Color(1f, 1f, 1f, 1f), k / 2f))
        hits += b.expand(4f, 4f).intersect(clip) to action
    }

    // ---------------------------------------------------------------- 动画
    //   右侧内容：标题从右边 12px 滑入淡入（320ms），条目从下面 18px 升起淡入（380ms，每个晚 35ms）

    fun easeOut(t: Float): Float {
        val u = 1f - t.coerceIn(0f, 1f)
        return 1f - u * u * u
    }

    /** 指数缓动：每帧往 target 靠近，time 越大越慢 */
    fun approach(pos: Float, target: Float, timeMs: Float): Float = pos + (target - pos) * (1f - exp(-frameDt / timeMs))

    /** 把滚动位置缓动到 target；跳得太远（定位、拖滚动条、Home/End）直接到位，免得中间几百行封面全去下载 */
    fun easeScroll(pos: Float, target: Int, snapRows: Int): Float {
        if (abs(pos - target) > snapRows) return target.toFloat()
        val next = approach(pos, target.toFloat(), 70f)
        return if (abs(next - target) < 0.002f) target.toFloat() else next
    }

    fun pageProgress(delayMs: Float, durMs: Float): Float =
        easeOut((System.currentTimeMillis() - pageAt - delayMs) / durMs)

    inline fun shifted(dx: Float, dy: Float, alpha: Float, block: () -> Unit) {
        if (dx == 0f && dy == 0f && alpha >= 1f) {
            block()
            return
        }
        ctx.pushTranslate(dx, dy, 0f)
        ctx.pushOpacity(alpha)
        mt.shiftX += dx
        mt.shiftY += dy
        try {
            block()
        } finally {
            mt.shiftX -= dx
            mt.shiftY -= dy
            ctx.popOpacity()
            ctx.popTransform()
        }
    }

    /** 页面标题区：从右边滑入 */
    inline fun headerAnim(block: () -> Unit) {
        val p = pageProgress(0f, 320f)
        shifted((1f - p) * 12f, 0f, p, block)
    }

    /** 第 i 个条目：从下面升起，逐个错开 */
    inline fun itemAnim(i: Int, block: () -> Unit) {
        val p = pageProgress(min(i, 14) * 35f, 380f)
        shifted(0f, (1f - p) * 18f, p, block)
    }
}
