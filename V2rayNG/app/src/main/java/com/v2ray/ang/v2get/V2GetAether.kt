package com.v2ray.ang.v2get

import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Aether as the first hop: Aether > server of the list > internet. The Aether links of `config-a.js` are not servers;
 * before a connection each one gets a TCP test of its peer, the fastest is kept as the active hop, and the Xray config
 * of every V2Get server dials through the local SOCKS port of that Aether core (dialerProxy).
 */
object V2GetAether {
    private const val KEY_ACTIVE = "V2GET_AETHER_ACTIVE"
    private const val TAG_HOP = "aether-hop"
    private const val TCP_TIMEOUT_MS = 3_000

    private fun tcpMs(peer: String): Long {
        val host = peer.substringBeforeLast(':')
        val port = peer.substringAfterLast(':').toIntOrNull() ?: return -1L
        val t0 = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), TCP_TIMEOUT_MS) }
            (System.nanoTime() - t0) / 1_000_000L
        } catch (e: Exception) {
            -1L
        }
    }

    /**
     * TCP-tests the peers of [links] in parallel and stores the fastest as the active hop. A link without a peer (it
     * scans) cannot be tested: it is taken only when no tested one answers. Returns the active link, or null without links.
     */
    fun pickBest(links: List<String>): String? {
        if (links.isEmpty()) {
            MmkvManager.encodeSettings(KEY_ACTIVE, "")
            return null
        }
        val pool = Executors.newFixedThreadPool(minOf(links.size, 8))
        val best = try {
            links.map { link ->
                link to pool.submit(Callable { AetherCore.peerOf(link)?.let { tcpMs(it) } ?: -1L })
            }.mapNotNull { (link, f) -> f.get().takeIf { it > 0L }?.let { link to it } }.minByOrNull { it.second }?.first
        } finally {
            pool.shutdownNow()
        }
        val chosen = best ?: links.firstOrNull { AetherCore.peerOf(it) == null } ?: links.first()
        LogUtil.i(AppConfig.TAG, "V2GetAether: active hop ${AetherCore.peerOf(chosen) ?: "(scan)"}")
        MmkvManager.encodeSettings(KEY_ACTIVE, chosen)
        return chosen
    }

    /** The links by the TCP time of their peer, fastest first; links that scan (no peer) and silent ones come last. */
    fun rank(links: List<String>): List<String> {
        if (links.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(links.size, 8))
        return try {
            val timed = links.map { link -> link to pool.submit(Callable { AetherCore.peerOf(link)?.let { tcpMs(it) } ?: -1L }) }
                .map { (l, f) -> l to f.get() }
            timed.filter { it.second > 0L }.sortedBy { it.second }.map { it.first } +
                timed.filter { it.second <= 0L && AetherCore.peerOf(it.first) == null }.map { it.first } +
                timed.filter { it.second <= 0L && AetherCore.peerOf(it.first) != null }.map { it.first }
        } finally {
            pool.shutdownNow()
        }
    }

    fun setActive(link: String) = MmkvManager.encodeSettings(KEY_ACTIVE, link)

    /** The active hop for the server [guid]; only the servers of the V2Get list are chained. */
    fun activeFor(guid: String?): String? {
        if (guid == null || guid == FALLBACK_GUID) return null
        // An Aether server is the whole tunnel; only an Xray server dials through the hop.
        if (MmkvManager.decodeServerConfig(guid)?.aetherLink != null) return null
        return MmkvManager.decodeSettingsString(KEY_ACTIVE)?.takeIf { it.isNotBlank() }
    }

    /** Adds the SOCKS outbound of the Aether core and points the main outbound's dialer at it. */
    /**
     * The ad network is let through: the "Block ads" rule of the routing sends its domain to the black hole, and the
     * ad of a guest would never load. The rule goes first, so it wins over every other.
     */
    /**
     * Brings the hop up: [link] first; when its core does not start, or the tunnel it opens does not carry a request,
     * the next link (the same local port) is tried. True with the working link made the active one.
     */
    fun ensureHop(context: android.content.Context, link: String): Boolean {
        val port = AetherCore.socksPort(link)
        var others: List<String>? = null
        var queue = listOf(link)
        var i = 0
        while (i < queue.size) {
            val l = queue[i++]
            try {
                AetherCore.ensure(context, l)
                // The port opens at once; the proof is a request through it.
                val ms = V2GetPreflight.socksConnectMs(port, "www.gstatic.com", 443, 8_000)
                if (ms > 0L) {
                    MmkvManager.encodeSettings(KEY_ACTIVE, l)
                    LogUtil.w(AppConfig.TAG, "V2GetFlow: hop ok (try $i) ${ms}ms")
                    return true
                }
                LogUtil.w(AppConfig.TAG, "V2GetFlow: hop carries nothing (try $i), next")
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "V2GetFlow: hop did not start (try $i): ${e.message}")
            }
            runCatching { AetherCore.stop() }
            if (others == null) {
                others = runCatching { V2GetConfigSource.aetherLinks() }.getOrDefault(emptyList())
                queue = queue + others.filter { it != link && AetherCore.socksPort(it) == port }
            }
        }
        return false
    }

    /**
     * A real test of the Xray servers through the running hop, ten at a time: the first batch that holds a server which
     * answers a request is the last one tried, and its fastest server becomes the selected one. The chosen guid, or null
     * when none answered (the selection stays as it was).
     */
    fun pickWorkingServer(context: android.content.Context): String? {
        val selected = MmkvManager.getSelectServer()
        val bad = V2GetHealth.bad()
        val all = V2GetConfigSource.loadServers().map { it.guid }
        val ordered = listOfNotNull(selected).filter { it in all } + all.filter { it != selected && it !in bad }
        val deadline = System.currentTimeMillis() + 75_000L
        ordered.chunked(10).forEachIndexed { index, chunk ->
            if (System.currentTimeMillis() > deadline) return null
            val batch = "v2get-pick-${System.currentTimeMillis()}-$index"
            val pool = Executors.newFixedThreadPool(chunk.size)
            val results = try {
                chunk.map { guid ->
                    guid to pool.submit(Callable {
                        val r = com.v2ray.ang.core.CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
                        if (!r.status) -1L
                        else com.v2ray.ang.core.CoreNativeManager.measureOutboundDelay(r.content, "https://www.gstatic.com/generate_204", batch)
                    })
                }.map { (g, f) -> g to runCatching { f.get() }.getOrDefault(-1L) }
            } finally {
                pool.shutdownNow()
            }
            val best = results.filter { it.second > 0L }.minByOrNull { it.second }
            LogUtil.w(AppConfig.TAG, "V2GetFlow: real test batch ${index + 1}: ${results.count { it.second > 0L }}/${chunk.size} answered")
            if (best != null) {
                V2GetConfigSource.selectServer(best.first)
                MmkvManager.setSelectServer(best.first)
                return best.first
            }
        }
        return null
    }

    fun allowAds(config: V2rayConfig) {
        config.routing.rules.add(
            0,
            V2rayConfig.RoutingBean.RulesBean(domain = listOf("domain:a-ads.com"), outboundTag = AppConfig.TAG_PROXY),
        )
    }

    fun chain(guid: String, config: V2rayConfig) {
        val link = activeFor(guid) ?: return
        val main = config.outbounds.firstOrNull { it.tag == AppConfig.TAG_PROXY } ?: return
        val hop = com.v2ray.ang.core.CoreOutboundBuilder.createInitOutbound(com.v2ray.ang.enums.EConfigType.SOCKS) ?: return
        hop.tag = TAG_HOP
        hop.settings?.address = AetherCore.HOST
        hop.settings?.port = AetherCore.socksPort(link)
        config.outbounds.add(hop)
        main.ensureSockopt().dialerProxy = TAG_HOP
    }

    /**
     * Diagnosis of the chain, written to the log: one request through the Aether hop alone and one through the whole chain
     * (the app's own SOCKS port), at two moments, so a dead hop can be told from a dead Xray server.
     */
    fun probeChain(aetherPort: Int, xrayPort: Int) {
        Thread {
            for (delayMs in longArrayOf(4_000L, 25_000L)) {
                Thread.sleep(delayMs)
                val a = probe(aetherPort)
                val c = probe(xrayPort)
                LogUtil.w(AppConfig.TAG, "V2GetFlow: probe after ${delayMs / 1000}s: hop-only[$aetherPort]=$a chain[$xrayPort]=$c")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun probe(port: Int): String {
        val t0 = System.currentTimeMillis()
        return try {
            val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", port))
            val c = java.net.URL("https://cp.cloudflare.com/generate_204").openConnection(proxy) as java.net.HttpURLConnection
            c.connectTimeout = 8_000
            c.readTimeout = 8_000
            val code = c.responseCode
            c.disconnect()
            "$code/${System.currentTimeMillis() - t0}ms"
        } catch (e: Exception) {
            "${e.javaClass.simpleName}/${System.currentTimeMillis() - t0}ms"
        }
    }

    private const val KEY_FALLBACK = "V2GET_AETHER_FALLBACK"
    private const val FALLBACK_GUID = "aether-psiphon"
    private const val CDN_SETS =
        "cloudflare,fastly,cloudfront,psiphon-akamai,psiphon-bunny,vercel,github,curated-fronting,legacy-android-overrides"

    fun fallbackOn(): Boolean = MmkvManager.decodeSettingsString(KEY_FALLBACK) == "1"

    private fun setFallback(on: Boolean) = MmkvManager.encodeSettings(KEY_FALLBACK, if (on) "1" else "")

    /** The server the next start uses: Aether's own Psiphon while it is chosen, else the selected Xray server. */
    fun startGuid(): String? = if (fallbackOn()) FALLBACK_GUID else V2GetConfigSource.selectedGuid()

    /**
     * Chooses what the next start connects to, without testing any server. [auto]: the app switches by itself, so a
     * server that is set aside is left; otherwise the person's choice stays. Only when the list holds no Xray server,
     * or every one is set aside, Aether's own Psiphon is used. True when Psiphon was chosen.
     */
    fun chooseStart(auto: Boolean): Boolean {
        setFallback(false)
        val servers = V2GetConfigSource.loadServers()
        val bad = V2GetHealth.bad()
        val current = V2GetConfigSource.selectedGuid()
        val target = when {
            servers.isEmpty() -> null
            !auto && current != null -> current
            current != null && current !in bad -> current
            else -> {
                val fresh = V2GetHealth.freshMap()
                servers.filter { it.guid !in bad && fresh[it.guid] != null }
                    .minByOrNull { fresh.getValue(it.guid).tcp.takeIf { t -> t > 0L } ?: Long.MAX_VALUE }?.guid
                    ?: servers.firstOrNull { it.guid !in bad }?.guid
            }
        }
        if (target != null) {
            // The hop: the Aether link whose peer answers fastest; the Xray server dials through it.
            val hops = V2GetConfigSource.aetherLinks()
            V2GetAether.pickBest(hops)
            com.v2ray.ang.util.LogUtil.w(AppConfig.TAG, "V2GetFlow: choose: xray=${V2GetConfigSource.loadServers().size} hops=${hops.size} active=${!MmkvManager.decodeSettingsString(KEY_ACTIVE).isNullOrBlank()}")
            V2GetConfigSource.selectServer(target)
            return false
        }
        return useFallback()
    }

    private fun useFallback(): Boolean {
        val base = MmkvManager.decodeSettingsString(KEY_ACTIVE)?.takeIf { it.isNotBlank() } ?: return false
        val link = psiphonLink(base) ?: return false
        val profile = ProfileItem.create(EConfigType.SOCKS)
        profile.remarks = "Aether Psiphon"
        profile.server = AetherCore.HOST
        profile.serverPort = AetherCore.socksPort(link).toString()
        profile.aetherLink = link
        MmkvManager.encodeServerConfig(FALLBACK_GUID, profile)
        MmkvManager.setSelectServer(FALLBACK_GUID)
        setFallback(true)
        return true
    }

    /** The command of [base] with Aether's Psiphon switched on: its own bind and psiphon flags replace the old ones. */
    private fun psiphonLink(base: String): String? {
        val tokens = mutableListOf<String>()
        val cli = AetherCore.cliArgsOf(base)
        if (cli != null) {
            var i = 0
            while (i < cli.size) {
                val t = cli[i]
                when {
                    t == "--bind" || t == "--config" -> i += 2
                    t == "--psiphon" -> i += 1
                    t.startsWith("--psiphon-") -> i += 2
                    else -> { tokens += t; i += 1 }
                }
            }
        } else {
            tokens += listOf("--protocol", "masque", "--scan", "balanced", "--ip", "v4", "--h2")
            AetherCore.peerOf(base)?.let { tokens += listOf("--peer", it) }
        }
        tokens += listOf(
            "--bind", "127.0.0.1:10820", "--psiphon", "--psiphon-bind", "127.0.0.1:10821",
            "--psiphon-mode", "auto", "--psiphon-cdn-sets", CDN_SETS, "--psiphon-server-entries", "shipped-list",
        )
        return AetherCore.linkFromCommand(tokens.joinToString(" "), "Aether Psiphon", 0)
    }
}
