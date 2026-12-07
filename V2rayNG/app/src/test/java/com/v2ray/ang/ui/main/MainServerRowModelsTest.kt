package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MainServerRowModelsTest {

    @Test
    fun aRowNamesTheTypeThenTheNetworkAndTheSecurity() {
        val profile = ProfileItem.create(EConfigType.VLESS).apply { network = "ws"; security = "tls" }
        assertEquals("VLESS / ws / tls", serverProtocolDescription(profile))
    }

    @Test
    fun aPlainTcpProfileWithoutSecurityNamesOnlyItsType() {
        val profile = ProfileItem.create(EConfigType.SHADOWSOCKS).apply { network = "tcp" }
        assertEquals("SHADOWSOCKS", serverProtocolDescription(profile))
    }

    @Test
    fun anInsecureTlsProfileSaysSo() {
        val profile = ProfileItem.create(EConfigType.TROJAN).apply { security = "tls"; insecure = true }
        assertEquals("TROJAN / tls insecure", serverProtocolDescription(profile))
    }
}
