package me.sorihiko.dango.musicui

import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.utils.Color

import java.awt.image.BufferedImage
import kotlin.math.exp
import kotlin.math.max

/**
 * 播放器界面的强调色：跟着当前歌曲的封面走（取封面里最鲜艳的那个色相），换歌时慢慢渐变过去。
 * 没有封面、或者封面是黑白的，用默认的红色。
 */
internal object Accent {
    val DEFAULT: Color = Color.fromHex("#FF375F")

    /** 这一帧的强调色（[tick] 里更新；别人拿去只读，不要改它的字段） */
    @Volatile var color: Color = DEFAULT
        private set

    /** 封面里第二显眼的颜色（主页封面后面那团光用它配色）；封面只有一种颜色时和 [color] 一样 */
    @Volatile var second: Color = DEFAULT
        private set

    private var key = ""
    private var resolved = true
    private var pendingSince = 0L
    private var target = DEFAULT
    private var cr = DEFAULT.r
    private var cg = DEFAULT.g
    private var cb = DEFAULT.b
    private var target2 = DEFAULT
    private var sr = DEFAULT.r
    private var sg = DEFAULT.g
    private var sb = DEFAULT.b

    /** 每帧调一次；[dtMs] 是这一帧的毫秒数 */
    fun tick(dtMs: Float) {
        val t = MusicPlayer.shownTrack
        val k = t?.key ?: ""
        if (k != key) {
            key = k
            resolved = t == null
            pendingSince = System.currentTimeMillis()
            if (t == null) { target = DEFAULT; target2 = DEFAULT }
        }
        if (!resolved && t != null) {
            CoverCache.track(t)   // 还没下载的话顺便触发下载
            val img = CoverCache.image("t:" + t.key)
            if (img != null) {
                val picked = try { pick(img) } catch (_: Exception) { null }
                target = picked?.first ?: DEFAULT
                target2 = picked?.second ?: target
                resolved = true
            } else if (System.currentTimeMillis() - pendingSince > 5000L) {
                // 封面一直没来：先回到默认色，来了再换
                target = DEFAULT
                target2 = DEFAULT
            }
        }
        val f = 1f - exp(-dtMs / 260f)
        cr += (target.r - cr) * f
        cg += (target.g - cg) * f
        cb += (target.b - cb) * f
        color = Color(cr, cg, cb, 1f)
        sr += (target2.r - sr) * f
        sg += (target2.g - sg) * f
        sb += (target2.b - sb) * f
        second = Color(sr, sg, sb, 1f)
    }

    /**
     * 封面里最鲜艳的色相，和离它够远的第二个色相（没有就还是第一个），
     * 都调成在深色界面上既显眼、上面又能放白字的亮度；黑白封面返回 null
     */
    private fun pick(img: BufferedImage): Pair<Color, Color>? {
        val bins = 24
        val wt = DoubleArray(bins)
        val rs = DoubleArray(bins)
        val gs = DoubleArray(bins)
        val bs = DoubleArray(bins)
        val hsb = FloatArray(3)
        val step = max(1, img.width / 48)
        var total = 0.0
        var count = 0
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val argb = img.getRGB(x, y)
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                java.awt.Color.RGBtoHSB(r, g, b, hsb)
                count++
                if (hsb[1] > 0.18f && hsb[2] > 0.18f) {
                    val w = (hsb[1] * hsb[1] * hsb[2]).toDouble()
                    val k = (hsb[0] * bins).toInt().coerceIn(0, bins - 1)
                    wt[k] += w
                    rs[k] += r * w
                    gs[k] += g * w
                    bs[k] += b * w
                    total += w
                }
                x += step
            }
            y += step
        }
        if (count == 0 || total / count < 0.012) return null
        var best = 0
        var bestScore = -1.0
        for (k in 0 until bins) {
            val score = wt[k] + 0.5 * (wt[(k + 1) % bins] + wt[(k + bins - 1) % bins])
            if (score > bestScore) {
                bestScore = score
                best = k
            }
        }
        // 第二个颜色：离第一个至少隔 4 格（60°），分量不能太小
        var other = -1
        var otherScore = bestScore * 0.18
        for (k in 0 until bins) {
            val d = Math.abs(k - best).let { if (it > bins / 2) bins - it else it }
            // 自己这一格没有颜色的不算：不然光靠邻格（可能就是被排除的那几格）凑出分数，颜色却是凭空算出来的
            if (d < 4 || wt[k] <= 0.0) continue
            val score = wt[k] + 0.5 * (wt[(k + 1) % bins] + wt[(k + bins - 1) % bins])
            if (score > otherScore) {
                otherScore = score
                other = k
            }
        }
        fun tuned(k: Int): Color {
            val w = wt[k].coerceAtLeast(1e-6)
            java.awt.Color.RGBtoHSB((rs[k] / w).toInt().coerceIn(0, 255), (gs[k] / w).toInt().coerceIn(0, 255), (bs[k] / w).toInt().coerceIn(0, 255), hsb)
            val rgb = java.awt.Color.HSBtoRGB(hsb[0], hsb[1].coerceIn(0.52f, 0.82f), hsb[2].coerceIn(0.92f, 1f))
            var r = ((rgb shr 16) and 0xFF) / 255f
            var g = ((rgb shr 8) and 0xFF) / 255f
            var b = (rgb and 0xFF) / 255f
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            if (luma > 0.60f) {
                // 太亮（黄、青）：压暗一点，上面的白字才看得清
                val k2 = 0.60f / luma
                r *= k2; g *= k2; b *= k2
            } else if (luma < 0.30f) {
                // 太暗（深蓝、紫）：掺一点白，当文字颜色时才看得清
                val k2 = (0.30f - luma) / (1f - luma)
                r += (1f - r) * k2; g += (1f - g) * k2; b += (1f - b) * k2
            }
            return Color(r, g, b, 1f)
        }
        val first = tuned(best)
        return first to (if (other >= 0) tuned(other) else first)
    }
}
