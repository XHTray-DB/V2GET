package com.v2ray.ang.v2get

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.handler.MmkvManager

/**
 * What the app has learned about each server: the TCP time and the real (through the server) delay of the healthy
 * ones, cached for a while so a start does not test them again, and the set of bad ones, kept aside until the list
 * is downloaded again. The subscription is downloaded again only when no healthy server is left.
 */
object V2GetHealth {
    private const val KEY_OK = "V2GET_HEALTH_OK"
    private const val KEY_BAD = "V2GET_HEALTH_BAD"

    /** How long a measurement is trusted. */
    private const val TTL_MS = 30 * 60 * 1000L

    data class Entry(val tcp: Long, val real: Long, val ts: Long, val mbps: Double = 0.0) {
        val fresh: Boolean get() = System.currentTimeMillis() - ts < TTL_MS
    }

    private fun loadOk(): Map<String, Entry> = try {
        JsonParser.parseString(MmkvManager.decodeSettingsString(KEY_OK).orEmpty().ifEmpty { "{}" }).asJsonObject
            .entrySet().associate { (g, v) ->
                val o = v.asJsonObject
                g to Entry(o.get("tcp").asLong, o.get("real").asLong, o.get("ts").asLong, o.get("mbps")?.asDouble ?: 0.0)
            }
    } catch (e: Exception) {
        emptyMap()
    }

    private fun saveOk(map: Map<String, Entry>) {
        val json = JsonObject()
        map.forEach { (g, e) ->
            json.add(g, JsonObject().apply { addProperty("tcp", e.tcp); addProperty("real", e.real); addProperty("ts", e.ts); addProperty("mbps", e.mbps) })
        }
        MmkvManager.encodeSettings(KEY_OK, json.toString())
    }

    fun bad(): Set<String> = try {
        JsonParser.parseString(MmkvManager.decodeSettingsString(KEY_BAD).orEmpty().ifEmpty { "[]" })
            .asJsonArray.map { it.asString }.toSet()
    } catch (e: Exception) {
        emptySet()
    }

    private fun saveBad(set: Set<String>) {
        MmkvManager.encodeSettings(KEY_BAD, JsonArray().apply { set.forEach { add(it) } }.toString())
    }

    /** The entry of a healthy server (null when unknown, bad, or stale). */
    fun fresh(guid: String): Entry? = loadOk()[guid]?.takeIf { it.fresh && guid !in bad() }

    /** Healthy servers with a real delay, by guid. */
    fun realDelays(): Map<String, Long> {
        val badSet = bad()
        return loadOk().filter { it.key !in badSet && it.value.real > 0L }.mapValues { it.value.real }
    }

    /** A server passed the TCP test (tcp > 0) and maybe the real one (real > 0). It leaves the bad set. */
    fun markGood(guid: String, tcp: Long, real: Long) {
        val old = loadOk()[guid]
        saveOk(loadOk() + (guid to Entry(if (tcp > 0) tcp else old?.tcp ?: -1L, if (real > 0) real else -1L, System.currentTimeMillis(), old?.mbps ?: 0.0)))
        if (guid in bad()) saveBad(bad() - guid)
    }

    /** The download speed measured through this server (megabits per second). */
    fun markSpeed(guid: String, mbps: Double) {
        val old = loadOk()[guid]
        saveOk(loadOk() + (guid to Entry(old?.tcp ?: -1L, old?.real ?: -1L, System.currentTimeMillis(), mbps)))
        if (guid in bad()) saveBad(bad() - guid)
    }

    /**
     * The real delays turned into one score where the speed counts: the delay plus the time a 1.5 MB page takes at the
     * measured speed. A server with no measured speed is taken as 10 Mbps, so one measured fast goes before it
     * and one measured slow behind it. The lowest score is the best server.
     */
    fun scores(real: Map<String, Long>): Map<String, Long> {
        val entries = loadOk()
        return real.mapValues { (guid, delay) ->
            val mbps = entries[guid]?.mbps ?: 0.0
            delay + if (mbps > 0.0) (12_000.0 / mbps).toLong().coerceAtMost(12_000L) else 1_200L
        }
    }

    fun markBad(guid: String) {
        if (guid.isEmpty()) return
        saveBad(bad() + guid)
        saveOk(loadOk() - guid)
    }

    /** True when no stored server is left that is not bad: only then the subscription is downloaded again. */
    fun noHealthyLeft(guids: List<String>): Boolean {
        if (guids.isEmpty()) return true
        val badSet = bad()
        return guids.all { it in badSet }
    }

    fun clear() {
        MmkvManager.encodeSettings(KEY_OK, "")
        MmkvManager.encodeSettings(KEY_BAD, "")
    }
}
