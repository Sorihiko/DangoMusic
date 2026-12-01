package me.sorihiko.dango.lyrics

import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL20

/**
 * 歌词后处理共用的几样东西：全屏顶点着色器、逐级缩小 / 放大的模糊着色器、着色器的编译和链接、铺满屏幕的四边形。
 * [DeepGlow]（发光）和 [GlassText]（玻璃字）都用；GlassBackdrop 只用 [quad]。
 * 只能在渲染线程调用。
 */
internal object PostFx {

    const val VERT = """
#version 120
void main() {
    gl_TexCoord[0] = gl_MultiTexCoord0;
    gl_Position = gl_Vertex;
}
"""

    // 缩小：中心 + 四个角（双重 Kawase 下采样），顺便做一次模糊
    const val DOWN = """
#version 120
uniform sampler2D tex;
uniform vec2 texel;
void main() {
    vec2 uv = gl_TexCoord[0].xy;
    vec4 c = texture2D(tex, uv) * 4.0;
    c += texture2D(tex, uv - texel);
    c += texture2D(tex, uv + texel);
    c += texture2D(tex, uv + vec2(texel.x, -texel.y));
    c += texture2D(tex, uv + vec2(-texel.x, texel.y));
    gl_FragColor = c / 8.0;
}
"""

    // 放大：8 点帐篷滤波，乘上"扩散"系数后叠加到上一级
    const val UP = """
#version 120
uniform sampler2D tex;
uniform vec2 texel;
uniform float intensity;
void main() {
    vec2 uv = gl_TexCoord[0].xy;
    vec4 s = texture2D(tex, uv + vec2(-2.0 * texel.x, 0.0));
    s += texture2D(tex, uv + vec2(2.0 * texel.x, 0.0));
    s += texture2D(tex, uv + vec2(0.0, -2.0 * texel.y));
    s += texture2D(tex, uv + vec2(0.0, 2.0 * texel.y));
    s += texture2D(tex, uv + vec2(-texel.x, texel.y)) * 2.0;
    s += texture2D(tex, uv + vec2(texel.x, texel.y)) * 2.0;
    s += texture2D(tex, uv + vec2(texel.x, -texel.y)) * 2.0;
    s += texture2D(tex, uv + vec2(-texel.x, -texel.y)) * 2.0;
    gl_FragColor = s / 12.0 * intensity;
}
"""

    /** 编译一个着色器；[label] 是报错信息开头的名字 */
    private fun compile(type: Int, src: String, label: String): Int {
        val id = GL20.glCreateShader(type)
        // LWJGL 2 的字符串重载会截掉中文字符的高字节，“一”会变成 NUL，让驱动提前读到源码末尾。
        // 其余着色器也走字节缓冲；这里明确用 UTF-8，保留中文注释且不引入中途终止符。
        val bytes = src.toByteArray(Charsets.UTF_8)
        val source = BufferUtils.createByteBuffer(bytes.size)
        source.put(bytes).flip()
        GL20.glShaderSource(id, source)
        GL20.glCompileShader(id)
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            val log = GL20.glGetShaderInfoLog(id, 4096)
            GL20.glDeleteShader(id)
            error("$label shader compile failed: $log")
        }
        return id
    }

    /** 用 [VERT] 和片元着色器 [frag] 链接出一个程序 */
    fun program(frag: String, label: String): Int {
        val vs = compile(GL20.GL_VERTEX_SHADER, VERT, label)
        val fs = compile(GL20.GL_FRAGMENT_SHADER, frag, label)
        val p = GL20.glCreateProgram()
        GL20.glAttachShader(p, vs)
        GL20.glAttachShader(p, fs)
        GL20.glLinkProgram(p)
        GL20.glDeleteShader(vs)
        GL20.glDeleteShader(fs)
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            error("$label shader link failed: " + GL20.glGetProgramInfoLog(p, 4096))
        }
        return p
    }

    /** 铺满 -1..1 的四边形，贴图坐标 0..1 */
    fun quad() {
        GL11.glBegin(GL11.GL_QUADS)
        GL11.glTexCoord2f(0f, 0f); GL11.glVertex2f(-1f, -1f)
        GL11.glTexCoord2f(1f, 0f); GL11.glVertex2f(1f, -1f)
        GL11.glTexCoord2f(1f, 1f); GL11.glVertex2f(1f, 1f)
        GL11.glTexCoord2f(0f, 1f); GL11.glVertex2f(-1f, 1f)
        GL11.glEnd()
    }
}
