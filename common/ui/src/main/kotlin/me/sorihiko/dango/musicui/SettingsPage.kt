package me.sorihiko.dango.musicui

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.DangoMusic
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.module.Module
import me.sorihiko.dango.module.impls.music.DynamicIslandModule
import me.sorihiko.dango.module.impls.music.LyricsModule
import me.sorihiko.dango.module.impls.music.NeteaseMusicModule
import me.sorihiko.dango.module.impls.music.SongCardModule
import me.sorihiko.dango.module.values.BooleanValue
import me.sorihiko.dango.module.values.ColorValue
import me.sorihiko.dango.module.values.FloatValue
import me.sorihiko.dango.module.values.IntValue
import me.sorihiko.dango.module.values.TextValue
import me.sorihiko.dango.music.LyricFonts
import me.sorihiko.dango.module.values.ModuleValue
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.platform.Keys
import me.sorihiko.dango.platform.allowedPlayerKey
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.update.UpdateChecker
import me.sorihiko.dango.utils.Color

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 设置页（顶栏齿轮）：左边一列分类（通用、播放、歌词、3D 歌词……），右边只显示选中那一类的分组卡片，
 * 从上往下排成一列。直接读写各模块的 @ModuleValue，改了立刻生效，ConfigManager 会自动存盘。
 */
internal class SettingsPage(private val screen: MusicScreen, private val module: NeteaseMusicModule) {
    private val ui = screen.ui

    private enum class Ctl { TOGGLE, SLIDER, KEY, LANGUAGE, COLOR, FONT, CHOICE }

    /** scale：显示值 = 实际值 × scale（百分比的选项是 100），手动输入时按显示值换算回去 */
    private class Row(
        val label: String, val desc: String, val value: Any, val ctl: Ctl,
        val dep: BooleanValue?, val fmt: (Any) -> String, val scale: Float = 1f, val key: String = "",
    )

    /** owner：所属模块（模块关掉时整组变暗）；toggle：组标题右边显示模块总开关 */
    private class Group(val title: String, val sub: String, val owner: Module, val toggle: Boolean, val rows: List<Row>)

    /** 分类栏里的一项，右边只显示它的分组；master：总开关（分类栏里名字右边显示开 / 关小圆点） */
    private class Section(val title: String, val sub: String, val groups: List<Group>, val master: BooleanValue? = null)

    /** 用 ◀ ▶ 切换的选项：设置名 → 每个值的显示名（从最小值开始） */
    private val choiceLabels = mapOf(
        "lyricColors" to listOf("Custom color", "Cover color", "Cover gradient", "Rainbow"),
        "cockpitSide" to listOf("Left", "Right"),
        "cockpitColors" to listOf("Cover color", "Custom color", "Cover gradient", "Rainbow", "Aurora"),
        "audioOutput" to listOf("Auto", "Java Sound", "Game audio (OpenAL)"),
        "audioQuality" to listOf("Standard quality", "High quality", "Lossless quality"),
    )

    /** 显示成百分比的选项 */
    private val percentKeys = setOf("volume", "envStrength", "glowRadius", "posX", "posY", "cockpitTint")

    private val sections: List<Section> by lazy { buildSettings() }

    /** 本帧画了设置列表的区域（滚轮用），没画就是空的 */
    var area = LayoutBounds()
    // 平滑滚动（逻辑像素）
    private var target = 0f
    private var pos = 0f
    private var maxScroll = 0f

    // 滑条拖动
    private var dragValue: Any? = null
    private var dragTrack = LayoutBounds()

    // 点数值手动输入
    private var editRow: Row? = null
    private var editText = ""
    private var editRect = LayoutBounds()

    // 正在录快捷键的那一项，以及本帧所有快捷键按钮的区域（点别处就取消录制）
    var bindingKey: IntValue? = null
    private val keyButtons = mutableListOf<LayoutBounds>()
    private val keyResetButtons = mutableListOf<Hit>()

    val editing: Boolean get() = editRow != null || hexEditing

    // ---------------------------------------------------------------- 取色器（颜色选项点开后的小面板）

    /** 正在改的颜色；null = 没打开 */
    private var picker: ColorValue? = null
    /** 这个颜色那一行在屏幕上的位置（面板贴着它弹出来） */
    private var pickerAnchor = LayoutBounds()
    /** 色相 0..360、饱和度 0..1、亮度 0..1 */
    private var pickH = 0f
    private var pickS = 0f
    private var pickV = 1f
    /** 正在拖哪一条：0 没有，1 色相，2 饱和度，3 亮度 */
    private var pickerDrag = 0
    private val pickerBars = arrayOf(LayoutBounds(), LayoutBounds(), LayoutBounds())
    /** 本帧取色器（和颜色那一行）占的点击区域：点到这些以外的地方就收起面板 */
    private val pickerHits = mutableListOf<LayoutBounds>()
    private var hexEditing = false
    private var hexText = ""
    private val presets = intArrayOf(0xF7E1D7, 0xFFFFFF, 0xFFB3C8, 0xFF5C8A, 0xFFD27A, 0xA8E6CF, 0x8EC5FF, 0xC5A3FF)

    private var copiedAt = 0L

    // 左边的分类栏：选中块是一块"果冻"玻璃（会被拉长一点，像液体），分类多、窗口矮时可以滚
    private val railPill = JellyPill()
    private var railRect = LayoutBounds()
    private var railTarget = 0f
    private var railPos = 0f
    // 切分类：内容过渡的进度、从哪个分类切过来、旧分类的滚动位置
    private val tabFade = Spring(210f, 24f, 1f)
    private var tabFrom = -1
    private var tabFromPos = 0f

    /** 每个设置项的亮度（变暗 / 变亮的渐变） */
    private val rowFade = HashMap<Row, Spring>()
    /** 语言：红色选中块的位置 */
    private val langPill = HashMap<IntValue, Spring>()

    // ---------------------------------------------------------------- 每帧

    fun tick() {
        pos = ui.approach(pos, target, 70f)
        // 滑条：按住拖动
        if (dragValue != null) {
            if (DangoClient.platform.isMouseDown(0)) applyDrag() else dragValue = null
        }
        if (pickerDrag != 0) {
            if (DangoClient.platform.isMouseDown(0)) dragPicker() else pickerDrag = 0
        }
    }

    fun beginFrame() {
        pickerHits.clear()
        keyButtons.clear()
        keyResetButtons.clear()
    }

    fun resetScroll() {
        target = 0f
        pos = 0f
    }

    fun scroll(wheel: Int) {
        // 鼠标在分类栏上：滚的是分类栏
        if (railRect.contains(ui.mx, ui.my)) {
            railTarget += if (wheel > 0) -90f else 90f
            return
        }
        target =(target + (if (wheel > 0) -60f else 60f) * (if (DangoClient.platform.ctrlDown) 4f else 1f)).coerceIn(0f, maxScroll)
    }

    fun stopDrag() {
        dragValue = null
    }

    // ---------------------------------------------------------------- 数值输入

    private fun numberText(r: Row): String = when (val v = r.value) {
        is IntValue -> (v.value * r.scale).roundToInt().toString()
        is FloatValue -> {
            val x = v.value * r.scale
            if (r.scale != 1f || v.decimals == 0) x.roundToInt().toString() else "%.${v.decimals}f".format(x)
        }
        else -> ""
    }

    private fun startEdit(r: Row) {
        if (editRow === r) return
        commitEdit()
        editRow = r
        editText = numberText(r)
        screen.blurTextFields()
        bindingKey = null
    }

    /** 输入的数字写回去（超出范围的自动夹到范围内，乱输的忽略） */
    fun commitEdit() {
        val r = editRow ?: return
        editRow = null
        val n = editText.trim().replace(',', '.').toFloatOrNull() ?: return
        when (val v = r.value) {
            is IntValue -> v.setValue((n / r.scale).roundToInt())
            is FloatValue -> v.setValue(n / r.scale)
        }
    }

    /** 点到别处时：收起快捷键录制和数值输入 */
    fun onClickElsewhere(hit: Hit?) {
        if (picker != null && (hit == null || pickerHits.none { it === hit.first })) closePicker()
        if (bindingKey != null && (hit == null || hit.first !in keyButtons)) bindingKey = null
        if (editRow != null && (hit == null || hit.first != editRect.intersect(area))) commitEdit()
    }

    // ---------------------------------------------------------------- 选项列表

    private fun fieldsOf(m: Module): LinkedHashMap<String, Pair<ModuleValue, Any>> {
        val out = LinkedHashMap<String, Pair<ModuleValue, Any>>()
        for (f in m.javaClass.declaredFields) {
            val ann = f.getAnnotation(ModuleValue::class.java) ?: continue
            f.isAccessible = true
            val v = f.get(m) ?: continue
            out[f.name] = ann to v
        }
        return out
    }

    private fun fmtValue(v: Any): String = when (v) {
        is IntValue -> v.value.toString()
        is FloatValue -> "%.${v.decimals}f".format(v.value)
        else -> ""
    }

    private fun percent(v: Any): String = "${((v as FloatValue).value * 100f).roundToInt()}%"

    private fun buildSettings(): List<Section> {
        val mm = DangoMusic.instance.moduleManager

        /** 一个模块的设置；take(...) 按名字取出若干行，剩下的最后放进 "Other" */
        class Src(val m: Module, val deps: Map<String, String> = emptyMap(), val fmts: Map<String, (Any) -> String> = emptyMap()) {
            val all = fieldsOf(m)
            val left = LinkedHashMap(all)
            fun take(names: List<String>? = null): List<Row> = (names ?: left.keys.toList()).mapNotNull { k ->
                val (ann, v) = left.remove(k) ?: return@mapNotNull null
                row(k, ann, v)
            }
            /** 同一个设置在另一个分类里再放一行（已经被 take 取走的也行）；[dep] 覆盖原来的依赖 */
            fun share(k: String, dep: String?): Row? {
                val (ann, v) = all[k] ?: return null
                return row(k, ann, v, dep)
            }
            fun row(k: String, ann: ModuleValue, v: Any, depKey: String? = deps[k]): Row? {
                val ctl = when {
                    k == "language" -> Ctl.LANGUAGE
                    k == "lyricFont" -> Ctl.FONT
                    k in choiceLabels -> Ctl.CHOICE
                    v is BooleanValue -> Ctl.TOGGLE
                    k == "openKey" || (k.startsWith("key") && v is IntValue) -> Ctl.KEY
                    v is ColorValue -> Ctl.COLOR
                    v is IntValue || v is FloatValue -> Ctl.SLIDER
                    else -> return null
                }
                val dep = depKey?.let { all[it]?.second as? BooleanValue }
                // 歌词字体这一行同时管"平滑字体"开关（像素字体 = 关）
                val value = if (ctl == Ctl.FONT) FontChoice(v as TextValue, all.getValue("smoothFont").second as BooleanValue) else v
                return Row(ann.name.ifEmpty { k }, ann.desc, value, ctl, dep, fmts[k] ?: ::fmtValue, if (k in percentKeys) 100f else 1f, k)
            }
        }

        val ly = Src(
            mm.get(LyricsModule::class.java),
            deps = mapOf(
                // 只有 3D 歌词用的：3D 歌词关掉时一起变暗（分行、翻译开关驾驶舱歌词也用，不跟着暗）
                "lyricFont" to "worldMode", "lyricColors" to "worldMode", "textColor" to "worldMode", "rainbowSpeed" to "worldMode",
                "glow" to "worldMode", "wiggle" to "worldMode", "textFlash" to "worldMode", "wordPop" to "worldMode",
                "scale" to "worldMode", "distance" to "worldMode", "facePlayer" to "worldMode", "keepAway" to "worldMode", "stayOnScreen" to "worldMode", "aboveGround" to "worldMode", "spread" to "worldMode",
                "glowNightOnly" to "glow", "customGlow" to "glow", "glowColor" to "customGlow", "glowStrength" to "glow", "glowRadius" to "glow",
                "wiggleFps" to "wiggle", "wiggleAmount" to "wiggle",
                "flashSize" to "textFlash",
                "danceAuto" to "dance", "danceTap" to "dance", "danceSpin" to "dance", "danceAmount" to "dance", "danceOffset" to "dance",
                "danceSpinSpeed" to "danceSpin",
                "translationColor" to "translation", "translationAnimation" to "translation", "translationWiggle" to "translation",
                "cockpitSide" to "cockpit", "cockpitColors" to "cockpit", "cockpitColor" to "cockpit", "cockpitTint" to "cockpit",
                "cockpitGlass" to "cockpit", "cockpitInertia" to "cockpit",
            ),
            fmts = mapOf(
                "spread" to { v: Any -> "${(v as FloatValue).value.roundToInt()}°" },
                "glowRadius" to ::percent,
                "cockpitTint" to ::percent,
                "danceOffset" to { v: Any -> "${(v as IntValue).value} ms" },
                "danceSpinSpeed" to { v: Any -> "%.2f×".format((v as FloatValue).value) },
            ),
        )
        ly.left.remove("smoothFont")   // 合进了"歌词字体"那一行
        // 字体、歌词颜色、翻译的样式、发光和动态效果都只管 3D 歌词（驾驶舱歌词有自己的颜色和粗体字），放在 3D 歌词下面；
        // 分行和翻译开关两种歌词都用，翻译开关在驾驶舱歌词里再放一行
        val world = mutableListOf(
            Group("Position", "Where the lyrics float", ly.m, false, ly.take(listOf("worldMode", "scale", "distance", "facePlayer", "keepAway", "stayOnScreen", "aboveGround", "spread"))),
            Group("Appearance", "Font and colors", ly.m, false, ly.take(listOf("lyricFont", "lyricColors", "textColor", "rainbowSpeed", "splitLines"))),
            Group("Translation", "Under each line", ly.m, false, ly.take(listOf("translation", "translationColor", "translationAnimation", "translationWiggle"))),
        )
        val effects = listOf(
            Group("Glow", "Deep Glow", ly.m, false, ly.take(listOf("glow", "glowNightOnly", "customGlow", "glowColor", "glowStrength", "glowRadius"))),
            Group("Motion", "Animation", ly.m, false, ly.take(listOf("wiggle", "wiggleFps", "wiggleAmount", "textFlash", "wordPop", "flashSize"))),
        )
        val cockpit = Group("Cockpit lyrics", "Along the side of the screen", ly.m, false,
            ly.take(listOf("cockpit", "cockpitSide", "cockpitColors", "cockpitColor", "cockpitTint", "cockpitGlass", "cockpitInertia")) + listOfNotNull(ly.share("translation", "cockpit")))
        val dance = Group("Dance", "Mobs on the beat", ly.m, false, ly.take(listOf("dance", "danceAuto", "danceTap", "danceSpin", "danceSpinSpeed", "danceAmount", "danceOffset")))
        // 左上角的原版风格"正在播放"和 Song card 是同一类东西，放到"屏幕显示"里
        val nowPlaying = Group("Song info", "Top left, classic style", ly.m, false, ly.take(listOf("nowPlaying", "showCover")))
        ly.take().let { if (it.isNotEmpty()) world += Group("Other", "More", ly.m, false, it) }
        fun lyricSwitch(k: String) = ly.all[k]?.second as? BooleanValue

        val player = Src(module,
            deps = mapOf("envRain" to "envAudio", "envStrength" to "envAudio", "envRays" to "envAudio", "systemMediaOffset" to "systemMedia"),
            fmts = mapOf("volume" to ::percent, "envStrength" to ::percent, "systemMediaOffset" to { v: Any -> "${(v as IntValue).value} ms" }))
        player.left.remove("shuffle")   // 随机播放用播放栏上的按钮就够了，设置页不再显示（状态照样保存）
        player.left.remove("repeatOne") // 单曲循环同样通过播放栏控制
        player.left.remove("musicSource") // 音源通过侧栏切换。
        for (k in listOf("windowX", "windowY", "windowW", "windowH", "windowLayout")) player.left.remove(k) // 拖窗口边缘改，不在设置里显示
        if (!DangoMusic.instance.platform.hasGameAudio) player.left.remove("audioOutput") // 1.8.9 只有 Java Sound
        val card = Src(mm.get(SongCardModule::class.java), fmts = mapOf("posX" to ::percent, "posY" to ::percent))
        val island = Src(mm.get(DynamicIslandModule::class.java), fmts = mapOf(
            "notifyTime" to { v: Any -> "%.1f s".format((v as FloatValue).value) }, "posX" to ::percent, "posY" to ::percent))
        // 先取走，免得落进最后的 Hotkeys 组
        val updates = player.take(listOf("checkUpdates"))
        val language = player.take(listOf("language"))
        val playback = player.take(listOf("volume", "audioQuality", "normalize", "audioOutput"))
        val environment = player.take(listOf("envAudio", "envRain", "envStrength", "envRays"))
        // 别的播放器（系统媒体）只在 Windows 10+ 读得到，其它系统只有 Spotify 那一项
        val windowsMedia = me.sorihiko.dango.music.SystemMedia.supported
        val otherPlayers = player.take(if (windowsMedia) listOf("spotifyConnect", "systemMedia", "systemMediaOffset") else listOf("spotifyConnect"))
        val hotkeys = player.take()
        return listOf(
            Section("General", "Language and updates", listOf(
                Group("Interface", "Language", player.m, false, language),
                Group("Updates", "GitHub releases", player.m, false, updates),
            )),
            Section("Playback", "Volume, quality and sound effects", listOfNotNull(
                Group("Player", "Volume and quality", player.m, false, playback),
                Group("Environment audio", "Sound around you", player.m, false, environment),
                Group("Other players", if (windowsMedia) "Spotify and Windows media" else "Spotify", player.m, false, otherPlayers),
            )),
            Section("3D lyrics", "Floating in the world", world, lyricSwitch("worldMode")),
            Section("Lyric effects", "Glow and animation for 3D lyrics", effects),
            Section("Cockpit lyrics", "Lyrics along the screen edge", listOf(cockpit), lyricSwitch("cockpit")),
            Section("Dance", "Creatures bounce to the beat", listOf(dance), lyricSwitch("dance")),
            Section("On-screen", "Song card, song info and island", listOf(
                Group("Song card", "Overlay", card.m, true, card.take()),
                nowPlaying,
                Group("Dynamic Island", "Overlay", island.m, true, island.take()),
            )),
            Section("Hotkeys", "Control the player from the game", listOf(
                Group("Hotkeys", "Click, then press a key · Backspace clears", player.m, false, hotkeys),
            )),
        )
            // 某个平台上一项都没有的分组 / 分类不显示（带模块开关的分组照样留着）
            .map { s -> Section(s.title, s.sub, s.groups.filter { it.rows.isNotEmpty() || it.toggle }, s.master) }
            .filter { it.groups.isNotEmpty() }
    }

    // ---------------------------------------------------------------- 绘制

    fun draw(page: LayoutBounds) {
        ui.headerAnim {
            ui.text(I18n.text("Settings"), page.x, page.y, 22f, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
            ui.text(I18n.text("Changes apply instantly and are saved automatically"), page.x, page.y + 30f, 11f, Theme.TEXT_SECONDARY, Theme.FONT_SEMIBOLD)
        }

        var top = page.y + 54f
        // 有新版本时在最上面常驻一条（设置里关掉"检查更新"就不显示）
        val update = UpdateChecker.available?.takeIf { module.checkUpdates.get() }
        if (update != null) {
            drawUpdate(LayoutBounds(page.x, top, page.width - 12f, 40f), update)
            top += 50f
        }
        // 左边一列分类（只到胶囊上面），右边只有选中那一类的各组设置
        val railW = kotlin.math.min(208f, page.width * 0.26f)
        val rail = LayoutBounds(page.x, top, railW, max(60f, page.bottom - ui.bottomInset + 6f - top))
        val view = LayoutBounds(rail.right + 18f, top, page.right - rail.right - 18f, page.bottom - top)
        area = LayoutBounds(page.x, top, page.width, page.bottom - top)
        val tab = ScreenState.settingsTab.coerceIn(0, sections.size - 1)
        val groups = sections[tab].groups
        val contentH = layoutHeight(groups)
        maxScroll = max(0f, contentH + ui.bottomInset - view.height)
        target = target.coerceIn(0f, maxScroll)
        pos = pos.coerceIn(0f, maxScroll)
        drawRail(rail, tab)

        // 切分类：旧内容往上 / 下滑走淡出，新内容从另一边滑进来淡入（弹簧，略带回弹）；方向跟着分类栏里的上下
        val t = tabFade.tick(1f)
        val from = tabFrom
        ui.beginClip(view)
        if (from in sections.indices && from != tab && t < 0.999f) {
            val dir = if (tab > from) 1f else -1f
            val out = (1f - t * 1.6f).coerceIn(0f, 1f)
            if (out > 0.01f) {
                // 旧内容只是画出来，点击区域不保留
                val keep = ui.hits.size
                ui.shifted(0f, -dir * 28f * t.coerceIn(0f, 1f), out) { drawTab(sections[from].groups, view, tabFromPos, animate = false) }
                while (ui.hits.size > keep) ui.hits.removeAt(ui.hits.size - 1)
            }
            ui.shifted(0f, dir * 28f * (1f - t), t.coerceIn(0f, 1f)) { drawTab(groups, view, pos, animate = false) }
        } else {
            tabFrom = -1
            drawTab(groups, view, pos, animate = true)
        }
        ui.endClip()

        // 滚动条（只显示位置），贴着卡片右边（一列时卡片有宽度上限，不放到最右边去）
        if (maxScroll > 0f && contentH > 0f) {
            val th = kotlin.math.min(view.height, max(30f, view.height * view.height / contentH))
            val ty = view.y + (view.height - th) * (pos / maxScroll)
            val bx = kotlin.math.min(view.right - 4f, view.x + columnWidth(view) + 4f)
            ui.ctx.drawShape(LayoutBounds(bx, ty, 4f, th), ShapeStyle(Color(1f, 1f, 1f, 0.30f), 2f))
        }
        drawPicker(view)
    }

    // ---------------------------------------------------------------- 取色器

    private fun rgb(c: Int) = Color((c shr 16 and 255) / 255f, (c shr 8 and 255) / 255f, (c and 255) / 255f, 1f)

    private fun hsv(h: Float, s: Float, v: Float): Int {
        val hh = ((h % 360f) + 360f) % 360f / 60f
        val i = hh.toInt()
        val f = hh - i
        val p = v * (1f - s)
        val q = v * (1f - s * f)
        val t = v * (1f - s * (1f - f))
        val (r, g, b) = when (i) {
            0 -> Triple(v, t, p)
            1 -> Triple(q, v, p)
            2 -> Triple(p, v, t)
            3 -> Triple(p, q, v)
            4 -> Triple(t, p, v)
            else -> Triple(v, p, q)
        }
        return ((r * 255f).roundToInt() shl 16) or ((g * 255f).roundToInt() shl 8) or (b * 255f).roundToInt()
    }

    /** 从颜色算回色相 / 饱和度 / 亮度（灰色时保留原来的色相，拖饱和度不会跳） */
    private fun setPick(c: Int) {
        val r = (c shr 16 and 255) / 255f
        val g = (c shr 8 and 255) / 255f
        val b = (c and 255) / 255f
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val d = mx - mn
        pickV = mx
        pickS = if (mx <= 0f) 0f else d / mx
        if (d > 0f) {
            pickH = when (mx) {
                r -> 60f * (((g - b) / d) % 6f)
                g -> 60f * ((b - r) / d + 2f)
                else -> 60f * ((r - g) / d + 4f)
            }
            if (pickH < 0f) pickH += 360f
        }
    }

    private fun openPicker(v: ColorValue) {
        commitEdit()
        bindingKey = null
        picker = v
        hexEditing = false
        setPick(v.value)
    }

    fun closePicker() {
        if (hexEditing) applyHex()
        picker = null
        pickerDrag = 0
        hexEditing = false
    }

    private fun applyHex() {
        hexEditing = false
        val v = picker ?: return
        val c = ColorValue.parse(hexText) ?: return
        v.setValue(c)
        setPick(c)
    }

    private fun dragPicker() {
        val v = picker ?: return
        val bar = pickerBars[pickerDrag - 1]
        if (bar.width <= 0f) return
        val p = ((ui.mx - bar.x) / bar.width).coerceIn(0f, 1f)
        when (pickerDrag) {
            1 -> pickH = p * 360f
            2 -> pickS = p
            3 -> pickV = p
        }
        v.setValue(hsv(pickH, pickS, pickV))
    }

    /** 在设置列表上面画取色器：预览 + 十六进制、色相 / 饱和度 / 亮度三条、几个常用色；点击区域放在最前面，优先处理 */
    private fun drawPicker(view: LayoutBounds) {
        val v = picker ?: return
        val ctx = ui.ctx
        val w = 224f
        val h = 178f
        var px = pickerAnchor.right - w
        var py = pickerAnchor.bottom + 2f
        if (py + h > view.bottom) py = pickerAnchor.y - h - 2f
        px = px.coerceIn(view.x, view.right - w - 8f)
        py = py.coerceIn(view.y, max(view.y, view.bottom - h))
        val panel = LayoutBounds(px, py, w, h)
        ctx.drawShape(panel, ShapeStyle(Color(0.11f, 0.11f, 0.13f, 0.98f), 12f, 1f, Color(1f, 1f, 1f, 0.14f)))
        val hits = ArrayList<Hit>()
        val x = px + 12f
        val iw = w - 24f
        var y = py + 12f

        // 预览 + 十六进制（点一下可以直接输入）+ 恢复默认
        ctx.drawShape(LayoutBounds(x, y, 28f, 28f), ShapeStyle(rgb(v.value), 8f, 1f, Color(1f, 1f, 1f, 0.35f)))
        val hexBox = LayoutBounds(x + 36f, y + 2f, 86f, 24f)
        ui.card(hexBox, if (hexEditing) Theme.CARD_HOVER else Theme.CARD, 6f)
        if (hexEditing) ctx.drawShape(hexBox, ShapeStyle(Color(0f, 0f, 0f, 0f), 6f, 1f, RED))
        val hexShown = if (hexEditing) "#" + hexText + (if (caretVisible()) "|" else "") else v.hex()
        ui.text(hexShown, hexBox.x + 8f, hexBox.y + 12f - 11f * 0.39f - 0.5f, 11f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        hits += hexBox to {
            if (!hexEditing) {
                hexEditing = true
                hexText = v.hex().removePrefix("#")
            }
        }
        val reset = I18n.text("Reset")
        val resetBox = LayoutBounds(px + w - 12f - ui.width(reset, 11f, Theme.FONT_MEDIUM) - 16f, y + 2f, ui.width(reset, 11f, Theme.FONT_MEDIUM) + 16f, 24f)
        ui.card(resetBox, if (ui.hover(resetBox)) Theme.CARD_HOVER else Theme.CARD, 6f)
        ui.text(reset, resetBox.x + 8f, resetBox.y + 12f - 11f * 0.39f - 0.5f, 11f, Theme.TEXT_SECONDARY, Theme.FONT_MEDIUM)
        hits += resetBox to {
            v.reset()
            setPick(v.value)
            hexEditing = false
        }
        y += 40f

        // 三条：色相（彩虹）、饱和度（灰 → 纯色）、亮度（黑 → 颜色）；拖动或点一下
        val segs = intArrayOf(36, 20, 20)
        for (bi in 0..2) {
            val bar = LayoutBounds(x, y, iw, 12f)
            pickerBars[bi] = bar
            val n = segs[bi]
            val sw = bar.width / n
            for (k in 0 until n) {
                val t = (k + 0.5f) / n
                val c = when (bi) {
                    0 -> hsv(t * 360f, 1f, 1f)
                    1 -> hsv(pickH, t, pickV.coerceAtLeast(0.15f))
                    else -> hsv(pickH, pickS, t)
                }
                val radius = if (k == 0 || k == n - 1) 6f else 0f
                ctx.drawShape(LayoutBounds(bar.x + k * sw, bar.y, sw + 0.6f, bar.height), ShapeStyle(rgb(c), radius))
            }
            val knob = when (bi) { 0 -> pickH / 360f; 1 -> pickS; else -> pickV }
            val kx = bar.x + bar.width * knob.coerceIn(0f, 1f)
            ctx.drawShape(LayoutBounds(kx - 7f, bar.y - 1f, 14f, 14f), ShapeStyle(rgb(v.value), 7f, 2f, Color(1f, 1f, 1f, 1f)))
            hits += bar.expand(4f, 6f) to {
                pickerDrag = bi + 1
                hexEditing = false
                dragPicker()
            }
            y += 26f
        }

        // 常用色
        y += 4f
        presets.forEachIndexed { i, c ->
            val sb = LayoutBounds(x + i * (iw - 18f) / (presets.size - 1), y, 18f, 18f)
            val sel = v.value == c
            if (sel) ctx.drawShape(sb.expand(3f, 3f), ShapeStyle(Color(0f, 0f, 0f, 0f), 12f, 1.5f, Theme.TEXT_PRIMARY))
            ctx.drawShape(sb, ShapeStyle(rgb(c), 9f, 1f, Color(1f, 1f, 1f, 0.25f)))
            hits += sb.expand(3f, 3f) to {
                v.setValue(c)
                setPick(c)
                hexEditing = false
            }
        }

        // 面板本身吃掉点击（点空白处不会点到下面的选项）；点击区域插到最前面，比设置列表优先
        hits += panel to {}
        for (hh in hits) pickerHits += hh.first
        ui.hits.addAll(0, hits)
    }

    // 一列：分组从上往下一个接一个排
    private val gap = 14f
    private val rowH = 40f
    private val headH = 36f

    /** 那一列的宽度：窗口很宽时也不拉满（名字和右边的控件隔太远不好对） */
    private fun columnWidth(view: LayoutBounds) = kotlin.math.min(view.width - 12f, 820f)

    /** 每组的位置：在列里的 y、高度 */
    private fun layout(groups: List<Group>): List<Pair<Float, Float>> {
        var y = 0f
        return groups.map { g ->
            val h = headH + g.rows.size * rowH + 6f
            val p = y to h
            y += h + gap
            p
        }
    }

    private fun layoutHeight(groups: List<Group>): Float =
        layout(groups).lastOrNull()?.let { it.first + it.second } ?: 0f

    /** 画一个分类的全部分组；[animate] 时每组按进页面的时间依次升起 */
    private fun drawTab(groups: List<Group>, view: LayoutBounds, scroll: Float, animate: Boolean) {
        val colW = columnWidth(view)
        val placed = layout(groups)
        groups.forEachIndexed { gi, g ->
            val (gy, gh) = placed[gi]
            val b = LayoutBounds(view.x, view.y + gy - scroll, colW, gh)
            if (b.bottom < view.y || b.y > view.bottom) return@forEachIndexed
            if (animate) ui.itemAnim(gi) { drawGroup(b, g, view, rowH, headH) } else drawGroup(b, g, view, rowH, headH)
        }
    }

    /** 新版本提醒：版本号 + 复制下载链接（只提醒，不下载） */
    private fun drawUpdate(b: LayoutBounds, info: UpdateChecker.Info) {
        ui.card(b, RED.copy(a = 0.16f), 12f)
        val label = I18n.text("New version available: ") + info.version
        ui.text(label, b.x + 14f, b.y + 9f, 12f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        val current = UpdateChecker.currentVersion
        if (current.isNotEmpty()) ui.text(I18n.text("You have ") + current, b.x + 14f, b.y + 25f, 10f, Theme.TEXT_SECONDARY)
        val copied = System.currentTimeMillis() - copiedAt < 1500
        val text = if (copied) I18n.text("Copied") else I18n.text("Copy download link")
        val w = ui.width(text, 12f, Theme.FONT_SEMIBOLD) + 30f
        ui.pill(LayoutBounds(b.right - w - 8f, b.y + 6f, w, 28f), Color(1f, 1f, 1f, 0.14f), text) {
            DangoClient.platform.clipboard = info.download
            copiedAt = System.currentTimeMillis()
        }
    }

    /**
     * 左边的分类栏：每一项是分类名 + 一行小字说明里面有什么；点一项右边就换成那一类。
     * 选中块是一块"果冻"玻璃，从上一项拉伸着滑过去；有总开关的分类（3D 歌词、驾驶舱歌词、跳舞）右边一个小圆点，开着绿、关着灰
     */
    private fun drawRail(rail: LayoutBounds, current: Int) {
        ui.card(rail, Theme.CARD, 18f)
        railRect = rail
        val inner = LayoutBounds(rail.x + 4f, rail.y + 6f, rail.width - 8f, rail.height - 12f)
        val itemH = 46f
        val railMax = max(0f, sections.size * itemH - inner.height)
        railTarget = railTarget.coerceIn(0f, railMax)
        railPos = ui.approach(railPos, railTarget, 70f).coerceIn(0f, railMax)

        ui.beginClip(inner)
        railPill.draw(ui, inner.x, inner.width)
        var y = inner.y - railPos
        sections.forEachIndexed { i, s ->
            val b = LayoutBounds(inner.x, y, inner.width, itemH - 4f)
            val active = i == current
            if (active) {
                railPill.aim(s.title, b)
                // 选中的那一项被滚出去了：把它滚回看得见的地方（鼠标在分类栏上自己滚的时候不抢）
                if (!rail.contains(ui.mx, ui.my)) {
                    // 按滚动停下来之后它会在的位置算（现在画的位置还在追目标，按它算会一帧一帧越加越多）
                    val ty = b.y + railPos - railTarget
                    if (ty < inner.y) railTarget -= inner.y - ty
                    else if (ty + b.height > inner.bottom) railTarget += ty + b.height - inner.bottom
                }
            } else if (ui.hover(b) && inner.contains(ui.mx, ui.my)) {
                ui.card(b, Theme.CARD_HOVER, 12f)
            }
            val master = s.master
            if (master != null) {
                val on = s.groups.first().owner.enabled && master.get()
                ui.ctx.drawShape(LayoutBounds(b.right - 16f, b.y + 12f, 6f, 6f), ShapeStyle(if (on) Theme.GREEN else Theme.TRACK, 3f))
            }
            val textW = b.width - 24f - (if (master != null) 14f else 0f)
            ui.text(ui.trim(I18n.text(s.title), textW, 12.5f, Theme.FONT_SEMIBOLD), b.x + 12f, b.y + 8f, 12.5f,
                if (active) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY, if (active) Theme.FONT_SEMIBOLD else Theme.FONT_MEDIUM)
            ui.text(ui.trim(I18n.text(s.sub), b.width - 24f, 9.5f), b.x + 12f, b.y + 25f, 9.5f, Theme.TEXT_TERTIARY)
            ui.hits += b.intersect(inner) to { select(i) }
            y += itemH
        }
        ui.endClip()
    }

    /** 换到另一个分类（右边从头开始看）；点的就是当前这一类则滚回顶部 */
    private fun select(i: Int) {
        commitEdit()
        bindingKey = null
        closePicker()
        val cur = ScreenState.settingsTab.coerceIn(0, sections.size - 1)
        if (i == cur) {
            target = 0f
            return
        }
        tabFrom = cur
        tabFromPos = pos
        tabFade.x = 0f
        tabFade.v = 0f
        ScreenState.settingsTab = i
        target = 0f
        pos = 0f
    }

    private fun drawGroup(b: LayoutBounds, g: Group, clip: LayoutBounds, rowH: Float, headH: Float) {
        val ctx = ui.ctx
        ctx.drawShape(b, ShapeStyle(Color(1f, 1f, 1f, 0.05f), 14f))
        val x = b.x + 14f
        val iw = b.width - 28f
        val title = I18n.text(g.title)
        ui.text(title, x, b.y + 13f, 13f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        ui.text(I18n.text(g.sub), x + ui.width(title, 13f, Theme.FONT_SEMIBOLD) + 8f, b.y + 14.5f, 10f, Theme.TEXT_TERTIARY)
        if (g.toggle) {
            val m = g.owner
            ui.toggleSwitch(LayoutBounds(b.right - 14f - 34f, b.y + 9f, 34f, 20f), m.enabled, clip, key = m) { m.enabled = !m.enabled }
        }
        var y = b.y + headH
        val moduleOff = !g.owner.enabled
        // 依赖可以串起来（发光颜色 → 自定义发光颜色 → 发光）：上游任何一个关着都算关
        val upstream = g.rows.filter { it.value is BooleanValue && it.dep != null }.associate { it.value to it.dep }
        fun depOn(d: BooleanValue?): Boolean {
            var cur = d
            var hops = 0
            while (cur != null && hops++ < 8) {
                if (!cur.get()) return false
                cur = upstream[cur]
            }
            return true
        }
        for (r in g.rows) {
            ctx.drawShape(LayoutBounds(x, y, iw, 1f), ShapeStyle(Color(1f, 1f, 1f, 0.06f)))
            // 依赖的开关 / 整个模块关掉时变暗：渐变过去，不是一下子变
            val dim = moduleOff || !depOn(r.dep)
            val target = if (dim) 0.4f else 1f
            val alpha = rowFade.getOrPut(r) { Spring(170f, 26f, target) }.tick(target).coerceIn(0.4f, 1f)
            val faded = alpha < 0.999f
            if (faded) ctx.pushOpacity(alpha)
            drawRow(LayoutBounds(x, y, iw, rowH), r, clip)
            if (faded) ctx.popOpacity()
            y += rowH
        }
    }

    private fun drawRow(b: LayoutBounds, r: Row, clip: LayoutBounds) {
        val ctlW = when (r.ctl) {
            Ctl.TOGGLE -> 34f
            Ctl.SLIDER -> 166f
            Ctl.KEY -> 130f
            Ctl.LANGUAGE -> 142f
            Ctl.COLOR -> 92f
            Ctl.FONT -> 166f
            Ctl.CHOICE -> 144f
        }
        val textW = b.width - ctlW - 14f
        ui.text(ui.trim(I18n.text(r.label), textW, 12f, Theme.FONT_MEDIUM), b.x, b.y + 8f, 12f, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
        if (r.desc.isNotEmpty()) ui.text(ui.trim(I18n.text(r.desc), textW, 9.5f), b.x, b.y + 24f, 9.5f, Theme.TEXT_TERTIARY)
        val cy = b.y + b.height / 2f
        val cx = b.right - ctlW
        when (r.ctl) {
            Ctl.TOGGLE -> {
                val v = r.value as BooleanValue
                ui.toggleSwitch(LayoutBounds(cx, cy - 10f, 34f, 20f), v.get(), clip, key = v) { v.toggle() }
            }
            Ctl.SLIDER -> drawSlider(b, r, clip, cx, cy)
            Ctl.KEY -> drawKeyButton(r.value as IntValue, clip, cx, cy)
            Ctl.COLOR -> {
                // 颜色块 + 十六进制值，点一下弹出取色器
                val v = r.value as ColorValue
                val open = picker === v
                val box = LayoutBounds(cx - 4f, cy - 13f, 96f, 26f)
                if (open || ui.hover(box)) ui.card(box, Theme.CARD_HOVER, 7f)
                ui.ctx.drawShape(LayoutBounds(cx, cy - 9f, 18f, 18f), ShapeStyle(rgb(v.value), 6f, 1f, Color(1f, 1f, 1f, 0.35f)))
                ui.text(v.hex(), cx + 26f, cy - 11f * 0.39f - 0.5f, 11f, if (open) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY, Theme.FONT_SEMIBOLD)
                if (open) pickerAnchor = b
                val hit = box.intersect(clip)
                pickerHits += hit
                ui.hits += hit to { if (picker === v) closePicker() else openPicker(v) }
            }
            Ctl.FONT -> drawFontPicker(r.value as FontChoice, clip, cx, cy)
            Ctl.CHOICE -> {
                val v = r.value as IntValue
                val labels = choiceLabels.getValue(r.key)
                stepper(clip, cx, cy, I18n.text(labels[(v.value - v.minRange).coerceIn(0, labels.size - 1)]), labels.size > 1) { delta ->
                    v.setValue(v.minRange + Math.floorMod(v.value - v.minRange + delta, labels.size))
                }
            }
            Ctl.LANGUAGE -> {
                // 红色选中块用弹簧滑到另一个语言上
                val v = r.value as IntValue
                val sel = langPill.getOrPut(v) { Spring(320f, 24f, v.value.coerceAtLeast(0).toFloat()) }.tick(v.value.coerceAtLeast(0).toFloat())
                listOf("English", "中文").forEachIndexed { i, _ ->
                    val button = LayoutBounds(cx + i * 74f, cy - 12f, 68f, 24f)
                    ui.card(button, if (ui.hover(button) && v.value != i) Theme.CARD_HOVER else Theme.CARD, 7f)
                }
                if (v.value >= 0) ui.card(LayoutBounds(cx + sel * 74f, cy - 12f, 68f, 24f), RED, 7f)
                listOf("English", "中文").forEachIndexed { i, label ->
                    val button = LayoutBounds(cx + i * 74f, cy - 12f, 68f, 24f)
                    ui.text(label, button.x + (button.width - ui.width(label, 11f, Theme.FONT_MEDIUM)) / 2f,
                        cy - 11f * 0.39f - 0.5f, 11f, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
                    ui.hits += button.intersect(clip) to {
                        v.setValue(i)
                        module.applyLanguage()
                    }
                }
            }
        }
    }

    /** 选项按钮：◀ 当前选项 ▶，点箭头往前 / 往后切 */
    private fun stepper(clip: LayoutBounds, cx: Float, cy: Float, label: String, enabled: Boolean, step: (Int) -> Unit) {
        val prev = LayoutBounds(cx, cy - 11f, 22f, 22f)
        val next = LayoutBounds(cx + 122f, cy - 11f, 22f, 22f)
        for ((button, glyph, delta) in listOf(Triple(prev, "◀", -1), Triple(next, "▶", 1))) {
            ui.card(button, if (ui.hover(button)) Theme.CARD_HOVER else Theme.CARD, 6f)
            ui.icon(glyph, button.x + 11f, cy, 8f, if (enabled) Theme.TEXT_PRIMARY else Theme.TEXT_TERTIARY)
            ui.hits += button.intersect(clip) to { step(delta) }
        }
        val shown = ui.trim(label, 94f, 11f, Theme.FONT_MEDIUM)
        ui.text(shown, cx + 72f - ui.width(shown, 11f, Theme.FONT_MEDIUM) / 2f, cy - 11f * 0.39f - 0.5f, 11f, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
    }

    /** 歌词字体这一行的值：字体文件名 + 平滑字体开关 */
    private class FontChoice(val font: TextValue, val smooth: BooleanValue)

    /** 歌词字体：◀ 像素字体 / 平滑字体 / fonts 文件夹里的字体 ▶，左边的小文件夹按钮打开那个文件夹 */
    private fun drawFontPicker(choice: FontChoice, clip: LayoutBounds, cx: Float, cy: Float) {
        val files = LyricFonts.list()
        // 0 = 像素字体，1 = 平滑字体（默认），之后是文件
        val index = when {
            !choice.smooth.get() -> 0
            choice.font.value.isEmpty() || choice.font.value !in files -> 1
            else -> 2 + files.indexOf(choice.font.value)
        }
        val name = when (index) {
            0 -> I18n.text("Pixel font")
            1 -> I18n.text("Smooth font")
            else -> LyricFonts.label(files[index - 2])
        }
        // 文件夹按钮放在最左边，后面的 ◀ ▶ 和其他选项行右对齐
        stepper(clip, cx + 22f, cy, name, true) { delta ->
            val next = Math.floorMod(index + delta, files.size + 2)
            if (choice.smooth.get() != (next != 0)) choice.smooth.toggle()
            choice.font.value = if (next >= 2) files[next - 2] else ""
        }
        // 文件夹图标：一个小标签 + 一个圆角方块
        val folder = LayoutBounds(cx, cy - 11f, 18f, 22f)
        val tint = if (ui.hover(folder)) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY
        ui.card(LayoutBounds(folder.x + 2f, cy - 5f, 6f, 3f), tint, 1f)
        ui.card(LayoutBounds(folder.x + 2f, cy - 3f, 14f, 9f), tint, 2f)
        ui.hits += folder.intersect(clip) to {
            // 打不开文件夹（安卓等）：在底部提示栏告诉玩家往哪放
            if (!LyricFonts.openFolder())
                Library.showStatus(I18n.text("Fonts folder: ") + LyricFonts.folder.absolutePath + I18n.text(" (put .ttf / .otf files here)"))
        }
    }

    private fun drawSlider(b: LayoutBounds, r: Row, clip: LayoutBounds, cx: Float, cy: Float) {
        val ctx = ui.ctx
        val track = LayoutBounds(cx + 2f, cy - 2f, 108f, 4f)
        val p = when (val v = r.value) {
            is IntValue -> v.normalize()
            is FloatValue -> v.normalize()
            else -> 0f
        }.coerceIn(0f, 1f)
        val active = dragValue === r.value
        if (active) dragTrack = track
        ctx.drawShape(track, ShapeStyle(Theme.TRACK, 2f))
        ctx.drawShape(LayoutBounds(track.x, track.y, track.width * p, track.height), ShapeStyle(RED, 2f))
        val k = if (active || ui.hover(track.expand(6f, 10f))) 14f else 11f
        ctx.drawShape(LayoutBounds(track.x + track.width * p - k / 2f, cy - k / 2f, k, k), ShapeStyle(Color(1f, 1f, 1f, 1f), k / 2f))
        // 数值：点一下可以直接输入
        val vb = LayoutBounds(b.right - 46f, cy - 10f, 46f, 20f)
        if (editRow === r) {
            editRect = vb
            ui.card(vb, Theme.CARD_HOVER, 6f)
            ctx.drawShape(vb, ShapeStyle(Color(0f, 0f, 0f, 0f), 6f, 1f, RED))
            val caret = if (caretVisible()) "|" else ""
            val et = editText + caret
            ui.text(et, vb.right - 6f - ui.width(et, 11f, Theme.FONT_SEMIBOLD), cy - 11f * 0.39f - 0.5f, 11f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        } else {
            val s = r.fmt(r.value)
            val sw = ui.width(s, 11f, Theme.FONT_SEMIBOLD)
            val hot = ui.hover(vb)
            if (hot) ui.card(LayoutBounds(b.right - sw - 6f, cy - 10f, sw + 6f, 20f), Theme.CARD_HOVER, 6f)
            ui.text(s, b.right - sw - (if (hot) 3f else 0f), cy - 11f * 0.39f - 0.5f, 11f,
                if (active) RED else if (hot) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY, Theme.FONT_SEMIBOLD)
        }
        ui.hits += vb.intersect(clip) to { startEdit(r) }
        ui.hits += track.expand(8f, 12f).intersect(clip) to {
            dragValue = r.value
            dragTrack = track
            applyDrag()
        }
    }

    private fun drawKeyButton(v: IntValue, clip: LayoutBounds, cx: Float, cy: Float) {
        val kb = LayoutBounds(cx, cy - 12f, 72f, 24f)
        val binding = bindingKey === v
        ui.card(kb, if (binding) RED.copy(a = 0.22f) else if (ui.hover(kb)) Theme.CARD_HOVER else Theme.CARD, 7f)
        if (binding) ui.ctx.drawShape(kb, ShapeStyle(Color(0f, 0f, 0f, 0f), 7f, 1f, RED))
        val name = when {
            binding -> I18n.text("Press a key")
            v.value == 0 -> I18n.text("None")
            else -> Keys.name(v.value) ?: "#${v.value}"
        }
        val s = ui.trim(name, kb.width - 10f, 11f, Theme.FONT_SEMIBOLD)
        ui.text(s, kb.x + (kb.width - ui.width(s, 11f, Theme.FONT_SEMIBOLD)) / 2f, cy - 11f * 0.39f - 0.5f, 11f,
            if (binding) RED else if (v.value == 0) Theme.TEXT_TERTIARY else Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        val hb = kb.intersect(clip)
        keyButtons += hb
        ui.hits += hb to { bindingKey = if (bindingKey === v) null else v }

        val reset = LayoutBounds(kb.right + 6f, kb.y, 52f, kb.height)
        ui.card(reset, if (ui.hover(reset)) Theme.CARD_HOVER else Theme.CARD, 7f)
        val label = I18n.text("Reset")
        ui.text(label, reset.x + (reset.width - ui.width(label, 11f, Theme.FONT_MEDIUM)) / 2f,
            cy - 11f * 0.39f - 0.5f, 11f, Theme.TEXT_SECONDARY, Theme.FONT_MEDIUM)
        val resetHit: Hit = reset.intersect(clip) to {
            bindingKey = null
            module.resetKeyBinding(v)
        }
        keyResetButtons += resetHit
        ui.hits += resetHit
    }

    /** 重置优先于鼠标录制，避免点击重置时反而绑定成鼠标左键。 */
    fun resetKeyAt(x: Int, y: Int): Boolean {
        // 只有"重置"按钮是鼠标下面最上层的东西时才算：被胶囊、菜单盖住的不算
        val top = ui.hits.firstOrNull { it.first.contains(x, y) } ?: return false
        val hit = keyResetButtons.firstOrNull { it === top } ?: return false
        commitEdit()
        screen.blurTextFields()
        hit.second.invoke()
        return true
    }

    private fun applyDrag() {
        val v = dragValue ?: return
        if (dragTrack.width <= 0f) return
        val p = ((ui.mx - dragTrack.x) / dragTrack.width).coerceIn(0f, 1f)
        when (v) {
            is IntValue -> v.setValue((v.minRange + p * (v.maxRange - v.minRange)).roundToInt())
            is FloatValue -> v.setValue(v.minRange + p * (v.maxRange - v.minRange))
        }
    }

    // ---------------------------------------------------------------- 按键

    /** 正在输入数值或录快捷键时的按键；返回 true 表示按键被吃掉了 */
    fun keyTyped(typedChar: Char, keyCode: Int): Boolean {
        // 取色器里输入十六进制：Enter 确定，Esc 取消
        if (hexEditing) {
            when {
                keyCode == Keys.RETURN || keyCode == Keys.NUMPADENTER -> applyHex()
                keyCode == Keys.ESCAPE -> hexEditing = false
                keyCode == Keys.BACK -> if (hexText.isNotEmpty()) hexText = hexText.dropLast(1)
                DangoClient.platform.ctrlDown && keyCode == Keys.A -> hexText = ""
                (typedChar.isDigit() || typedChar.lowercaseChar() in 'a'..'f') && hexText.length < 6 -> hexText += typedChar.uppercaseChar()
            }
            return true
        }
        if (picker != null && keyCode == Keys.ESCAPE) {
            closePicker()
            return true
        }
        // 正在输入数值：Enter 确定，Esc 取消
        if (editRow != null) {
            when {
                keyCode == Keys.RETURN || keyCode == Keys.NUMPADENTER -> commitEdit()
                keyCode == Keys.ESCAPE -> editRow = null
                keyCode == Keys.BACK -> if (editText.isNotEmpty()) editText = editText.dropLast(1)
                DangoClient.platform.ctrlDown && keyCode == Keys.A -> editText = ""
                (typedChar.isDigit() || typedChar == '.' || typedChar == ',' || typedChar == '-') && editText.length < 10 ->
                    editText += typedChar
            }
            return true
        }
        // 正在录按键：Esc 取消；Backspace / Delete 清空。
        val v = bindingKey ?: return false
        when {
            keyCode == Keys.ESCAPE -> {}
            (keyCode == Keys.BACK || keyCode == Keys.DELETE) && v.minRange <= 0 -> v.setValue(0)
            keyCode != 0 -> v.setValue(keyCode)
        }
        bindingKey = null
        return true
    }

    fun bindMouse(button: Int): Boolean {
        val value = bindingKey ?: return false
        // 左键 / 右键不能绑（绑上以后界面点不了），照常当点击处理
        if (allowedPlayerKey(Keys.mouse(button)) == Keys.NONE) return false
        value.setValue(Keys.mouse(button))
        bindingKey = null
        return true
    }
}
