package com.v2ray.ang.fmt

import com.v2ray.ang.core.AetherCore
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.Utils
import java.net.URI

/**
 * An `aether://` link as a profile. The profile is a SOCKS server on the local port of the Aether core; the
 * link itself is kept in [ProfileItem.aetherLink], and the core is started from it before the connection.
 */
object AetherFmt : FmtBase() {
    fun parse(str: String): ProfileItem? {
        val uri = URI(Utils.fixIllegalUrl(str))
        if (uri.host.isNullOrEmpty() || uri.port <= 0) return null
        val config = ProfileItem.create(EConfigType.SOCKS)
        config.remarks = Utils.decodeURIComponent(uri.fragment.orEmpty()).ifEmpty { "Aether" }
        config.server = AetherCore.HOST
        config.serverPort = AetherCore.socksPort(str).toString()
        config.aetherLink = str
        return config
    }
}
