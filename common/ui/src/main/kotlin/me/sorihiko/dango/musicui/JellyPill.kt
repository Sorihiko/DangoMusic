package me.sorihiko.dango.musicui

import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.Theme

import kotlin.math.max
import kotlin.math.min

/**
 * 竖着排的列表里的"果冻"选中块（歌单列表、设置的分类栏）：一块液态玻璃垫在选中的那一行下面，
 * 换选中项时上下两条边分开动，前面那条边 220ms、后面那条 380ms，拉伸着滑过去。
 *
 * 用法：每帧先 [draw]（画在各行的下面，用的是上一帧记下的位置），画到选中的那一行时 [aim]。
 */
internal class JellyPill {
    private var aimKey = ""
    private var aimRect: LayoutBounds? = null

    private var key = ""
    private var top = 0f
    private var bot = 0f
    private var alpha = 0f
    private var fromTop = 0f
    private var fromBot = 0f
    private var at = 0L
    private var down = false

    /** 这一帧选中的行在哪：[key] 认出是不是换了一项，[rect] 是它的位置 */
    fun aim(key: String, rect: LayoutBounds) {
        aimKey = key
        aimRect = rect
    }

    /** 画选中块：横向从 [x] 起、宽 [width]。上一帧没有选中的行（没 [aim]）就淡出 */
    fun draw(ui: Ui, x: Float, width: Float) {
        val now = System.currentTimeMillis()
        val tgt = aimRect
        val k = aimKey
        aimRect = null
        aimKey = ""
        if (tgt != null) {
            if (alpha < 0.02f || key.isEmpty()) {
                top = tgt.y
                bot = tgt.bottom
                key = k
                at = 0L
            } else if (k != key) {
                fromTop = top
                fromBot = bot
                down = tgt.y > top
                at = now
                key = k
            }
            if (at != 0L) {
                val e = (now - at).toFloat()
                val pt = e / (if (down) 380f else 220f)
                val pb = e / (if (down) 220f else 380f)
                top = fromTop + (tgt.y - fromTop) * ui.easeOut(pt)
                bot = fromBot + (tgt.bottom - fromBot) * ui.easeOut(pb)
                if (pt >= 1f && pb >= 1f) at = 0L
            } else {
                top = tgt.y
                bot = tgt.bottom
            }
            alpha = min(1f, alpha + ui.frameDt / 120f)
        } else {
            alpha = max(0f, alpha - ui.frameDt / 120f)
            if (alpha <= 0f) key = ""
        }
        if (alpha > 0.01f && bot - top > 2f) {
            ui.ctx.pushOpacity(alpha)
            ui.ctx.drawGlass(LayoutBounds(x, top, width, bot - top), Theme.GLASS_SELECTION)
            ui.ctx.popOpacity()
        }
    }
}
