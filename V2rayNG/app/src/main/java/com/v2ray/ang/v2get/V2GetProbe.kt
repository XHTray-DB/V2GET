package com.v2ray.ang.v2get

import com.v2ray.ang.handler.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Tests the running tunnel itself: a request through the core's local proxy. [reachable] says whether any traffic
 * passes at all, [speedMbps] measures a real download through the server.
 */
object V2GetProbe {
    private val REACH_URLS = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204")

    private fun open(url: String, timeoutMs: Int): HttpURLConnection {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", SettingsManager.getHttpPort()))
        return (URL(url).openConnection(proxy) as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            instanceFollowRedirects = false
        }
    }

    /** True when a request through the tunnel is answered. */
    suspend fun reachable(timeoutMs: Int = 6_000): Boolean = withContext(Dispatchers.IO) {
        for (url in REACH_URLS) {
            var conn: HttpURLConnection? = null
            try {
                conn = open(url, timeoutMs)
                val code = conn.responseCode
                if (code == 204 || code == 200) return@withContext true
            } catch (e: Exception) {
                // The next address is tried.
            } finally {
                conn?.disconnect()
            }
        }
        false
    }

    /**
     * The download speed through the tunnel in megabits per second, or null when nothing could be downloaded. A free
     * server is often fast for the first seconds and then slowed down, so a download that lasts six seconds or more is
     * judged by its last four seconds too, and the lower of the two figures is the answer.
     */
    suspend fun speedMbps(bytes: Int = 12_000_000, deadlineMs: Long = 9_000L): Double? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = open("https://speed.cloudflare.com/__down?bytes=$bytes", 8_000)
            if (conn.responseCode != 200) return@withContext null
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            val samples = ArrayList<Pair<Long, Long>>()
            val start = System.nanoTime()
            val deadline = start + deadlineMs * 1_000_000L
            conn.inputStream.use { input ->
                while (System.nanoTime() < deadline) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    val now = System.nanoTime()
                    if (samples.isEmpty() || now - samples.last().first >= 250_000_000L) samples += now to total
                }
            }
            val end = System.nanoTime()
            val seconds = (end - start) / 1e9
            if (total < 20_000L || seconds <= 0.0) return@withContext null
            val average = total * 8 / 1e6 / seconds
            if (seconds >= 6.0) {
                val from = end - 4_000_000_000L
                val first = samples.firstOrNull { it.first >= from }
                if (first != null && end > first.first) {
                    val tail = (total - first.second) * 8 / 1e6 / ((end - first.first) / 1e9)
                    return@withContext minOf(average, tail)
                }
            }
            average
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
