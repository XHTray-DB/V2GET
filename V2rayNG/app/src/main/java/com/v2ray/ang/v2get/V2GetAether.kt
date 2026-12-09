package com.v2ray.ang.v2get

import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.dto.V2rayConfig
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

    /** The active hop for the server [guid]; only the servers of the V2Get list are chained. */
    fun activeFor(guid: String?): String? =
        if (V2GetConfigSource.isV2GetGuid(guid)) MmkvManager.decodeSettingsString(KEY_ACTIVE)?.takeIf { it.isNotBlank() } else null

    /** Adds the SOCKS outbound of the Aether core and points the main outbound's dialer at it. */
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
}
