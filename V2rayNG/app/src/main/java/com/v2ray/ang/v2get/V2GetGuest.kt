package com.v2ray.ang.v2get

import com.v2ray.ang.handler.MmkvManager
import java.time.LocalDate

/**
 * Guest mode: the app is used without an account, with a limit of [DAILY_LIMIT_BYTES] a day counted on the phone.
 * A real sign-in ends it (see [V2GetSession.save]) and the account's own quota and expiry apply from then on.
 */
object V2GetGuest {
    /** The limit used until the panel says otherwise; the admin sets the real one in the Worker (guest_quota_gb). */
    const val DAILY_LIMIT_BYTES = 1024L * 1024 * 1024
    private const val KEY_QUOTA = "V2GET_GUEST_QUOTA"
    private const val KEY_REGISTERED = "V2GET_GUEST_REGISTERED"
    private const val KEY_SYNCED = "V2GET_GUEST_SYNCED"
    private const val SYNC_EVERY_MS = 5 * 60 * 1000L
    @Volatile private var askedThisRun = false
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

    /** The daily limit the panel last told, in bytes (0 = no limit); [DAILY_LIMIT_BYTES] before the first answer. */
    fun limitBytes(): Long = MmkvManager.decodeSettingsLong(KEY_QUOTA, DAILY_LIMIT_BYTES).let { if (it < 0L) DAILY_LIMIT_BYTES else it }

    fun setLimitBytes(bytes: Long) {
        if (bytes >= 0L) MmkvManager.encodeSettings(KEY_QUOTA, bytes)
    }

    /** True once the panel has taken this phone's IP and model; it is told only once for the life of the install. */
    fun registered(): Boolean = MmkvManager.decodeSettingsBool(KEY_REGISTERED, false)

    fun markRegistered() = MmkvManager.encodeSettings(KEY_REGISTERED, true)

    /** The phone's make and model as plain ASCII, for the panel's list of guests and accounts. */
    fun model(): String =
        "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".replace(Regex("[^\\x20-\\x7E]"), "").trim().take(60)

    /** False while the last answer of the panel is younger than five minutes (and the phone is registered): no request is made. */
    @Synchronized
    fun syncDue(): Boolean {
        // The first look after the app starts is never skipped, so a release made meanwhile locks an old app at once.
        if (!registered() || !askedThisRun) return true
        return System.currentTimeMillis() - MmkvManager.decodeSettingsLong(KEY_SYNCED, 0L) >= SYNC_EVERY_MS
    }

    fun markSynced() { askedThisRun = true; MmkvManager.encodeSettings(KEY_SYNCED, System.currentTimeMillis()) }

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

    /** The guest as a session, so the screens and the quota check treat it like an account with the quota the panel set. */
    fun session(): V2GetSession =
        V2GetSession(token = "", username = "guest", quotaBytes = limitBytes(), usedBytes = usedToday(), expiresAt = "")
}
