package com.v2ray.ang.v2get

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.handler.MmkvManager
import java.net.HttpURLConnection
import java.net.URL

/**
 * A required update that cannot be skipped. Once the panel (426) or `version.json` says this build is too old, the
 * demand is written down and holds for this very build, whatever the network does afterwards: no connection starts
 * from any entry (screen, tile, shortcut, boot), and the update screen comes first. It ends only with a new build
 * (another version code) or, for a demand of the panel, when the panel itself answers that the build is fine.
 */
object V2GetForceUpdate {
    private const val KEY = "V2GET_UPDATE_REQUIRED"
    const val RELEASES_URL = "https://github.com/XHTray-DB/V2GET/releases/latest"
    private const val REMOTE_URL = "https://raw.githubusercontent.com/XHTray-DB/Pattconf/main/version.json"
    private const val SRC_PANEL = "panel"
    private const val SRC_REMOTE = "remote"

    private fun write(info: V2GetUpdateInfo, source: String) {
        val o = JsonObject().apply {
            addProperty("code", BuildConfig.VERSION_CODE)
            addProperty("source", source)
            addProperty("version", info.version)
            addProperty("url", info.url)
            addProperty("notes", info.notes)
        }
        MmkvManager.encodeSettings(KEY, o.toString())
    }

    /** The panel said (426) that this build is too old. */
    fun rememberFromPanel(info: V2GetUpdateInfo) = write(info, SRC_PANEL)

    private fun read(): JsonObject? = try {
        MmkvManager.decodeSettingsString(KEY)?.takeIf { it.isNotBlank() }
            ?.let { JsonParser.parseString(it).asJsonObject }
            ?.takeIf { it.get("code")?.asInt == BuildConfig.VERSION_CODE } // another build: the demand is over
    } catch (_: Exception) {
        null
    }

    /** True when version name [a] is newer than [b] (numbers compared part by part: 5.0.2 > 5.0.1); false if either is unreadable. */
    internal fun isNewer(a: String, b: String): Boolean {
        fun parts(v: String) = Regex("^v?(\\d+(?:\\.\\d+){0,3})", RegexOption.IGNORE_CASE).find(v.trim())?.groupValues?.get(1)?.split('.')?.map { it.toInt() }
        val x = parts(a) ?: return false
        val y = parts(b) ?: return false
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /**
     * What the update screen shows while the demand stands; null when there is none. A demand whose version is not
     * newer than this app's own is no demand: updating to it would change nothing, so the app is never held for it.
     */
    fun pendingInfo(): V2GetUpdateInfo? {
        val o = read() ?: return null
        fun t(n: String) = o.get(n)?.takeIf { e -> e.isJsonPrimitive }?.asString.orEmpty()
        val version = t("version")
        if (version.isNotBlank() && !isNewer(version, BuildConfig.VERSION_NAME)) {
            clear()
            return null
        }
        return V2GetUpdateInfo(version, t("url").ifBlank { RELEASES_URL }, t("notes"))
    }

    fun pending(): Boolean = pendingInfo() != null

    fun clear() = MmkvManager.encodeSettings(KEY, "")

    /** The panel answered that this build is fine: what it demanded before is lifted (a demand of `version.json` is not). */
    fun panelAnsweredOk() {
        if (read()?.get("source")?.asString == SRC_PANEL) clear()
    }

    /**
     * The second source, independent of the panel: `version.json` of the repository, `min_version_code`. Blocking.
     * A build below it is marked at once; a reachable file that no longer demands lifts its own earlier demand.
     * An unreachable file changes nothing.
     */
    fun checkRemote() {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(REMOTE_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000; readTimeout = 5_000; useCaches = false
            }
            if (conn.responseCode != 200) return
            val root = JsonParser.parseString(conn.inputStream.bufferedReader().use { it.readText() }).asJsonObject
            val min = root.get("min_version_code")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            fun t(n: String) = root.get(n)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            // The build code alone is not enough: it is the same in every release, so a file that asks for more than
            // it would hold the newest app too. The file must also name a version newer than this one.
            val latest = t("latest_version")
            if (min > BuildConfig.VERSION_CODE && (latest.isBlank() || isNewer(latest, BuildConfig.VERSION_NAME))) {
                write(V2GetUpdateInfo(t("latest_version"), t("update_url").ifBlank { RELEASES_URL }, t("notes")), SRC_REMOTE)
            } else if (read()?.get("source")?.asString == SRC_REMOTE) {
                clear()
            }
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }
    }
}
