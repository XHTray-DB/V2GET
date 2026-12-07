package com.v2ray.ang.ui.server

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ServerUiStateTest {

    @Test
    fun theEchOutboundIsCarriedToTheProfileAndStoredOnlyWhenSet() {
        val json = """{"tag": "ech-out", "protocol": "freedom"}"""
        val profile = ProfileItem.create(EConfigType.VLESS).apply { echOutbound = json }

        val state = ServerUiState.from(profile)
        assertEquals(json, state.echOutbound)
        assertEquals(json, state.toProfileItem(profile).echOutbound)

        state.echOutbound = "  "
        assertNull(state.toProfileItem(profile).echOutbound)
    }

    @Test
    fun theTargetStrategyDefaultsToAsIsAndIsStoredOnlyWhenChanged() {
        val profile = ProfileItem.create(EConfigType.VLESS)

        val untouched = ServerUiState.from(profile)
        // None is chosen while the profile follows its default, which the screen shows.
        assertEquals("", untouched.targetStrategy)
        assertEquals(AppConfig.TARGET_STRATEGY_AS_IS, untouched.shownTargetStrategy)
        assertNull(untouched.toProfileItem(profile).targetStrategy)

        untouched.targetStrategy = "UseIPv4v6"
        assertEquals("UseIPv4v6", untouched.shownTargetStrategy)
        assertEquals("UseIPv4v6", untouched.toProfileItem(profile).targetStrategy)

        val stored = ServerUiState.from(ProfileItem.create(EConfigType.TROJAN).apply { targetStrategy = "ForceIP" })
        assertEquals("ForceIP", stored.targetStrategy)
    }

    @Test
    fun theDefaultTargetStrategyChosenIsStoredAsNoneAndAnyOtherIsKept() {
        val wireguard = ProfileItem.create(EConfigType.WIREGUARD)
        val state = ServerUiState.from(wireguard)
        assertEquals(AppConfig.TARGET_STRATEGY_AS_IS, state.shownTargetStrategy)

        state.targetStrategy = AppConfig.TARGET_STRATEGY_AS_IS
        assertNull(state.toProfileItem(wireguard).targetStrategy)

        state.targetStrategy = AppConfig.TARGET_STRATEGY_FORCE_IPV4V6
        assertEquals(AppConfig.TARGET_STRATEGY_FORCE_IPV4V6, state.toProfileItem(wireguard).targetStrategy)
    }
}
