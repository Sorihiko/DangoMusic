package me.sorihiko.dango.module.impls.music

/**
 * 打开聊天栏拖 HUD（灵动岛、歌曲卡片）时，同一次按下只让一个东西跟着走：
 * 叠在一起时不会一起被拖走，拖着一个经过另一个时也不会把它带上。只在渲染线程用
 */
internal object HudDrag {
    private var owner: Any? = null

    /**
     * 灵动岛上一帧画在哪（窗口像素，x / y / 宽 / 高）；没画就是 null。
     * 它画在歌曲卡片上面：两个叠在一起时，在灵动岛上按下拖的是灵动岛
     */
    var island: FloatArray? = null

    /** 窗口像素 ([x], [y]) 是不是在灵动岛上 */
    fun onIsland(x: Float, y: Float): Boolean {
        val r = island ?: return false
        return x >= r[0] && x <= r[0] + r[2] && y >= r[1] && y <= r[1] + r[3]
    }

    /** 没人在拖就归 [who]；返回 [who] 现在是不是在拖的那个 */
    fun claim(who: Any): Boolean {
        if (owner == null) owner = who
        return owner === who
    }

    /** 松手、看不见了或者模块关掉时放开 */
    fun release(who: Any) {
        if (owner === who) owner = null
    }
}
