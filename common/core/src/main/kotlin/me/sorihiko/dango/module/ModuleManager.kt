package me.sorihiko.dango.module

import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.event.EventManager
import me.sorihiko.dango.service.Registry
import me.sorihiko.dango.service.Service

class ModuleManager(private val eventManager: EventManager) : Service, Registry<Module> {

    val modules = mutableMapOf<Category, MutableList<Module>>()

    override fun load() {
        modules.values.flatten().forEach { module ->
            try {
                eventManager.addListener(module)
            }catch (e: Exception) {
                DangoLogger.error("${module.name} init failed, skip. {}", e)
            }
        }
    }

    override fun register(item: Module) {
        modules.computeIfAbsent(item.category) { mutableListOf() }.add(item)
    }

    fun <T : Module> get(clazz: Class<T>): T {
        val module = modules.values.flatten().firstOrNull { clazz.isInstance(it) }
            ?: throw IllegalStateException("Module not registered: ${clazz.name}")

        return clazz.cast(module)
    }
}