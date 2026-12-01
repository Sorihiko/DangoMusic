package me.sorihiko.dango.service

interface Registry<T> {
    fun register(item: T)
}