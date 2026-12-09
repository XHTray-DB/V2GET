package com.v2ray.ang.core

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * Runs the Aether core (https://github.com/CluvexStudio/Aether) as a child process of the app and keeps it
 * alive for as long as an `aether://` server is the one connected. Aether exposes a local SOCKS5 proxy on
 * [PORT]; the Xray config of such a server is a SOCKS outbound to it (see AetherFmt). The app itself is kept
 * out of the VPN, so the process' own sockets leave the phone directly.
 *
 * The binary is shipped as `libaether.so` in `app/libs/<abi>/` (the Termux/Android build of the release, renamed).
 */
object AetherCore {
    const val SCHEME = "aether://"
    const val HOST = "127.0.0.1"
    const val PORT = 18190
    private const val BIN = "libaether.so"
    private const val READY_WAIT_MS = 10_000L

    @Volatile
    private var process: Process? = null

    /** The command-line flags a link stands for. Only flags known to exist are produced; unknown parameters are ignored. */
    internal fun buildArgs(link: String, configPath: String): List<String> {
        val uri = URI(link)
        val q = (uri.rawQuery ?: "").split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=').lowercase() to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        val args = mutableListOf("--bind", "$HOST:$PORT", "--config", configPath)
        val protocol = q["protocol"]?.lowercase() ?: "masque"
        when (protocol) {
            "masque" -> args += "--masque"
            "wg", "wireguard" -> args += "--wg"
            "gool" -> args += "--gool"
            "mim" -> args += "--mim"
        }
        if (uri.host != null && uri.port > 0 && protocol == "masque") args += listOf("--peer", "${uri.host}:${uri.port}")
        q["scan"]?.takeIf { it.isNotBlank() }?.let { args += listOf("--scan", it) }
        when (q["ip"]?.lowercase()) {
            "v4", "4" -> args += "-4"
            "v6", "6" -> args += "-6"
        }
        if (protocol == "masque" && q["transport"].equals("h2", true)) args += "--h2"
        if (protocol == "masque") q["sni"]?.takeIf { it.isNotBlank() }?.let { args += listOf("--masque-sni", it) }
        // fingerprint, psiphon, psiphon_mode, cdn_sets, region: their flag names are not confirmed, so they are not passed.
        return args
    }

    @Synchronized
    @Throws(Exception::class)
    fun start(context: Context, link: String) {
        stop()
        val bin = File(context.applicationInfo.nativeLibraryDir, BIN)
        if (!bin.exists()) throw IllegalStateException("Aether core is not in the app ($BIN)")
        val cmd = listOf(bin.absolutePath) + buildArgs(link, File(context.filesDir, "aether.toml").absolutePath)
        LogUtil.i(AppConfig.TAG, "AetherCore: ${cmd.drop(1)}")
        val builder = ProcessBuilder(cmd).redirectErrorStream(true).directory(context.filesDir)
        builder.environment()["HOME"] = context.filesDir.absolutePath
        val p = builder.start()
        p.outputStream.close() // no terminal: a prompt reads the end of input and takes its default
        process = p
        thread(isDaemon = true, name = "aether-log") {
            try {
                p.inputStream.bufferedReader().forEachLine { LogUtil.d(AppConfig.TAG, "aether: $it") }
            } catch (_: Exception) {
            }
        }
        waitReady(p)
    }

    private fun exited(p: Process): Boolean = try {
        p.exitValue(); true
    } catch (e: IllegalThreadStateException) {
        false
    }

    private fun waitReady(p: Process) {
        val end = System.currentTimeMillis() + READY_WAIT_MS
        while (System.currentTimeMillis() < end) {
            if (exited(p)) throw IllegalStateException("Aether core stopped (code ${p.exitValue()})")
            try {
                Socket().use { it.connect(InetSocketAddress(HOST, PORT), 300) }
                return
            } catch (_: Exception) {
                Thread.sleep(250)
            }
        }
        LogUtil.w(AppConfig.TAG, "AetherCore: proxy not open yet, going on")
    }

    @Synchronized
    fun stop() {
        process?.let {
            try {
                it.destroy()
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "AetherCore: stop failed", e)
            }
        }
        process = null
    }
}
