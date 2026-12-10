package com.v2ray.ang.v2get

import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The order of a start:
 * 1) TCP test of the peers of the Aether links (direct), fastest first.
 * 2) Aether is started with the best one and proved with a SOCKS request; if it does not carry traffic the next one is tried.
 * 3) Through that Aether tunnel (its SOCKS port) a TCP connection to every Xray server is made; the answers rank them.
 * 4) The tunnel is built: Aether (already running, reused) > the best Xray server > internet.
 */
object V2GetPreflight {
    private const val AETHER_TRIES = 4
    private const val PROOF_HOST = "www.gstatic.com"
    private const val PROOF_PORT = 443
    private const val PROOF_TIMEOUT_MS = 8_000
    private const val SERVER_TIMEOUT_MS = 6_000
    private const val SERVER_PARALLEL = 24
    private const val TOTAL_BUDGET_MS = 40_000L

    /** Families a TCP connection cannot judge (UDP based). */
    private val UNTESTABLE = setOf("HYSTERIA2", "WIREGUARD", "AETHER")

    /** SOCKS5 CONNECT to [host]:[port] through the local proxy on [socksPort]; milliseconds until the reply, -1 on failure. */
    internal fun socksConnectMs(socksPort: Int, host: String, port: Int, timeoutMs: Int): Long {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(AetherCore.HOST, socksPort), 2_000)
                s.soTimeout = timeoutMs
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                out.write(byteArrayOf(5, 1, 0)); out.flush()
                val greet = ByteArray(2)
                if (!readFully(inp, greet) || greet[0].toInt() != 5 || greet[1].toInt() != 0) return -1L
                val hb = host.toByteArray(Charsets.US_ASCII)
                if (hb.isEmpty() || hb.size > 255) return -1L
                val req = ByteArray(7 + hb.size)
                req[0] = 5; req[1] = 1; req[2] = 0; req[3] = 3; req[4] = hb.size.toByte()
                System.arraycopy(hb, 0, req, 5, hb.size)
                req[5 + hb.size] = (port shr 8).toByte(); req[6 + hb.size] = (port and 0xFF).toByte()
                val t0 = System.nanoTime()
                out.write(req); out.flush()
                val head = ByteArray(4)
                if (!readFully(inp, head) || head[1].toInt() != 0) return -1L
                val ms = (System.nanoTime() - t0) / 1_000_000L
                ms.coerceAtLeast(1L)
            }
        } catch (e: Exception) {
            -1L
        }
    }

    private fun readFully(inp: java.io.InputStream, buf: ByteArray): Boolean {
        var n = 0
        while (n < buf.size) {
            val r = inp.read(buf, n, buf.size - n)
            if (r < 0) return false
            n += r
        }
        return true
    }

    private const val KEY_OK_AT = "V2GET_LAST_OK_AT"
    private const val OK_TTL_MS = 6 * 60 * 60 * 1000L
    private const val CHUNK = 24
    private const val ENOUGH = 5

    /** A connection came up: for a while the next start skips every test and goes straight to the same hop and server. */
    fun markOk() = MmkvManager.encodeSettings(KEY_OK_AT, System.currentTimeMillis().toString())

    fun clearOk() = MmkvManager.encodeSettings(KEY_OK_AT, "")

    /**
     * True when the next start needs no search: the person pressed connect (not a switch after a failure), the last
     * connection came up less than six hours ago, and its Aether hop and server are still there and not set aside.
     */
    fun canSkip(auto: Boolean): Boolean {
        if (auto) return false
        val at = MmkvManager.decodeSettingsString(KEY_OK_AT)?.toLongOrNull() ?: return false
        if (System.currentTimeMillis() - at > OK_TTL_MS) return false
        val guid = V2GetConfigSource.selectedGuid() ?: return false
        if (guid in V2GetHealth.bad()) return false
        return V2GetAether.activeFor(guid) != null
    }

    /** TCP times through the Aether SOCKS port, in the order of the list, a chunk at a time; stops at [ENOUGH] answers. */
    private suspend fun testThrough(socks: Int, candidates: List<V2GetServer>): Pair<Map<String, Long>, List<String>> {
        val good = HashMap<String, Long>()
        val failed = ArrayList<String>()
        val gate = Semaphore(SERVER_PARALLEL)
        withTimeoutOrNull(TOTAL_BUDGET_MS) {
            for (chunk in candidates.chunked(CHUNK)) {
                coroutineScope {
                    chunk.map { s ->
                        async {
                            val p = MmkvManager.decodeServerConfig(s.guid)
                            val host = p?.server.orEmpty()
                            val port = p?.serverPort?.toIntOrNull() ?: 0
                            if (host.isEmpty() || port <= 0 || s.family in UNTESTABLE) return@async
                            gate.acquire()
                            try {
                                val ms = socksConnectMs(socks, host, port, SERVER_TIMEOUT_MS)
                                synchronized(good) { if (ms > 0L) good[s.guid] = ms else failed += s.guid }
                            } finally {
                                gate.release()
                            }
                        }
                    }.awaitAll()
                }
                if (good.size >= ENOUGH) break
            }
        }
        return good to failed
    }

    /**
     * Aether first (TCP rank of its peers, start, then the Xray servers are tried THROUGH it: that answer is the only
     * proof it needs, so no extra request). An Aether link through which no server answers is dropped for the next.
     * False when no Aether link could be started. The chosen server is selected.
     */
    suspend fun run(auto: Boolean, progress: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val links = V2GetConfigSource.aetherLinks()
        if (links.isEmpty()) return@withContext false

        progress("تست TCP سرورهای Aether")
        val ranked = V2GetAether.rank(links).take(AETHER_TRIES)
        val context = AngApplication.application
        val servers = V2GetConfigSource.loadServers().filter { it.family != "AETHER" }
        val bad = V2GetHealth.bad()
        val candidates = servers.filter { it.guid !in bad }
        var firstUp: String? = null
        var chosen: String? = null
        for ((i, link) in ranked.withIndex()) {
            progress("اتصال به Aether (${i + 1} از ${ranked.size})")
            val started = try {
                AetherCore.ensure(context, link); true
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "V2GetPreflight: Aether start failed", e)
                false
            }
            if (!started) {
                AetherCore.stop()
                // A missing binary fails the same way for every link: do not wait through the other tries.
                if (AetherCore.lastErrorIsMissingBinary) break
                continue
            }
            if (firstUp == null) firstUp = link
            val socks = AetherCore.socksPort(link)
            progress("تست TCP سرورهای Xray از داخل Aether")
            val (good, failed) = testThrough(socks, candidates)
            LogUtil.i(AppConfig.TAG, "V2GetPreflight: ${good.size} Xray servers answered through Aether")
            if (good.isNotEmpty()) {
                V2GetHealth.markMany(good, failed)
                chosen = link
                break
            }
            AetherCore.stop()
        }
        // No Aether link carried a server: none is blamed; the first that started is used as it is.
        val hop = chosen ?: firstUp ?: return@withContext false
        if (chosen == null) {
            try { AetherCore.ensure(context, hop) } catch (e: Exception) { return@withContext false }
        }
        V2GetAether.setActive(hop)

        val ok = V2GetHealth.freshMap()
        val current = V2GetConfigSource.selectedGuid()
        val pick = when {
            !auto && current != null && ok[current] != null -> current
            else -> servers.filter { ok[it.guid] != null }
                .minByOrNull { ok.getValue(it.guid).tcp.takeIf { t -> t > 0L } ?: Long.MAX_VALUE }?.guid
        }
        pick?.let { V2GetConfigSource.selectServer(it) }
        true
    }
}
