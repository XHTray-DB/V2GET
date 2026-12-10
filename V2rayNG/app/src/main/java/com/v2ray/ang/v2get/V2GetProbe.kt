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

    /** The address a site sees, from Cloudflare's trace through the tunnel; null when the request fails. */
    suspend fun publicIp(timeoutMs: Int = 5_000): String? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = open("https://www.cloudflare.com/cdn-cgi/trace", timeoutMs)
            if (conn.responseCode != 200) return@withContext null
            conn.inputStream.bufferedReader().useLines { lines ->
                lines.firstOrNull { it.startsWith("ip=") }?.substringAfter("ip=")?.trim()?.takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** The lowest download speed (kilobytes per second) a tunnel may have. */
    const val MIN_KBPS = 15.0

    private val SPEED_URLS = listOf(
        "https://speed.cloudflare.com/__down?bytes=%d",
        "https://cachefly.cachefly.net/10mb.test",
    )

    /**
     * The download speed through the tunnel in kilobytes per second, or null when no address could be downloaded
     * (that says nothing about the tunnel: [reachable] judges whether it is alive). The download runs until its
     * end or [deadlineMs]; the figure is everything received divided by the time since the answer began.
     */
    suspend fun speedKBps(bytes: Int = 12_000_000, deadlineMs: Long = 8_000L): Double? = withContext(Dispatchers.IO) {
        for (template in SPEED_URLS) {
            val kbps = download(String.format(template, bytes), deadlineMs)
            if (kbps != null) return@withContext kbps
        }
        null
    }

    private fun download(url: String, deadlineMs: Long): Double? {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(url, 8_000)
            if (conn.responseCode != 200) return null
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            val start = System.nanoTime()
            val deadline = start + deadlineMs * 1_000_000L
            conn.inputStream.use { input ->
                while (System.nanoTime() < deadline) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                }
            }
            if (total < 2_000L) return null
            val seconds = maxOf((System.nanoTime() - start) / 1e9, 0.2)
            total / 1000.0 / seconds
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
