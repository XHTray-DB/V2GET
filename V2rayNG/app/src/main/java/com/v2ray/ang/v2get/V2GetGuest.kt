package com.v2ray.ang.v2get

import com.v2ray.ang.handler.MmkvManager
import java.time.LocalDate

/**
 * Guest mode: the app is used without an account. A guest has what an ad gave (the panel sets how much), counted on the phone.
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

    private const val KEY_GRANTED = "V2GET_GUEST_GRANTED"
    private const val KEY_PHASE = "V2GET_GUEST_AD_PHASE"

    /** The panel set 0: guests have no limit and never need an ad. */
    fun unlimited(): Boolean = limitBytes() == 0L

    private fun used(): Long = MmkvManager.decodeSettingsLong(KEY_USED, 0L)

    private fun granted(): Long = MmkvManager.decodeSettingsLong(KEY_GRANTED, 0L)

    /** What this guest may still use. It does not come back with the day: only an ad adds to it. */
    @Synchronized
    fun remainingBytes(): Long = if (unlimited()) Long.MAX_VALUE else (granted() - used()).coerceAtLeast(0L)

    /** True for a guest with nothing left: the next connection shows an ad first. */
    fun needsAd(): Boolean = active() && !unlimited() && remainingBytes() <= 0L

    @Synchronized
    fun addUsage(bytes: Long) {
        if (bytes <= 0L) return
        MmkvManager.encodeSettings(KEY_USED, used() + bytes)
    }

    /** The ad of a connection that has no quota left is on its way: the tunnel may stay up until it is over (at most ten minutes). */
    fun beginAdPhase() = MmkvManager.encodeSettings(KEY_PHASE, System.currentTimeMillis() + 10 * 60 * 1000L)

    fun endAdPhase() = MmkvManager.encodeSettings(KEY_PHASE, 0L)

    fun inAdPhase(): Boolean = System.currentTimeMillis() < MmkvManager.decodeSettingsLong(KEY_PHASE, 0L)

    private const val KEY_AD_ON = "V2GET_GUEST_AD_ON"
    private const val KEY_AD_SECONDS = "V2GET_GUEST_AD_SECONDS"
    private const val KEY_AD_MAX = "V2GET_GUEST_AD_MAX"
    private const val KEY_AD_DAY = "V2GET_GUEST_AD_DAY"
    private const val KEY_AD_COUNT = "V2GET_GUEST_AD_COUNT"

    /** What the panel says about the rewarded ad: whether it is on, how long to watch, how many resets a day. */
    fun setAd(enabled: Boolean, seconds: Int, maxPerDay: Int) {
        MmkvManager.encodeSettings(KEY_AD_ON, enabled)
        MmkvManager.encodeSettings(KEY_AD_SECONDS, seconds.toLong())
        MmkvManager.encodeSettings(KEY_AD_MAX, maxPerDay.toLong())
    }

    fun adSeconds(): Int = MmkvManager.decodeSettingsLong(KEY_AD_SECONDS, 15L).toInt().coerceIn(5, 60)

    /** How many more times today this guest may watch an ad to get the day's quota back; 0 when the ad is off. */
    @Synchronized
    fun adResetsLeft(): Int {
        // Until the panel has answered, the ad is on with three a day: a panel the phone cannot reach must not leave a guest with nothing.
        if (!MmkvManager.decodeSettingsBool(KEY_AD_ON, true)) return 0
        val max = MmkvManager.decodeSettingsLong(KEY_AD_MAX, 3L).toInt()
        val done = if (MmkvManager.decodeSettingsString(KEY_AD_DAY) == LocalDate.now().toString()) {
            MmkvManager.decodeSettingsLong(KEY_AD_COUNT, 0L).toInt()
        } else 0
        return (max - done).coerceAtLeast(0)
    }

    fun adAvailable(): Boolean = active() && adResetsLeft() > 0

    /** The ad was watched: the amount the panel set is added to what is left, and the day's few ads are counted. */
    @Synchronized
    fun grant(bytes: Long) {
        val today = LocalDate.now().toString()
        val done = if (MmkvManager.decodeSettingsString(KEY_AD_DAY) == today) MmkvManager.decodeSettingsLong(KEY_AD_COUNT, 0L) else 0L
        MmkvManager.encodeSettings(KEY_AD_DAY, today)
        MmkvManager.encodeSettings(KEY_AD_COUNT, done + 1)
        val left = if (unlimited()) 0L else remainingBytes()
        MmkvManager.encodeSettings(KEY_GRANTED, left + bytes.coerceAtLeast(0L))
        MmkvManager.encodeSettings(KEY_USED, 0L)
    }

    /** The guest as a session, so the screens and the quota check treat it like an account (a guest with nothing left counts as at its limit). */
    fun session(): V2GetSession {
        if (unlimited()) return V2GetSession(token = "", username = "guest", quotaBytes = 0L, usedBytes = used(), expiresAt = "")
        val quota = granted()
        return V2GetSession(
            token = "", username = "guest",
            quotaBytes = quota.coerceAtLeast(1L),
            usedBytes = if (quota <= 0L) 1L else used(),
            expiresAt = "",
        )
    }
}
