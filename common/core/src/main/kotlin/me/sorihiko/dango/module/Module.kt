package me.sorihiko.dango.module

import me.sorihiko.dango.event.Listener

abstract class Module : Listener {
    val category = javaClass.getAnnotation(ModuleMeta::class.java).category
    val name = javaClass.getAnnotation(ModuleMeta::class.java).name
    var enabled = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                onEnable()
            }else {
                onDisable()
            }
        }

    /** 第一次启动（还没有配置文件）时要不要打开 */
    open val enabledByDefault: Boolean get() = true

    protected open fun onEnable() {}
    protected open fun onDisable() {}
}