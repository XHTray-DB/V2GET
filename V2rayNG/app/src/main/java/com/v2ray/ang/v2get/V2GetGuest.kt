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

    private const val KEY_PHASE = "V2GET_GUEST_AD_PHASE"

    /** The panel set 0 as the old daily limit: kept only so that the figure the panel still sends can be read. */
    fun unlimited(): Boolean = limitBytes() == 0L

    private fun used(): Long = MmkvManager.decodeSettingsLong(KEY_USED, 0L)

    @Synchronized
    fun addUsage(bytes: Long) {
        if (bytes <= 0L) return
        MmkvManager.encodeSettings(KEY_USED, used() + bytes)
    }

    /** The ads of a connection are on their way: the tunnel may stay up until they are over (at most ten minutes). */
    fun beginAdPhase() = MmkvManager.encodeSettings(KEY_PHASE, System.currentTimeMillis() + 10 * 60 * 1000L)

    fun endAdPhase() = MmkvManager.encodeSettings(KEY_PHASE, 0L)

    fun inAdPhase(): Boolean = System.currentTimeMillis() < MmkvManager.decodeSettingsLong(KEY_PHASE, 0L)

    private const val KEY_AD_ON = "V2GET_GUEST_AD_ON"
    private const val KEY_AD_SECONDS = "V2GET_GUEST_AD_SECONDS"
    private const val KEY_ADS = "V2GET_GUEST_ADS_PER_CONNECTION"
    private const val KEY_MINUTES = "V2GET_GUEST_SESSION_MINUTES"
    private const val KEY_UNTIL = "V2GET_GUEST_SESSION_UNTIL"

    /** What the panel says about the ads: whether they are on, how long each is watched, how many a connection takes, and how long a connection may last. */
    fun setAd(enabled: Boolean, seconds: Int, ads: Int, minutes: Int) {
        MmkvManager.encodeSettings(KEY_AD_ON, enabled)
        MmkvManager.encodeSettings(KEY_AD_SECONDS, seconds.toLong())
        MmkvManager.encodeSettings(KEY_ADS, ads.toLong())
        MmkvManager.encodeSettings(KEY_MINUTES, minutes.toLong())
    }

    fun adSeconds(): Int = MmkvManager.decodeSettingsLong(KEY_AD_SECONDS, 15L).toInt().coerceIn(5, 60)

    /** How many ads one connection of a guest takes (the panel sets it; 2 until it has answered). */
    fun adsPerConnection(): Int = MmkvManager.decodeSettingsLong(KEY_ADS, 2L).toInt().coerceIn(1, 5)

    /** How long one connection of a guest may last (the panel sets it; 120 minutes until it has answered). */
    fun sessionMinutes(): Int = MmkvManager.decodeSettingsLong(KEY_MINUTES, 120L).toInt().coerceIn(5, 600)

    /** Until the panel has answered, the ads are on: a panel the phone cannot reach must not leave a guest with nothing. */
    fun adOn(): Boolean = MmkvManager.decodeSettingsBool(KEY_AD_ON, true)

    fun adAvailable(): Boolean = active() && adOn()

    /** True while the connection the guest paid for with its ads is still within its time. */
    fun sessionActive(): Boolean = System.currentTimeMillis() < MmkvManager.decodeSettingsLong(KEY_UNTIL, 0L)

    /** A guest whose time is over (or who never had any): the next connection shows the ads first. */
    fun needsAd(): Boolean = active() && adOn() && !sessionActive()

    /** The ads were watched: the connection may last as long as the panel set, counted from now. */
    fun grantSession() = MmkvManager.encodeSettings(KEY_UNTIL, System.currentTimeMillis() + sessionMinutes() * 60_000L)

    /**
     * The connection ended: its time is over, and the next connection takes the ads again. A minute is left, so that
     * the app's own restart of a tunnel (another server taking over) does not ask for the ads a second time.
     */
    fun endSession() {
        val until = MmkvManager.decodeSettingsLong(KEY_UNTIL, 0L)
        MmkvManager.encodeSettings(KEY_UNTIL, minOf(until, System.currentTimeMillis() + 60_000L))
    }

    /** With the ads off in the panel a connection is free, but still limited to the same time. */
    fun ensureFreeSession() {
        if (active() && !adOn() && !sessionActive()) grantSession()
    }

    /** The guest as a session, so the screens treat it like an account: no volume limit, only the time of the connection counts. */
    fun session(): V2GetSession =
        V2GetSession(token = "", username = "guest", quotaBytes = 0L, usedBytes = used(), expiresAt = "")
}
