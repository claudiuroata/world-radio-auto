package com.worldradio.auto.data.local

import android.content.Context
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.worldradio.auto.data.model.PlaybackQueueSnapshot
import com.worldradio.auto.data.model.Station
import java.io.File

object PlaybackQueueStore {

    private const val FILE_NAME = "last_playback_queue.json"
    private const val MAX_PERSISTED_STATIONS = 120

    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .addLast(KotlinJsonAdapterFactory())
            .build()
    }

    private val adapter by lazy {
        moshi.adapter(PlaybackQueueSnapshot::class.java)
    }

    private val fileLock = Any()

    /**
     * Bounds large country lists around [currentStationId] so persistence stays fast
     * while guaranteeing the active station remains inside the restored queue.
     */
    internal fun capAroundCurrent(
        stations: List<Station>,
        currentStationId: String?,
        maxItems: Int = MAX_PERSISTED_STATIONS
    ): List<Station> {
        val valid = stations.filter { it.id.isNotBlank() && it.streamUrl.isNotBlank() }
        if (valid.size <= maxItems || maxItems <= 0) return valid

        val currentIndex = valid.indexOfFirst { it.id == currentStationId }.takeIf { it >= 0 } ?: 0
        val half = maxItems / 2
        val start = (currentIndex - half)
            .coerceAtLeast(0)
            .coerceAtMost(valid.size - maxItems)
        return valid.subList(start, start + maxItems).toList()
    }

    internal fun encode(snapshot: PlaybackQueueSnapshot): String {
        return adapter.toJson(snapshot)
    }

    internal fun decode(json: String): PlaybackQueueSnapshot? {
        val trimmed = json.trim()
        if (!trimmed.startsWith("{")) return null
        val snapshot = runCatching { adapter.fromJson(trimmed) }.getOrNull() ?: return null
        if (snapshot.version < 1) return null
        val validStations = snapshot.stations.filter { it.id.isNotBlank() && it.streamUrl.isNotBlank() }
        return snapshot.copy(stations = validStations)
    }

    fun save(
        context: Context,
        stations: List<Station>,
        currentStationId: String?,
        parentId: String?,
        shuffleEnabled: Boolean,
        savedAtMillis: Long = System.currentTimeMillis()
    ) {
        val capped = capAroundCurrent(stations, currentStationId)
        val snapshot = PlaybackQueueSnapshot(
            version = 1,
            stations = capped,
            currentStationId = currentStationId,
            parentId = parentId,
            shuffleEnabled = shuffleEnabled,
            savedAtMillis = savedAtMillis
        )
        writeSnapshot(context, snapshot)
    }

    fun updateShuffleState(context: Context, shuffleEnabled: Boolean) {
        val existing = load(context) ?: PlaybackQueueSnapshot(version = 1)
        writeSnapshot(
            context,
            existing.copy(
                shuffleEnabled = shuffleEnabled,
                savedAtMillis = System.currentTimeMillis()
            )
        )
    }

    fun load(context: Context): PlaybackQueueSnapshot? {
        synchronized(fileLock) {
            return runCatching {
                val file = File(context.filesDir, FILE_NAME)
                if (!file.exists()) return null
                decode(file.readText(Charsets.UTF_8))
            }.getOrNull()
        }
    }

    private fun writeSnapshot(context: Context, snapshot: PlaybackQueueSnapshot) {
        synchronized(fileLock) {
            runCatching {
                val target = File(context.filesDir, FILE_NAME)
                val temp = File(context.filesDir, "$FILE_NAME.tmp")
                temp.writeText(encode(snapshot), Charsets.UTF_8)
                if (!temp.renameTo(target)) {
                    target.writeText(encode(snapshot), Charsets.UTF_8)
                    temp.delete()
                }
            }
        }
    }
}
