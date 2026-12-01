package me.sorihiko.dango.lyrics

import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.gfx.GlowPass
import me.sorihiko.dango.modern.Gl
import me.sorihiko.dango.modern.GlState

import net.minecraft.client.Minecraft
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30

import kotlin.math.max

/**
 * 类似 AE Deep Glow 的发光：
 *   1. 把要发光的东西（歌词）单独画到一张离屏画布（mask）上
 *   2. 逐级缩小到 1/2、1/4 … 1/128（每级做一次模糊）
 *   3. 再从最小一级逐级放大叠回来 —— 小级别给出很大很柔的光晕，大级别给出贴着字的亮边，
 *      叠在一起就是"中心很亮、往外慢慢衰减"的物理感光晕
 *   4. 用指数色调映射叠加到画面上：越亮的地方越接近白色（字芯发白），边缘是饱和的颜色
 *
 * 用法：begin() → 画要发光的内容 → end(...)，之后再正常画一遍清晰的本体。
 * 只能在渲染线程调用；画布状态会自己保存 / 恢复当前帧缓冲和视口。
 */
class DeepGlow : GlowPass {

    private companion object {
        const val LEVELS = 7

        // 合成：指数色调映射（亮处趋向白色）。
        // 画面只能存 0～255 的整数：直接舍入的话，光晕最外圈（不到 1/255）全变成 0，在暗的天空上能看到一条边。
        // 所以按概率进位：0.3/255 的地方有 30% 的像素是 1/255，光晕以细颗粒慢慢淡出；完全没光的地方仍然是 0
        const val COMPOSITE = """
#version 150
in vec2 v_UV;
out vec4 fragColor;
uniform sampler2D tex;
uniform vec3 tint;
uniform float exposure;
float rand(vec2 co) { return fract(sin(dot(co, vec2(12.9898, 78.233))) * 43758.5453); }
void main() {
    vec4 g = texture(tex, v_UV);
    vec3 energy = g.rgb * tint * exposure;
    vec3 c = vec3(1.0) - exp(-energy);
    c = floor(c * 255.0 + rand(gl_FragCoord.xy)) / 255.0;
    // 透明度跟着亮度走：叠在实心画面上时（加法混合）没区别，叠在透明的离屏贴图上时（26.x 选 Vulkan）没光的地方保持透明
    fragColor = vec4(c, max(c.r, max(c.g, c.b)));
}
"""
    }

    private var progDown = 0
    private var progUp = 0
    private var progComp = 0
    private var failed = false

    private var width = 0
    private var height = 0
    private var maskTex = 0
    private var maskFbo = 0
    private val levelTex = IntArray(LEVELS)
    private val levelFbo = IntArray(LEVELS)
    private val levelW = IntArray(LEVELS)
    private val levelH = IntArray(LEVELS)

    private var savedFbo = 0
    private var savedReadFbo = 0
    private val savedViewport = BufferUtils.createIntBuffer(16)
    private val savedClear = BufferUtils.createFloatBuffer(16)
    private var active = false

    override val available: Boolean get() = !failed

    /** 出错后整局关掉发光（日志里会写原因），保证歌词本身照常显示 */
    override fun disable(reason: Throwable) {
        if (!failed) DangoLogger.warn("DeepGlow disabled after error: {}", reason.toString())
        failed = true
        abort()
    }

    // ---------------------------------------------------------------- 初始化

    private fun program(frag: String): Int = PostFx.program("DeepGlow", frag)

    private fun ensurePrograms(): Boolean {
        if (failed) return false
        if (progComp != 0) return true
        return try {
            progDown = program(PostFx.DOWN)
            progUp = program(PostFx.UP)
            progComp = program(COMPOSITE)
            true
        } catch (e: Throwable) {
            DangoLogger.warn("DeepGlow disabled: {}", e.toString())
            failed = true
            false
        }
    }

    /** 半精度浮点贴图光晕更细腻（没有色带）；显卡不支持就退回 8 位 */
    private val floatFormat = true   // OpenGL 3.0 起一定支持

    private fun release() {
        if (maskTex != 0) Gl.deleteTexture(maskTex)
        if (maskFbo != 0) GL30.glDeleteFramebuffers(maskFbo)
        for (i in 0 until LEVELS) {
            if (levelTex[i] != 0) Gl.deleteTexture(levelTex[i])
            if (levelFbo[i] != 0) GL30.glDeleteFramebuffers(levelFbo[i])
            levelTex[i] = 0
            levelFbo[i] = 0
        }
        maskTex = 0
        maskFbo = 0
    }

    private fun ensureTargets(w: Int, h: Int) {
        if (w == width && h == height && maskFbo != 0) return
        release()
        width = w
        height = h
        maskTex = PostFx.newTexture(w, h, false)
        maskFbo = PostFx.newFbo(maskTex)
        var lw = w
        var lh = h
        for (i in 0 until LEVELS) {
            lw = max(1, lw / 2)
            lh = max(1, lh / 2)
            levelW[i] = lw
            levelH[i] = lh
            levelTex[i] = PostFx.newTexture(lw, lh, floatFormat)
            levelFbo[i] = PostFx.newFbo(levelTex[i])
        }
    }

    // ---------------------------------------------------------------- 使用

    /** 开始往发光画布上画。返回 false 表示用不了（着色器编译失败等），这时直接跳过发光 */
    override fun begin(): Boolean {
        me.sorihiko.dango.modern.Imm.flush()
        me.sorihiko.dango.modern.Gl.forget()
        if (!ensurePrograms()) return false
        val window = Minecraft.getInstance().window
        val w = window.width
        val h = window.height
        if (w <= 0 || h <= 0) return false

        savedFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING)
        savedReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING)
        savedViewport.clear()
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, savedViewport)

        val prevTex = Gl.currentTexture()
        ensureTargets(w, h)
        Gl.bindTexture(prevTex)

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, maskFbo)
        GL11.glViewport(0, 0, w, h)
        // 原版可能留着裁剪 / 颜色写入遮罩没关，会让清空只清一部分
        Gl.scissor(false)
        Gl.colorMask(true, true, true, true)
        // 清空画布要临时把清屏颜色设成透明黑，清完马上改回去：
        // MC 每帧开头用这个颜色（天空 / 雾的颜色）清屏，它自己缓存着值，不改回去的话远处会露出一圈黑色
        savedClear.clear()
        GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, savedClear)
        GL11.glClearColor(0f, 0f, 0f, 0f)
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT)
        GL11.glClearColor(savedClear.get(0), savedClear.get(1), savedClear.get(2), savedClear.get(3))
        active = true
        return true
    }

    /**
     * 把画布做成光晕，叠加到原来的帧缓冲上。
     * @param r g b    光晕颜色（乘在内容本身的颜色上）
     * @param exposure 亮度
     * @param spread   0..1，越大光晕越大越柔
     */
    override fun end(r: Float, g: Float, b: Float, exposure: Float, spread: Float) {
        if (!active) return
        me.sorihiko.dango.modern.Perf.begin("glow")
        try { endNow(r, g, b, exposure, spread) } finally { me.sorihiko.dango.modern.Perf.end("glow") }
    }

    private fun endNow(r: Float, g: Float, b: Float, exposure: Float, spread: Float) {
        me.sorihiko.dango.modern.Imm.flush()
        me.sorihiko.dango.modern.Gl.forget()
        active = false
        // 先切回原来的帧缓冲再记状态：最后恢复的应该是原来的画面，而不是发光画布
        PostFx.restoreFramebuffers(savedFbo, savedReadFbo)
        GL11.glViewport(savedViewport.get(0), savedViewport.get(1), savedViewport.get(2), savedViewport.get(3))
        val state = GlState()
        Gl.depthTest(false)
        Gl.cull(false)
        Gl.scissor(false)
        Gl.activeTexture(GL13.GL_TEXTURE0)

        // 逐级缩小
        Gl.blend(false)
        GL20.glUseProgram(progDown)
        GL20.glUniform1i(GL20.glGetUniformLocation(progDown, "tex"), 0)
        val texelDown = GL20.glGetUniformLocation(progDown, "texel")
        var srcTex = maskTex
        var srcW = width
        var srcH = height
        for (i in 0 until LEVELS) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, levelFbo[i])
            GL11.glViewport(0, 0, levelW[i], levelH[i])
            Gl.bindTexture(srcTex)
            GL20.glUniform2f(texelDown, 1f / srcW, 1f / srcH)
            PostFx.quad()
            srcTex = levelTex[i]
            srcW = levelW[i]
            srcH = levelH[i]
        }

        // 逐级放大并叠加（加法混合）
        Gl.blend(true)
        Gl.blendFunc(GL11.GL_ONE, GL11.GL_ONE)
        GL20.glUseProgram(progUp)
        GL20.glUniform1i(GL20.glGetUniformLocation(progUp, "tex"), 0)
        val texelUp = GL20.glGetUniformLocation(progUp, "texel")
        GL20.glUniform1f(GL20.glGetUniformLocation(progUp, "intensity"), 0.55f + spread.coerceIn(0f, 1f) * 0.6f)
        for (i in LEVELS - 2 downTo 0) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, levelFbo[i])
            GL11.glViewport(0, 0, levelW[i], levelH[i])
            Gl.bindTexture(levelTex[i + 1])
            GL20.glUniform2f(texelUp, 1f / levelW[i + 1], 1f / levelH[i + 1])
            PostFx.quad()
        }

        // 合成到原来的画面上（加法混合）
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, savedFbo)
        GL11.glViewport(savedViewport.get(0), savedViewport.get(1), savedViewport.get(2), savedViewport.get(3))
        GL20.glUseProgram(progComp)
        GL20.glUniform1i(GL20.glGetUniformLocation(progComp, "tex"), 0)
        GL20.glUniform3f(GL20.glGetUniformLocation(progComp, "tint"), r, g, b)
        GL20.glUniform1f(GL20.glGetUniformLocation(progComp, "exposure"), exposure)
        Gl.blendFunc(GL11.GL_ONE, GL11.GL_ONE)
        Gl.bindTexture(levelTex[0])
        PostFx.quad()

        state.restore()   // 原样恢复（帧缓冲、视口、混合、着色器、贴图）
    }

    /** 中途出错时保证切回原来的帧缓冲 */
    fun abort() {
        me.sorihiko.dango.modern.Imm.flush()
        me.sorihiko.dango.modern.Gl.forget()
        if (!active) return
        active = false
        PostFx.restoreFramebuffers(savedFbo, savedReadFbo)
        GL11.glViewport(savedViewport.get(0), savedViewport.get(1), savedViewport.get(2), savedViewport.get(3))
    }
}
