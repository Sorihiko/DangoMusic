package me.sorihiko.dango.music

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 频谱（播放器界面的可视化用）：解码时每攒够 [N] 个采样做一次 FFT，按对数分成 [BANDS] 段，
 * 和鼓点一样按歌曲内时间记下来，界面按当前播放位置来取。
 */
object Spectrum {
    const val BANDS = 32
    private const val N = 1024
    /** 留多少帧：解码比播放早不到一秒，几秒足够 */
    private const val KEEP = 320

    private class Frame(val timeMs: Long, val bands: FloatArray)
    private val frames = ArrayDeque<Frame>()

    private val window = FloatArray(N) { (0.5 - 0.5 * cos(2.0 * PI * it / (N - 1))).toFloat() }
    private val cosT = FloatArray(N / 2) { cos(2.0 * PI * it / N).toFloat() }
    private val sinT = FloatArray(N / 2) { sin(2.0 * PI * it / N).toFloat() }
    private val rev = IntArray(N) { i ->
        var r = 0
        var v = i
        var bit = 1
        while (bit < N) {
            r = (r shl 1) or (v and 1)
            v = v shr 1
            bit = bit shl 1
        }
        r
    }
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private var edgesRate = 0
    private val edges = IntArray(BANDS + 1)

    // 攒够 N 个采样才做一次 FFT（各种格式一帧的长度不一样：Vorbis 可能只有 128 个，FLAC 有 4608 个）
    private val acc = FloatArray(N)
    private var fill = 0
    private var accTimeMs = 0L
    /** 换歌 / 拖进度之后，攒到一半的那一块作废 */
    @Volatile private var reset = false

    fun clear() {
        synchronized(frames) { frames.clear() }
        reset = true
    }

    /** 每一段从第几个频点开始：45 Hz 到 14 kHz 按对数分，低频每段至少一个频点 */
    private fun computeEdges(rate: Int) {
        edgesRate = rate
        val lo = 45.0
        val hi = min(14000.0, rate / 2.0 * 0.95)
        for (b in 0..BANDS) {
            val f = lo * (hi / lo).pow(b.toDouble() / BANDS)
            val bin = (f * N / rate).roundToInt().coerceIn(1, N / 2 - 1)
            edges[b] = if (b == 0) bin else max(edges[b - 1] + 1, bin).coerceAtMost(N / 2)
        }
    }

    /**
     * 解码线程调用：[pcm] 是交错的 16 位采样，[timeMs] 是这一块开头在歌里的时间。
     * 换歌的瞬间新旧两个解码线程可能同时进来，所以整个方法加锁
     */
    @Synchronized
    fun push(timeMs: Long, pcm: ShortArray, len: Int, channels: Int, rate: Int) {
        val ch = channels.coerceAtLeast(1)
        val total = len / ch
        if (total <= 0 || rate <= 0) return
        if (rate != edgesRate) computeEdges(rate)
        if (reset) {
            reset = false
            fill = 0
        }
        for (i in 0 until total) {
            var sum = 0f
            val at = i * ch
            for (c in 0 until ch) sum += pcm[at + c].toFloat()
            if (fill == 0) accTimeMs = timeMs + i * 1000L / rate
            acc[fill++] = sum / (ch * 32768f)
            if (fill == N) {
                fill = 0
                analyse()
            }
        }
    }

    /** 对攒好的 N 个采样做一次 FFT，按段取峰值，记成一帧 */
    private fun analyse() {
        val full = (N / 4f) * (N / 4f)   // 满幅正弦波加窗后的能量
        for (i in 0 until N) {
            re[rev[i]] = acc[i] * window[i]
            im[rev[i]] = 0f
        }
        fft()
        val out = FloatArray(BANDS)
        for (b in 0 until BANDS) {
            var peak = 0f
            val to = max(edges[b] + 1, edges[b + 1])
            for (k in edges[b] until min(to, N / 2)) {
                val m = re[k] * re[k] + im[k] * im[k]
                if (m > peak) peak = m
            }
            // 高频本来就弱，往上每段多补一点，画出来才不会只有左边在动
            val db = 10f * log10(peak / full + 1e-9f) + b * 0.5f
            out[b] = ((db + 50f) / 50f).coerceIn(0f, 1f)
        }
        synchronized(frames) {
            frames.addLast(Frame(accTimeMs, out))
            while (frames.size > KEEP) frames.removeFirst()
        }
    }

    private fun fft() {
        var size = 2
        while (size <= N) {
            val half = size / 2
            val step = N / size
            var i = 0
            while (i < N) {
                var k = 0
                for (j in i until i + half) {
                    val wr = cosT[k]
                    val wi = -sinT[k]
                    val tr = re[j + half] * wr - im[j + half] * wi
                    val ti = re[j + half] * wi + im[j + half] * wr
                    re[j + half] = re[j] - tr
                    im[j + half] = im[j] - ti
                    re[j] += tr
                    im[j] += ti
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
    }

    /** 歌放到 [posMs] 时的频谱，写进 [out]（每段 0..1）；这个位置没有数据（没在放 / 刚拖了进度）返回 false */
    fun at(posMs: Long, out: FloatArray): Boolean {
        synchronized(frames) {
            var best: Frame? = null
            for (f in frames) {
                if (f.timeMs <= posMs) best = f else break
            }
            val frame = best ?: return false
            if (posMs - frame.timeMs > 250L) return false
            System.arraycopy(frame.bands, 0, out, 0, min(out.size, BANDS))
            return true
        }
    }
}
