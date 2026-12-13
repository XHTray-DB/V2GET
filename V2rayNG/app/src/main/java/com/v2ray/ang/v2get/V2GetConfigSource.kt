package com.v2ray.ang.v2get

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.fmt.AetherFmt
import com.v2ray.ang.fmt.Hysteria2Fmt
import com.v2ray.ang.fmt.ShadowsocksFmt
import com.v2ray.ang.fmt.SocksFmt
import com.v2ray.ang.fmt.TrojanFmt
import com.v2ray.ang.fmt.VlessFmt
import com.v2ray.ang.fmt.VmessFmt
import com.v2ray.ang.fmt.WireguardFmt
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * One server of the account: the profile it is stored under and what the screens show of it. [countryCode] is
 * the exit country the app measured through the tunnel (blank until the server has been connected once).
 */
data class V2GetServer(
    val guid: String,
    val name: String,
    val protocol: String,
    val countryCode: String = "",
    /** The kind of the profile (`VLESS`, `VMESS`...), what the server list filters by. */
    val family: String = "",
)

/**
 * Where the servers come from: the public `conf.json` of the Pattconf repository, read raw. Every link of the
 * file that the app can use (`vless://`, `vmess://`, `ss://`, `trojan://`, `hysteria2://` and the like) is one
 * server. The panel (worker) hands out no core settings; the file is the only source.
 */
object V2GetConfigSource {

    const val CONFIG_URL = "https://raw.githubusercontent.com/XHTray-DB/Pattconf/main/conf.json"

    /** The second file, rebuilt by the repository's action from the subscriptions, with only the servers that answered a TCP test. */
    const val CONFIG2_URL = "https://raw.githubusercontent.com/XHTray-DB/Pattconf/main/conf2.json"

    /** Every profile of V2GET starts with this. */
    const val GUID_PREFIX = "v2get-"

    /** The links of the last good download of `conf.json`. */
    private const val KEY_CACHE_LIST = "V2GET_URI_LIST_CACHE"
    private const val KEY_CACHE_LIST2 = "V2GET_CONFIG2_URI_LIST_CACHE"
    private const val KEY_SERVERS = "V2GET_SERVERS"
    private const val KEY_SELECTED = "V2GET_SELECTED_GUID"

    private const val KEY_COUNTRIES = "V2GET_COUNTRIES"

    /** The schemes of the links a server can be made of, and what reads each of them. */
    private val PARSERS: Map<String, (String) -> ProfileItem?> = linkedMapOf(
        EConfigType.VLESS.protocolScheme to VlessFmt::parse,
        EConfigType.VMESS.protocolScheme to VmessFmt::parse,
        EConfigType.SHADOWSOCKS.protocolScheme to ShadowsocksFmt::parse,
        EConfigType.TROJAN.protocolScheme to TrojanFmt::parse,
        EConfigType.HYSTERIA2.protocolScheme to Hysteria2Fmt::parse,
        AppConfig.HY2 to Hysteria2Fmt::parse,
        EConfigType.WIREGUARD.protocolScheme to WireguardFmt::parse,
        EConfigType.SOCKS.protocolScheme to SocksFmt::parse,
        AppConfig.SOCKS5 to SocksFmt::parse,
        AetherCore.SCHEME to AetherFmt::parse,
    )

    /**
     * A link starts at its scheme, and a scheme is not found inside a longer word: `ss://` must not be read out
     * of `vless://`.
     */
    private val LINK_URI = Regex(
        "(?<![A-Za-z0-9+.-])(?:" + PARSERS.keys.joinToString("|") { Regex.escape(it.removeSuffix("://")) } + """)://[^\s"'<>,]+""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Every link of a kind the app can use in [text], in file order, each once. The file may be plain lines or
     * JSON; a JSON writer's escapes of `&` and `/` are undone first.
     */
    internal fun extractLinks(text: String): List<String> =
        LINK_URI.findAll(text.replace("\\u0026", "&").replace("&amp;", "&").replace("\\/", "/")).map { it.value }.distinct().toList()

    /** The profile a link stands for, or null when it is none the app can read. */
    internal fun parseLink(uri: String): ProfileItem? =
        PARSERS.entries.firstOrNull { uri.startsWith(it.key, ignoreCase = true) }?.value?.invoke(uri)

    /** The profile id of a link: the same link is always the same profile, so a chosen server stays chosen when the file is reordered. */
    internal fun guidOf(uri: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))
        return GUID_PREFIX + digest.take(6).joinToString("") { "%02x".format(it) }
    }

    /**
     * What the screens show of a link: its name and a protocol line made of the profile's own fields, such as
     * `VLESS / WS / TLS`.
     */
    internal fun describe(uri: String, index: Int, profile: ProfileItem?): V2GetServer {
        if (profile == null) return describe(uri, index)
        if (profile.aetherLink != null) return describe(uri, index).copy(family = "AETHER")
        val line = listOf(profile.configType.name, profile.network, profile.security)
            .filter { !it.isNullOrBlank() && !it.equals("none", ignoreCase = true) && !it.equals("tcp", ignoreCase = true) }
            .joinToString(" / ") { it!!.uppercase() }
        val name = profile.remarks.trim().ifEmpty { "V2GET ${index + 1}" }
        return V2GetServer(guidOf(uri), name, line, family = profile.configType.name)
    }

    /** What the screens show of the link at [index]: its name (the fragment) and its protocol line. */
    internal fun describe(uri: String, index: Int): V2GetServer {
        val fragment = uri.substringAfter('#', "")
        val name = runCatching { URLDecoder.decode(fragment.replace("+", "%2B"), "UTF-8") }.getOrDefault(fragment).trim()
        val params = uri.substringBefore('#').substringAfter('?', "").split('&').mapNotNull {
            val key = it.substringBefore('=')
            if (key.isEmpty() || !it.contains('=')) null else key.lowercase() to it.substringAfter('=')
        }.toMap()
        val protocol = listOf(params["protocol"], params["transport"])
            .filter { !it.isNullOrBlank() }
            .joinToString(" / ") { it!!.uppercase() }
        return V2GetServer(guidOf(uri), name.ifEmpty { "V2GET ${index + 1}" }, protocol)
    }

    fun isV2GetGuid(guid: String?): Boolean = guid != null && guid.startsWith(GUID_PREFIX)

    // Written by hand, not by reflection, so a release that renames fields in the minified app still reads the list.
    private fun encodeServers(servers: Collection<V2GetServer>): String = JsonArray().apply {
        servers.forEach {
            add(JsonObject().apply {
                addProperty("guid", it.guid)
                addProperty("name", it.name)
                addProperty("protocol", it.protocol)
                addProperty("family", it.family)
            })
        }
    }.toString()

    /** The exit countries measured so far, by server id. */
    private fun loadCountries(): Map<String, String> {
        val json = MmkvManager.decodeSettingsString(KEY_COUNTRIES).orEmpty()
        if (json.isEmpty()) return emptyMap()
        return try {
            JsonParser.parseString(json).asJsonObject.entrySet()
                .mapNotNull { (guid, code) -> V2GetCountry.normalize(code.asString)?.let { guid to it } }
                .toMap()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "V2GetConfigSource: stored countries not readable", e)
            emptyMap()
        }
    }

    private fun saveCountries(countries: Map<String, String>) {
        val json = JsonObject().apply { countries.forEach { (guid, code) -> addProperty(guid, code) } }
        MmkvManager.encodeSettings(KEY_COUNTRIES, json.toString())
    }

    /** The exit country measured for the server [guid], as a code; null until it was measured. Read in any process. */
    fun countryOf(guid: String?): String? = guid?.let { loadCountries()[it] }

    /** Keeps the exit country measured for the server [guid]; the screens show it from then on. */
    fun saveCountry(guid: String, code: String) {
        val normalized = V2GetCountry.normalize(code) ?: return
        if (loadServers().none { it.guid == guid }) return
        saveCountries(loadCountries() + (guid to normalized))
    }

    /**
     * The country the running tunnel exits in, asked of an address service through the tunnel itself, so it is the
     * country a site sees and not where a configuration says its server is. Blocking; call it off the main thread.
     */
    fun detectExitCountry(): String? = try {
        V2GetCountry.normalize(SpeedtestManager.getRemoteIPInfo()?.country)
    } catch (e: Exception) {
        LogUtil.e(AppConfig.TAG, "V2GetConfigSource: exit country lookup failed", e)
        null
    }

    /** The servers shown and used: Xray only; the Aether links are hops, never servers. */
    fun loadServers(): List<V2GetServer> = loadAllServers().filter { it.family != "AETHER" }

    private fun loadAllServers(): List<V2GetServer> {
        val json = MmkvManager.decodeSettingsString(KEY_SERVERS).orEmpty()
        if (json.isEmpty()) return emptyList()
        val countries = loadCountries()
        return try {
            JsonParser.parseString(json).asJsonArray.mapNotNull { element ->
                val o = element.asJsonObject
                val guid = o.get("guid")?.asString.orEmpty()
                if (guid.isEmpty()) null else V2GetServer(
                    guid,
                    o.get("name")?.asString.orEmpty(),
                    o.get("protocol")?.asString.orEmpty(),
                    countries[guid].orEmpty(),
                    o.get("family")?.asString.orEmpty(),
                )
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "V2GetConfigSource: stored server list not readable", e)
            emptyList()
        }
    }

    /** The server the next connection uses: the chosen one while it still exists, else the first. */
    fun selectedGuid(): String? {
        val servers = loadServers()
        val chosen = MmkvManager.decodeSettingsString(KEY_SELECTED)
        return servers.firstOrNull { it.guid == chosen }?.guid ?: servers.firstOrNull()?.guid
    }

    /** Makes [guid] the server of the next connection. False when no such server is stored. */
    fun selectServer(guid: String): Boolean {
        if (loadServers().none { it.guid == guid }) return false
        MmkvManager.encodeSettings(KEY_SELECTED, guid)
        MmkvManager.setSelectServer(guid)
        return true
    }

    /** The same file through GitHub's API, which answers with the file as it is now and not from the raw host's cache. */
    private const val API_URL = "https://api.github.com/repos/XHTray-DB/Pattconf/contents/conf.json?ref=main"
    private const val API_URL2 = "https://api.github.com/repos/XHTray-DB/Pattconf/contents/conf2.json?ref=main"

    /**
     * Accounts (signed in) are the paid ones: their servers come from the subscription links listed in `conf-s.js`,
     * each link downloaded and read. Guests keep `conf.json` and `conf2.json`.
     */
    const val PAID_URL = "https://raw.githubusercontent.com/XHTray-DB/Pattconf/main/conf-s.js"
    private const val PAID_API_URL = "https://api.github.com/repos/XHTray-DB/Pattconf/contents/conf-s.js?ref=main"
    private const val KEY_CACHE_PAID = "V2GET_PAID_URI_LIST_CACHE"
    private const val KEY_SOURCE = "V2GET_SOURCE"
    private val SUB_URL = Regex("""https?://[^\s"'<>,\])]+""")

    private fun isPaid(): Boolean = V2GetSession.load() != null
    private fun currentSource(): String = if (isPaid()) "paid" else "free"

    /**
     * Downloads the file. The raw host keeps an answer for minutes, and a filtered network may refuse it, so the
     * sources are tried one after the other and the first answer that holds a usable link wins: the raw file with a
     * query that never repeats (the cache cannot answer it), the same through the running tunnel's local proxy when
     * one is up, then the GitHub API. Blocking.
     */
    private fun download(
        configUrl: String = CONFIG_URL,
        apiUrl: String = API_URL,
        timeoutMs: Int = 12_000,
        accept: (String) -> Boolean = { extractLinks(it).isNotEmpty() || isEmptied(it) },
    ): String {
        val stamp = System.currentTimeMillis()
        val headers = """{"Cache-Control":"no-cache, no-store","Pragma":"no-cache"}"""
        val port = SettingsManager.getHttpPort()
        val username = SettingsManager.getSocksUsername()
        val password = SettingsManager.getSocksPassword()
        val sources = listOf(
            UrlContentRequest("$configUrl?t=$stamp", timeout = timeoutMs, requestHeaders = headers),
            UrlContentRequest("$configUrl?t=$stamp", timeout = timeoutMs, httpPort = port, proxyUsername = username, proxyPassword = password, requestHeaders = headers),
            UrlContentRequest(apiUrl, timeout = timeoutMs, requestHeaders = """{"Accept":"application/vnd.github.raw+json","Cache-Control":"no-cache"}"""),
            UrlContentRequest(apiUrl, timeout = timeoutMs, httpPort = port, proxyUsername = username, proxyPassword = password, requestHeaders = """{"Accept":"application/vnd.github.raw+json","Cache-Control":"no-cache"}"""),
        )
        // Every source's own failure is kept, so the message tells what each one did, not only the last.
        val failures = mutableListOf<String>()
        // The sources through the tunnel are tried only when a tunnel is up: with none, each would wait out its timeout for nothing.
        val tunnelUp = port > 0 && try {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 200) }
            true
        } catch (_: Exception) {
            false
        }
        sources.forEachIndexed { index, request ->
            if ((index == 1 || index == 3) && !tunnelUp) return@forEachIndexed
            val way = when (index) {
                0 -> "raw"
                1 -> "raw via tunnel"
                2 -> "api"
                else -> "api via tunnel"
            }
            try {
                val text = HttpUtil.getUrlContentWithUserAgent(request)
                if (accept(text)) return text
                failures += "$way: no usable link"
            } catch (e: Exception) {
                failures += "$way: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(80)}"
                LogUtil.w(AppConfig.TAG, "V2GetConfigSource: source ${index + 1} failed: ${failures.last()}")
            }
        }
        throw IllegalStateException(failures.joinToString(" | ").ifEmpty { "no source answered" })
    }

    /**
     * True for a file someone emptied on purpose, such as a lone "." or "[]": short, and nothing in it but punctuation.
     * That is an answer (no servers), where a page of any other kind (an error page, a login page) is a failure, so
     * the servers of the last good download are not kept for it.
     */
    internal fun isEmptied(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.isNotEmpty() && trimmed.length <= 16 && trimmed.none { it.isLetterOrDigit() }
    }

    /** Takes every server of the account off the phone, and with them what was kept of the files. */
    private fun removeAllServers() {
        loadServers().map { it.guid }.forEach { MmkvManager.tryRemoveServer(it) }
        MmkvManager.encodeSettings(KEY_SERVERS, encodeServers(emptyList()))
        MmkvManager.encodeSettings(KEY_CACHE_LIST, "")
        MmkvManager.encodeSettings(KEY_SELECTED, "")
        saveCountries(emptyMap())
    }

    /** The Aether servers: the `aether://` links of `config-a.js`, read like the other files. Never a requirement; the last good download serves when it cannot be had. */
    const val AETHER_URL = "https://raw.githubusercontent.com/XHTray-DB/Pattconf/main/config-a.js"
    private const val AETHER_API_URL = "https://api.github.com/repos/XHTray-DB/Pattconf/contents/config-a.js?ref=main"
    private const val KEY_CACHE_AETHER = "V2GET_AETHER_URI_LIST_CACHE"
    private const val KEY_AETHER_LOADED_AT = "V2GET_AETHER_LOADED_AT"
    private const val AETHER_MAX_AGE_MS = 6L * 60 * 60 * 1000

    /** True when `config-a.js` was never read, or not for six hours: the stored servers alone do not trigger a download, so without this the Aether servers would never reach a phone that already has servers. */
    private fun aetherStale(): Boolean {
        val at = MmkvManager.decodeSettingsString(KEY_AETHER_LOADED_AT)?.toLongOrNull() ?: 0L
        return System.currentTimeMillis() - at > AETHER_MAX_AGE_MS
    }

    private fun aetherLinks(text: String): List<String> =
        (extractLinks(text).filter { it.startsWith(AetherCore.SCHEME, ignoreCase = true) } + AetherCore.linksFromCommands(text)).distinct()

    /** The Aether links of `config-a.js` (cached; downloaded when stale). They are chain hops, not servers. */
    fun aetherLinks(): List<String> = aetherUris()

    private fun aetherUris(): List<String> {
        // Links kept from an earlier download are used at once when the network does not answer within a few seconds,
        // so a blocked network no longer holds a connection at the first percent for the length of every timeout.
        val kept = aetherLinks(MmkvManager.decodeSettingsString(KEY_CACHE_AETHER).orEmpty())
        return try {
            aetherLinks(download(AETHER_URL, AETHER_API_URL, if (kept.isNotEmpty()) 4_000 else 12_000) { aetherLinks(it).isNotEmpty() || isEmptied(it) }).also {
                MmkvManager.encodeSettings(KEY_CACHE_AETHER, it.joinToString("\n"))
                MmkvManager.encodeSettings(KEY_AETHER_LOADED_AT, System.currentTimeMillis().toString())
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "V2GetConfigSource: config-a.js not downloaded: ${e.message.orEmpty()}")
            aetherLinks(MmkvManager.decodeSettingsString(KEY_CACHE_AETHER).orEmpty())
        }
    }

    private fun cachedUris(): List<String> {
        return extractLinks(MmkvManager.decodeSettingsString(KEY_CACHE_LIST).orEmpty())
    }

    /** The text of a subscription: base64 is decoded, plain text is kept. */
    private fun subscriptionText(raw: String): String {
        val text = raw.trim()
        if (extractLinks(text).isNotEmpty()) return text
        return try {
            String(java.util.Base64.getMimeDecoder().decode(text.replace('-', '+').replace('_', '/')), Charsets.UTF_8)
        } catch (e: Exception) {
            text
        }
    }

    /** One subscription link: its text, straight and then through the running tunnel's proxy; null when neither answers. */
    private fun fetchSubscription(url: String): String? {
        val port = SettingsManager.getHttpPort()
        val username = SettingsManager.getSocksUsername()
        val password = SettingsManager.getSocksPassword()
        val requests = listOf(
            UrlContentRequest(url, timeout = 15_000),
            UrlContentRequest(url, timeout = 15_000, httpPort = port, proxyUsername = username, proxyPassword = password),
        )
        for (request in requests) {
            try {
                val links = extractLinks(subscriptionText(HttpUtil.getUrlContentWithUserAgent(request)))
                if (links.isNotEmpty()) return links.joinToString("\n")
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "V2GetConfigSource: subscription not read: ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    /**
     * The servers of a paid account: `conf-s.js` is read for subscription links (any text holding http(s) links works:
     * a list, a script, one link a line), each one downloaded, and every server link inside them kept once. When
     * nothing can be had the links of the last good download serve; the free servers are never a stand-in.
     */
    private fun paidUris(): Pair<List<String>, String?> {
        return try {
            val subs = SUB_URL.findAll(download(PAID_URL, PAID_API_URL) { SUB_URL.containsMatchIn(it) }).map { it.value }.distinct().toList()
            val links = subs.mapNotNull { fetchSubscription(it) }.flatMap { it.split("\n") }.distinct()
            if (links.isEmpty()) throw IllegalStateException("no server in the subscriptions")
            MmkvManager.encodeSettings(KEY_CACHE_PAID, links.joinToString("\n"))
            links to null
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "V2GetConfigSource: paid list not downloaded: ${e.message.orEmpty()}")
            val cached = extractLinks(MmkvManager.decodeSettingsString(KEY_CACHE_PAID).orEmpty())
            cached to if (cached.isEmpty()) "${e.javaClass.simpleName}: ${e.message.orEmpty()}" else null
        }
    }

    /**
     * The links of `conf2.json`, the file the repository's action builds. It is a help and never a requirement: when
     * it cannot be downloaded the links of its last good download are used, and when there are none, there are none.
     */
    private fun secondaryUris(): List<String> {
        return try {
            extractLinks(download(CONFIG2_URL, API_URL2)).also {
                MmkvManager.encodeSettings(KEY_CACHE_LIST2, it.joinToString("\n"))
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "V2GetConfigSource: conf2.json not downloaded: ${e.message.orEmpty()}")
            extractLinks(MmkvManager.decodeSettingsString(KEY_CACHE_LIST2).orEmpty())
        }
    }

    /**
     * Reads the files (`conf.json`, then `conf2.json`; when `conf.json` is missing, `conf2.json` alone), builds one profile per link and keeps the chosen server selected (the first one
     * when none is chosen yet or it left the file). A link that does not parse is skipped; the call fails only
     * when none does. When the download fails, the links of the last good download are used. Blocking; call it
     * off the main thread.
     *
     * @return null on success, otherwise the exact reason, in text fit to show.
     */
    fun refreshProfile(): String? {
        if (isPaid()) return refreshPaid()
        // The servers are the Xray links of conf2.json, each dialing through an Aether hop (Aether > Xray > internet);
        // without that file the Aether links of config-a.js are the servers themselves.
        val downloadError: String? = null
        val primaryUris: List<String> = emptyList()
        val uris = secondaryUris()
        if (uris.isEmpty()) return "تنظیمات اتصال در دسترس نیست. اینترنت را بررسی کنید و دوباره امتحان کنید."

        val built = LinkedHashMap<String, Pair<V2GetServer, ProfileItem>>()
        var parseError: String? = null
        uris.forEachIndexed { index, uri ->
            try {
                val profile = parseLink(uri)
                if (profile == null) {
                    parseError = parseError ?: "یکی از کانفیگ‌های فایل معتبر نیست."
                } else {
                    val server = describe(uri, index, profile)
                    built.putIfAbsent(server.guid, server to profile)
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "V2GetConfigSource: link ${index + 1} not readable", e)
                parseError = parseError ?: "کانفیگ خوانده نشد: ${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            }
        }
        if (built.isEmpty()) return parseError ?: "هیچ کانفیگ معتبری در فایل نبود."

        return try {
            val stale = loadAllServers().map { it.guid }.filter { it !in built }
            built.values.forEach { (server, profile) -> MmkvManager.encodeServerConfig(server.guid, profile) }
            stale.forEach { MmkvManager.tryRemoveServer(it) }
            MmkvManager.encodeSettings(KEY_SERVERS, encodeServers(built.values.map { it.first }))
            // A server that left the file takes its measured country with it.
            val regions = built.values.mapNotNull { (server, profile) ->
                profile.aetherLink?.let { AetherCore.regionOf(it) }?.let { server.guid to it }
            }.toMap()
            saveCountries(loadCountries().filterKeys { it in built } + regions)
            val chosen = MmkvManager.decodeSettingsString(KEY_SELECTED)
            val selected = if (chosen != null && chosen in built) chosen else built.keys.first()
            MmkvManager.encodeSettings(KEY_SELECTED, selected)
            MmkvManager.setSelectServer(selected)
            if (downloadError == null) MmkvManager.encodeSettings(KEY_CACHE_LIST, primaryUris.joinToString("\n"))
            MmkvManager.encodeSettings(KEY_SOURCE, "free")
            // A new list: what was learned about the old one is dropped, every server is measured again.
            V2GetHealth.clear()
            null
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "V2GetConfigSource: storing the profiles failed", e)
            "ذخیرهٔ کانفیگ ناموفق بود: ${e.javaClass.simpleName}: ${e.message.orEmpty()}"
        }
    }

    /** The paid account's servers: from the subscriptions of `conf-s.js`, built like the others. */
    private fun refreshPaid(): String? {
        val (paidList, error) = paidUris()
        val uris = paidList.distinct()
        aetherUris()
        if (uris.isEmpty()) return "دریافت سرورهای اشتراک ناموفق بود: ${error.orEmpty()}"
        val built = LinkedHashMap<String, Pair<V2GetServer, ProfileItem>>()
        uris.forEachIndexed { index, uri ->
            try {
                parseLink(uri)?.let { profile -> describe(uri, index, profile).let { built.putIfAbsent(it.guid, it to profile) } }
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "V2GetConfigSource: paid link ${index + 1} not readable")
            }
        }
        if (built.isEmpty()) return "هیچ سرور معتبری در اشتراک نبود."
        return try {
            val stale = loadServers().map { it.guid }.filter { it !in built }
            built.values.forEach { (server, profile) -> MmkvManager.encodeServerConfig(server.guid, profile) }
            stale.forEach { MmkvManager.tryRemoveServer(it) }
            MmkvManager.encodeSettings(KEY_SERVERS, encodeServers(built.values.map { it.first }))
            saveCountries(loadCountries().filterKeys { it in built })
            val chosen = MmkvManager.decodeSettingsString(KEY_SELECTED)
            val selected = if (chosen != null && chosen in built) chosen else built.keys.first()
            MmkvManager.encodeSettings(KEY_SELECTED, selected)
            MmkvManager.setSelectServer(selected)
            MmkvManager.encodeSettings(KEY_SOURCE, "paid")
            V2GetHealth.clear()
            null
        } catch (e: Exception) {
            "ذخیرهٔ سرورها ناموفق بود: ${e.javaClass.simpleName}: ${e.message.orEmpty()}"
        }
    }

    /**
     * The subscription is downloaded only when there is nothing to connect to: no stored server, or every one is bad.
     * Otherwise the stored servers are used as they are.
     */
    fun needsRefresh(): Boolean =
        V2GetHealth.noHealthyLeft(loadServers().map { it.guid }) ||
            // Signing in (or out) changes where the servers come from.
            (MmkvManager.decodeSettingsString(KEY_SOURCE).orEmpty().ifEmpty { "free" }) != currentSource() ||
            aetherStale()

    /** [refreshProfile] only when [needsRefresh]; null (success) when the stored servers are kept. */
    fun refreshIfNeeded(): String? = if (needsRefresh()) refreshProfile() else null

    /** Signing out: every profile of the account and what was kept about them goes. */
    fun clear() {
        loadServers().map { it.guid }.forEach { MmkvManager.tryRemoveServer(it) }
        MmkvManager.encodeSettings(KEY_SERVERS, "")
        MmkvManager.encodeSettings(KEY_SELECTED, "")
        MmkvManager.encodeSettings(KEY_CACHE_LIST, "")
        MmkvManager.encodeSettings(KEY_CACHE_LIST2, "")
        MmkvManager.encodeSettings(KEY_CACHE_PAID, "")
        MmkvManager.encodeSettings(KEY_CACHE_AETHER, "")
        MmkvManager.encodeSettings(KEY_AETHER_LOADED_AT, "")
        MmkvManager.encodeSettings(KEY_SOURCE, "")
        MmkvManager.encodeSettings(KEY_COUNTRIES, "")
        V2GetHealth.clear()
    }
}
