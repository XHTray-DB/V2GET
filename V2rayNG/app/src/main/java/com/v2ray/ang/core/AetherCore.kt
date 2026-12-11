package com.v2ray.ang.core

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * Runs the Aether core (https://github.com/CluvexStudio/Aether) as a child process of the app and keeps it
 * alive for as long as an `aether://` server is the one connected. Aether exposes a local SOCKS5 proxy; the
 * Xray config of such a server is a SOCKS outbound to it (see AetherFmt). The app itself is kept out of the
 * VPN, so the process' own sockets leave the phone directly.
 *
 * A server comes from one of two kinds of line in `config-a.js`:
 *  - an `aether://host:port?protocol=...` link (a few flags are built from it, see [buildArgs]);
 *  - a full command line, `aether --bind 127.0.0.1:10820 --masque-sni chatgpt.com ... --psiphon-bind 127.0.0.1:10819`,
 *    exactly as typed in Termux. Its flags are passed to the core as they are ([linksFromCommands]).
 *
 * The binary is shipped as `libaether.so` in `app/libs/<abi>/` (the Termux/Android build of the release, renamed).
 */
object AetherCore {
    const val SCHEME = "aether://"
    const val HOST = "127.0.0.1"
    const val PORT = 18190
    private const val BIN = "libaether.so"
    private const val READY_WAIT_MS = 10_000L

    /** A command line scans, connects and starts Psiphon through the tunnel: it gets far longer to open its port. */
    private const val CLI_READY_WAIT_MS = 120_000L

    /** The query parameter of a link made from a command line: its flags, one after the other, split by [CLI_SEP]. */
    private const val CLI_PARAM = "cli"
    private const val CLI_SEP = '\u001F'

    /** `aether -...` up to the end of the line or the quote that closes it (a JS string); never `aether://`. */
    private val COMMAND = Regex("""(?<![A-Za-z0-9_./:-])aether[ \t]+-[^\r\n"'`]*""")
    private val HOST_PORT = Regex("""[A-Za-z0-9.-]+:\d{1,5}""")

    @Volatile
    private var process: Process? = null

    private fun queryOf(link: String): Map<String, String> {
        val uri = URI(link)
        return (uri.rawQuery ?: "").split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=').lowercase() to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
    }

    /** The Psiphon region (two letters, like `DE`) a link asks for; null when it names none. */
    internal fun regionOf(link: String): String? =
        cliArgsOf(link)?.let { flagValue(it, "--psiphon-region") }?.trim()?.uppercase()?.takeIf { it.length == 2 }

    private fun flagValue(args: List<String>, flag: String): String? {
        val i = args.indexOf(flag)
        return if (i >= 0 && i < args.lastIndex) args[i + 1] else null
    }

    /** Splits a command line into its words; single or double quotes keep spaces inside one word. */
    internal fun tokenize(command: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var started = false
        for (c in command) {
            when {
                quote != null -> if (c == quote) quote = null else cur.append(c)
                c == '"' || c == '\'' -> {
                    quote = c
                    started = true
                }
                c.isWhitespace() -> if (started || cur.isNotEmpty()) {
                    out += cur.toString()
                    cur.clear()
                    started = false
                }
                else -> cur.append(c)
            }
        }
        if (started || cur.isNotEmpty()) out += cur.toString()
        return out
    }

    /** The flags of a link made from a command line, or null for an ordinary `aether://` link. */
    internal fun cliArgsOf(link: String): List<String>? = try {
        queryOf(link)[CLI_PARAM]?.split(CLI_SEP)?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        null
    }

    /**
     * The local port the Xray outbound must dial: with Psiphon on, its own `--psiphon-bind` (the traffic leaves
     * through Psiphon); otherwise `--bind`; an ordinary link keeps [PORT].
     */
    internal fun socksPort(link: String): Int {
        val args = cliArgsOf(link) ?: return PORT
        fun portOf(flag: String): Int? = flagValue(args, flag)?.substringAfterLast(':')?.toIntOrNull()
        val psiphon = if ("--psiphon" in args) portOf("--psiphon-bind") else null
        return psiphon ?: portOf("--bind") ?: PORT
    }

    /** The `host:port` of the server the core dials (`--peer`, or the host of an ordinary link); null when it scans for one. */
    internal fun peerOf(link: String): String? = try {
        val cli = cliArgsOf(link)
        if (cli != null) flagValue(cli, "--peer")?.takeIf { HOST_PORT.matches(it) }
        else URI(link).let { if (!it.host.isNullOrEmpty() && it.port > 0) "${it.host}:${it.port}" else null }
    } catch (e: Exception) {
        null
    }

    /** The link a command line stands for. [name] is what the server list shows. Null when it holds no flag. */
    internal fun linkFromCommand(command: String, name: String, index: Int): String? {
        var tokens = tokenize(command)
        if (tokens.firstOrNull().equals("aether", ignoreCase = true)) tokens = tokens.drop(1)
        if (tokens.isEmpty()) return null
        val peer = flagValue(tokens, "--peer")?.takeIf { HOST_PORT.matches(it) } ?: "127.0.0.1:1"
        val protocol = flagValue(tokens, "--protocol")?.lowercase()
            ?: listOf("masque", "wg", "gool", "mim").firstOrNull { "--$it" in tokens }
            ?: "masque"
        val shown = name.ifBlank {
            flagValue(tokens, "--psiphon-region")?.uppercase() ?: "V2GET ${index + 1}"
        }
        val query = buildString {
            append(CLI_PARAM).append('=').append(URLEncoder.encode(tokens.joinToString(CLI_SEP.toString()), "UTF-8"))
            append("&protocol=").append(protocol)
            if ("--h2" in tokens) append("&transport=h2")
        }
        return SCHEME + peer + "?" + query + "#" + URLEncoder.encode(shown, "UTF-8").replace("+", "%20")
    }

    /**
     * Every command line of [text] (the content of `config-a.js`) as a link, in file order. A line is
     * `aether --flag value ...`, bare or inside a JS string; a trailing `\` joins the next line; text after
     * ` #` or ` //` on the same line is the name shown in the app; lines that start with a double slash, a hash, a slash-star or a star
     * are comments.
     */
    internal fun linksFromCommands(text: String): List<String> {
        val links = mutableListOf<String>()
        text.replace(Regex("""\\\r?\n"""), " ").lineSequence().forEach { line ->
            val t = line.trim()
            if (t.startsWith("//") || t.startsWith("#") || t.startsWith("/*") || t.startsWith("*")) return@forEach
            val body = COMMAND.find(line)?.value ?: return@forEach
            val cut = Regex("""\s(#|//)""").find(body)
            val command = (if (cut != null) body.substring(0, cut.range.first) else body).trim()
            val name = if (cut != null) body.substring(cut.range.last + 1).trim() else ""
            linkFromCommand(command, name, links.size)?.let { links += it }
        }
        return links
    }

    /** The command-line flags a link stands for. Only flags known to exist are produced; unknown parameters are ignored. */
    internal fun buildArgs(link: String, configPath: String): List<String> {
        cliArgsOf(link)?.let { cli -> return if ("--config" in cli) cli else cli + listOf("--config", configPath) }
        val uri = URI(link)
        val q = queryOf(link)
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

    @Volatile private var runningLink: String? = null

    /** True from the start of the core until it is ready (or has failed): the connection page stays up meanwhile. */
    @Volatile var starting: Boolean = false
        private set

    /** True when this start has no saved identity yet, so the core first fetches its WARP keys (only the first time). */
    @Volatile var firstRun: Boolean = false
        private set

    /** How far the start has come, 0 to 100, from the core's own log lines. */
    @Volatile var percent: Int = 0
        private set

    /** What the start looks like from another process (the service runs in :daemon, the screens in the main process). */
    class Snapshot(val starting: Boolean, val firstRun: Boolean, val percent: Int)

    @Volatile private var progressFile: File? = null

    /** Writes the state where every process of the app can read it; also the sign of life while the core starts. */
    private fun publish() {
        try {
            progressFile?.writeText("${if (starting) 1 else 0},${if (firstRun) 1 else 0},$percent,${System.currentTimeMillis()}")
        } catch (_: Exception) {
        }
    }

    /** The state of the core's start as the process that runs it last wrote it; a silent writer counts as not starting. */
    fun snapshot(context: Context): Snapshot = try {
        val p = File(context.filesDir, "aether.progress").readText().split(',')
        val fresh = System.currentTimeMillis() - p[3].toLong() < 6_000L
        Snapshot(p[0] == "1" && fresh, p[1] == "1", p[2].toInt())
    } catch (_: Exception) {
        Snapshot(false, false, 0)
    }

    @Volatile private var needPsiphon = false
    @Volatile private var readyMarker = false

    /** Moves [percent] forward by what a log line of the core says. */
    private fun track(line: String) {
        val p = when {
            "psiphon is ready" in line -> { readyMarker = true; 100 }
            "socks5 server listening" in line -> { if (!needPsiphon) readyMarker = true; 80 }
            "tunnel validated" in line -> 72
            "connect-ip status" in line -> 58
            "tls established" in line -> 45
            "connecting tcp" in line -> 32
            "identity ready" in line -> 22
            else -> 0
        }
        if (p > percent) { percent = p; publish() }
    }

    /** The last lines the core printed: they say why it stopped, and go into the error text. */
    private val tail = java.util.concurrent.ConcurrentLinkedDeque<String>()

    /** Starts the core for [link] unless it is already running for that very link (the preflight starts it first). */
    @Synchronized
    @Throws(Exception::class)
    fun ensure(context: Context, link: String) {
        val p = process
        if (p != null && runningLink == link && !exited(p)) {
            try {
                Socket().use { it.connect(InetSocketAddress(HOST, socksPort(link)), 500) }
                return
            } catch (_: Exception) {
            }
        }
        start(context, link)
    }

    @Synchronized
    @Throws(Exception::class)
    fun start(context: Context, link: String) {
        try {
            startOnce(context, link, false)
        } catch (e: IllegalStateException) {
            // Exit right after start-up with custom TLS-fingerprint flags: run once more without them.
            if (cliArgsOf(link) == null || e.message?.startsWith("Aether core stopped") != true) throw e
            LogUtil.w(AppConfig.TAG, "AetherCore: retry without TLS fingerprint flags")
            startOnce(context, link, true)
        }
    }

    private val TLS_VALUE_FLAGS = setOf(
        "--tls-ciphers", "--tls13-ciphers", "--tls-groups", "--tls-key-shares", "--tls-sigalgs", "--tls-cert-compression"
    )
    private val TLS_BOOL_FLAGS = setOf(
        "--disable-grease", "--enable-ech-grease", "--disable-session-ticket", "--disable-extension-permutation"
    )

    internal fun stripTls(args: List<String>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a in TLS_VALUE_FLAGS -> i += 2
                a in TLS_BOOL_FLAGS -> i += 1
                else -> { out += a; i += 1 }
            }
        }
        return out
    }

    /** True when the last start failed because libaether.so / libpsiphon.so is not in the app. */
    @Volatile
    var lastErrorIsMissingBinary = false
        private set

    private fun startOnce(context: Context, link: String, plain: Boolean) {
        stop()
        lastErrorIsMissingBinary = false
        tail.clear()
        runningLink = link
        readyMarker = false
        percent = 3
        progressFile = File(context.filesDir, "aether.progress")
        firstRun = context.filesDir.listFiles { f -> f.name.startsWith("aether") && f.name.endsWith(".toml") }.isNullOrEmpty()
        val bin = File(context.applicationInfo.nativeLibraryDir, BIN)
        if (!bin.exists()) { lastErrorIsMissingBinary = true; throw IllegalStateException("Aether core is not in the app ($BIN)") }
        val built = buildArgs(link, File(context.filesDir, "aether.toml").absolutePath)
        val cmd = listOf(bin.absolutePath) + if (plain) stripTls(built) else built
        LogUtil.i(AppConfig.TAG, "AetherCore: ${cmd.drop(1)}")
        val builder = ProcessBuilder(cmd).redirectErrorStream(true).directory(context.filesDir)
        builder.environment()["HOME"] = context.filesDir.absolutePath
        // Psiphon's console client ships as libpsiphon.so next to libaether.so; the core finds it through this variable.
        val psiphon = File(context.applicationInfo.nativeLibraryDir, "libpsiphon.so")
        if (psiphon.exists()) builder.environment()["AETHER_PSIPHON_BIN"] = psiphon.absolutePath
        else if ("--psiphon" in cmd) { lastErrorIsMissingBinary = true; throw IllegalStateException("Psiphon core is not in the app (libpsiphon.so)") }
        needPsiphon = "--psiphon" in cmd
        starting = true
        publish()
        val p = try { builder.start() } catch (e: Exception) { starting = false; publish(); throw e }
        p.outputStream.close() // no terminal: a prompt reads the end of input and takes its default
        process = p
        thread(isDaemon = true, name = "aether-log") {
            try {
                p.inputStream.bufferedReader().forEachLine {
                    LogUtil.d(AppConfig.TAG, "aether: $it")
                    track(it)
                    tail.addLast(it.take(300))
                    while (tail.size > 20) tail.pollFirst()
                }
            } catch (_: Exception) {
            }
        }
        val isCli = cliArgsOf(link) != null
        try {
            waitReady(p, socksPort(link), if (isCli) CLI_READY_WAIT_MS else READY_WAIT_MS)
            percent = 100
        } finally {
            starting = false
            publish()
        }
    }

    private fun exited(p: Process): Boolean = try {
        p.exitValue(); true
    } catch (e: IllegalThreadStateException) {
        false
    }

    /**
     * Waits until the core can carry traffic. The core opens its SOCKS port only after its tunnel is checked, and with
     * Psiphon the tunnel is complete only when the core says Psiphon is ready (Psiphon can take a minute): the
     * connection is not shown as made before that. A core that never says so but has its port open is let through at
     * the end of the wait; a port that never opens is an error with the core's last lines in it.
     */
    private fun waitReady(p: Process, port: Int, waitMs: Long) {
        val end = System.currentTimeMillis() + waitMs
        var portOpen = false
        var lastCreep = System.currentTimeMillis()
        while (System.currentTimeMillis() < end) {
            if (exited(p)) {
                Thread.sleep(300) // the reader thread takes the last lines
                val why = tail.joinToString(" | ").takeLast(900)
                throw IllegalStateException("Aether core stopped (code ${p.exitValue()})" + if (why.isNotBlank()) ": $why" else "")
            }
            try {
                Socket().use { it.connect(InetSocketAddress(HOST, port), 300) }
                portOpen = true
                if (!needPsiphon || readyMarker) return
            } catch (_: Exception) {
            }
            // The core says little between its steps (the keys, Psiphon): the bar creeps on, but stops short of the next step.
            val now = System.currentTimeMillis()
            val ceiling = when {
                percent < 22 -> 21; percent < 32 -> 31; percent < 45 -> 44; percent < 58 -> 57
                percent < 72 -> 71; percent < 80 -> 79; percent < 100 -> 96; else -> 100
            }
            if (now - lastCreep >= 1_200L) { if (percent < ceiling) percent += 1; lastCreep = now; publish() }
            Thread.sleep(250)
        }
        val why = tail.joinToString(" | ").takeLast(900)
        if (portOpen) {
            LogUtil.w(AppConfig.TAG, "AetherCore: port $port is open but the core did not say it was ready; going on: $why")
            return
        }
        LogUtil.w(AppConfig.TAG, "AetherCore: port $port not open after ${waitMs / 1000}s: $why")
        throw IllegalStateException("Aether port $port did not open in ${waitMs / 1000}s" + if (why.isNotBlank()) ": $why" else " (no output)")
    }

    @Synchronized
    fun stop() {
        process?.let {
            try {
                it.destroy()
                // The next start binds the same ports: wait (up to 3 s) until this one is gone.
                var waited = 0
                while (!exited(it) && waited < 3_000) { Thread.sleep(100); waited += 100 }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "AetherCore: stop failed", e)
            }
        }
        process = null
        runningLink = null
        starting = false
        publish()
    }
}
