package me.sorihiko.dango.lyrics

import me.sorihiko.dango.modern.Gl
import me.sorihiko.dango.modern.Imm

import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30

import java.nio.ByteBuffer

/**
 * 离屏后期处理的公用零件（OpenGL 3.2 core）：顶点着色器、逐级缩小 / 放大的模糊着色器、
 * 编译链接、建贴图和帧缓冲、恢复帧缓冲、全屏矩形。
 * [DeepGlow]（歌词发光）和 [GlassText]（玻璃字）共用；
 * [me.sorihiko.dango.ui.glass.GlassBackdrop] 只用 [quad]。只能在渲染线程调用。
 */
internal object PostFx {
    private const val GL_RGBA16F = 0x881A

    // OpenGL 3.2 core 版本（内容和 1.8.9 版一样）
    const val VERT = """
#version 150
in vec2 a_Pos;
in vec2 a_UV;
out vec2 v_UV;
void main() {
    v_UV = a_UV;
    gl_Position = vec4(a_Pos, 0.0, 1.0);
}
"""

    // 缩小：中心 + 四个角（双重 Kawase 下采样），顺便做一次模糊
    const val DOWN = """
#version 150
in vec2 v_UV;
out vec4 fragColor;
uniform sampler2D tex;
uniform vec2 texel;
void main() {
    vec2 uv = v_UV;
    vec4 c = texture(tex, uv) * 4.0;
    c += texture(tex, uv - texel);
    c += texture(tex, uv + texel);
    c += texture(tex, uv + vec2(texel.x, -texel.y));
    c += texture(tex, uv + vec2(-texel.x, texel.y));
    fragColor = c / 8.0;
}
"""

    // 放大：8 点帐篷滤波，乘上"扩散"系数后叠加到上一级
    const val UP = """
#version 150
in vec2 v_UV;
out vec4 fragColor;
uniform sampler2D tex;
uniform vec2 texel;
uniform float intensity;
void main() {
    vec2 uv = v_UV;
    vec4 s = texture(tex, uv + vec2(-2.0 * texel.x, 0.0));
    s += texture(tex, uv + vec2(2.0 * texel.x, 0.0));
    s += texture(tex, uv + vec2(0.0, -2.0 * texel.y));
    s += texture(tex, uv + vec2(0.0, 2.0 * texel.y));
    s += texture(tex, uv + vec2(-texel.x, texel.y)) * 2.0;
    s += texture(tex, uv + vec2(texel.x, texel.y)) * 2.0;
    s += texture(tex, uv + vec2(texel.x, -texel.y)) * 2.0;
    s += texture(tex, uv + vec2(-texel.x, -texel.y)) * 2.0;
    fragColor = s / 12.0 * intensity;
}
"""

    private fun compile(label: String, type: Int, src: String): Int {
        val id = GL20.glCreateShader(type)
        GL20.glShaderSource(id, src)
        GL20.glCompileShader(id)
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            val log = GL20.glGetShaderInfoLog(id, 4096)
            GL20.glDeleteShader(id)
            error("$label shader compile failed: $log")
        }
        return id
    }

    /** 用公用的顶点着色器 [VERT] 编译、链接一个程序；[label] 只用在出错信息里 */
    fun program(label: String, frag: String): Int {
        val vs = compile(label, GL20.GL_VERTEX_SHADER, VERT)
        val fs = compile(label, GL20.GL_FRAGMENT_SHADER, frag)
        val p = GL20.glCreateProgram()
        GL20.glAttachShader(p, vs)
        GL20.glAttachShader(p, fs)
        GL20.glBindAttribLocation(p, Imm.ATTR_POS, "a_Pos")
        GL20.glBindAttribLocation(p, Imm.ATTR_UV, "a_UV")
        GL20.glLinkProgram(p)
        GL20.glDeleteShader(vs)
        GL20.glDeleteShader(fs)
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            error("$label shader link failed: " + GL20.glGetProgramInfoLog(p, 4096))
        }
        return p
    }

    /** 线性过滤、边缘钳制的空贴图；[hdr] = 半精度浮点（叠加不会在 1.0 截断、没有色带），否则 8 位 */
    fun newTexture(w: Int, h: Int, hdr: Boolean): Int {
        val id = Gl.genTexture()
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
        Gl.withDefaultUnpack {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, if (hdr) GL_RGBA16F else GL11.GL_RGBA8, w, h, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, null as ByteBuffer?)
        }
        return id
    }

    /** 给贴图配一个帧缓冲；原来绑着的读、写帧缓冲会恢复 */
    fun newFbo(tex: Int): Int {
        val prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING)
        val prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING)
        val fbo = GL30.glGenFramebuffers()
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo)
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tex, 0)
        restoreFramebuffers(prevDraw, prevRead)
        return fbo
    }

    /** 读、写分开恢复：光影可能读一个、写另一个，用 GL_FRAMEBUFFER 一起绑回去会把读的那个换掉（#53） */
    fun restoreFramebuffers(draw: Int, read: Int) {
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw)
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read)
    }

    /** 铺满整个目标的矩形（位置 -1..1，贴图坐标 0..1） */
    fun quad() {
        Imm.begin()
        Imm.tex(0f, 0f); Imm.vertex(-1f, -1f)
        Imm.tex(1f, 0f); Imm.vertex(1f, -1f)
        Imm.tex(1f, 1f); Imm.vertex(1f, 1f)
        Imm.tex(0f, 1f); Imm.vertex(-1f, 1f)
        Imm.end()
    }
}
