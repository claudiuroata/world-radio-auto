package com.worldradio.auto.data.local

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.worldradio.auto.data.model.Station
import com.worldradio.auto.data.model.StationBackupPayload

object StationBackupCodec {

    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .addLast(KotlinJsonAdapterFactory())
            .build()
    }

    private val adapter by lazy {
        moshi.adapter(StationBackupPayload::class.java).indent("  ")
    }

    fun encode(stations: List<Station>, exportedAtMillis: Long = System.currentTimeMillis()): String {
        val payload = StationBackupPayload(
            version = 1,
            exportedAtMillis = exportedAtMillis,
            stations = stations
        )
        return adapter.toJson(payload)
    }

    fun decode(json: String): List<Station> {
        val trimmed = json.trim()
        require(trimmed.startsWith("{")) { "Invalid backup file format" }
        val payload = adapter.fromJson(trimmed)
            ?: throw IllegalArgumentException("Empty or unreadable backup file")
        require(payload.version >= 1) { "Unsupported backup version: ${payload.version}" }
        return payload.stations.filter { station ->
            station.id.isNotBlank() && station.name.isNotBlank() && station.streamUrl.isNotBlank()
        }
    }
}
