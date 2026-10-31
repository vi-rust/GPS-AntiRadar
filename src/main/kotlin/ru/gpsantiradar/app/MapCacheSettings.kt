package ru.gpsantiradar.app

import android.content.Context
import android.util.Log
import com.yandex.mapkit.MapKitFactory
import com.yandex.mapkit.storage.StorageManager
import com.yandex.runtime.Error

object MapCacheSettings {
    val limitsMb = listOf(0, 128, 256, 512, 1024, 2048)
    private val pending = mutableSetOf<Any>()
    private val storage: StorageManager get() = MapKitFactory.getInstance().storageManager

    fun selectedLimit(context: Context): Int = context.getSharedPreferences(
        AppSettings.PREFERENCES, Context.MODE_PRIVATE,
    ).getInt(AppSettings.MAP_CACHE_SIZE_MB, 0).takeIf { it in limitsMb } ?: 0

    fun limitTitle(mb: Int): String = if (mb == 0) "Автоматически" else "$mb МБ"

    fun applySavedLimit(context: Context) {
        val mb = selectedLimit(context)
        if (mb != 0) setLimit(mb) { success ->
            if (!success) Log.w("MapCacheSettings", "Could not apply saved cache limit")
        }
    }

    fun computeSize(callback: (Long?) -> Unit) = sizeRequest({ _, bytes -> callback(bytes) }) {
        storage.computeSize(it)
    }

    fun setLimit(mb: Int, callback: (Boolean) -> Unit) {
        require(mb in limitsMb)
        sizeRequest({ success, _ -> callback(success) }) { listener ->
            if (mb == 0) storage.resetMaxTileStorageSize(listener)
            else storage.setMaxTileStorageSize(mb.toLong() * 1024 * 1024, listener)
        }
    }

    private fun sizeRequest(
        callback: (Boolean, Long?) -> Unit,
        request: (StorageManager.SizeListener) -> Unit,
    ) {
        val listener = object : StorageManager.SizeListener {
            override fun onSuccess(size: Long?) {
                pending.remove(this)
                callback(true, size)
            }
            override fun onError(error: Error) {
                pending.remove(this)
                callback(false, null)
            }
        }
        pending.add(listener)
        try { request(listener) } catch (error: RuntimeException) {
            pending.remove(listener)
            Log.w("MapCacheSettings", "Cache operation failed", error)
            callback(false, null)
        }
    }

    fun clear(callback: (Boolean) -> Unit) {
        val listener = object : StorageManager.ClearListener {
            override fun onClearCompleted() {
                pending.remove(this)
                callback(true)
            }
        }
        pending.add(listener)
        try { storage.clear(listener) } catch (error: RuntimeException) {
            pending.remove(listener)
            Log.w("MapCacheSettings", "Cache clear failed", error)
            callback(false)
        }
    }
}
