package com.v2ray.ang.v2get

import com.v2ray.ang.handler.MmkvManager
import java.time.LocalDate

/**
 * Guest mode: the app is used without an account, with a limit of [DAILY_LIMIT_BYTES] a day counted on the phone.
 * A real sign-in ends it (see [V2GetSession.save]) and the account's own quota and expiry apply from then on.
 */
object V2GetGuest {
    const val DAILY_LIMIT_BYTES = 1024L * 1024 * 1024
    private const val KEY_ENABLED = "V2GET_GUEST"
    private const val KEY_DAY = "V2GET_GUEST_DAY"
    private const val KEY_USED = "V2GET_GUEST_USED"

    private const val KEY_DEVICE = "V2GET_GUEST_DEVICE"
    private const val KEY_PING = "V2GET_GUEST_PING"

    /** A random id of this phone as a guest (32 hex characters); the panel counts guests by it. */
    @Synchronized
    fun deviceId(): String {
        val saved = MmkvManager.decodeSettingsString(KEY_DEVICE).orEmpty()
        if (saved.length == 32) return saved
        val fresh = java.util.UUID.randomUUID().toString().replace("-", "")
        MmkvManager.encodeSettings(KEY_DEVICE, fresh)
        return fresh
    }

    /** True at most once in ten minutes: the guest tells the panel it runs, and the moment is marked. */
    @Synchronized
    fun pingDue(): Boolean {
        val now = System.currentTimeMillis()
        if (now - MmkvManager.decodeSettingsLong(KEY_PING, 0L) < 10 * 60 * 1000L) return false
        MmkvManager.encodeSettings(KEY_PING, now)
        return true
    }

    /** True while guest mode is on and no account is signed in. */
    fun active(): Boolean =
        MmkvManager.decodeSettingsBool(KEY_ENABLED, false) && MmkvManager.decodeSettingsString("V2GET_USER_TOKEN").isNullOrEmpty()

    fun enter() = MmkvManager.encodeSettings(KEY_ENABLED, true)

    fun leave() = MmkvManager.encodeSettings(KEY_ENABLED, false)

    /** Today's use; the count starts again from zero on a new day. */
    @Synchronized
    fun usedToday(): Long {
        val today = LocalDate.now().toString()
        if (MmkvManager.decodeSettingsString(KEY_DAY) != today) {
            MmkvManager.encodeSettings(KEY_DAY, today)
            MmkvManager.encodeSettings(KEY_USED, 0L)
            return 0L
        }
        return MmkvManager.decodeSettingsLong(KEY_USED, 0L)
    }

    @Synchronized
    fun addUsage(bytes: Long) {
        if (bytes <= 0L) return
        val used = usedToday() + bytes
        MmkvManager.encodeSettings(KEY_USED, used)
    }

    /** The guest as a session, so the screens and the quota check treat it like an account with a 1 GB quota. */
    fun session(): V2GetSession =
        V2GetSession(token = "", username = "guest", quotaBytes = DAILY_LIMIT_BYTES, usedBytes = usedToday(), expiresAt = "")
}
