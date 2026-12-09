package com.v2ray.ang.v2get.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.ui.main.MainDataSource
import com.v2ray.ang.v2get.V2GetAether
import com.v2ray.ang.v2get.V2GetAuthManager
import com.v2ray.ang.v2get.V2GetConfigSource
import com.v2ray.ang.v2get.V2GetGeoFiles
import com.v2ray.ang.v2get.V2GetServer
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.v2get.V2GetSettings
import com.v2ray.ang.v2get.V2GetHealth
import com.v2ray.ang.v2get.V2GetProbe
import com.v2ray.ang.v2get.V2GetTraffic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.v2ray.ang.ui.main.MainServiceEvent
import com.v2ray.ang.v2get.V2GetQuota
import com.v2ray.ang.v2get.V2GetSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class V2GetConnection { Disconnected, Connecting, Connected }

/** A one-off message for the screen to show once, then [V2GetViewModel.noticeShown]. */
sealed class V2GetNotice {
    data object QuotaExhausted : V2GetNotice()
    data object Expired : V2GetNotice()
    data class StartFailure(val reason: String) : V2GetNotice()
    /** A failure before the core starts (account check, configuration download); shown in a dialog like a start failure. */
    data class Failure(val reason: String) : V2GetNotice()
    /** The panel refuses this app version; the update screen is shown. */
    data class UpdateRequired(val info: com.v2ray.ang.v2get.V2GetUpdateInfo) : V2GetNotice()
    /** The panel refuses the account (deleted, blocked, ended, out of quota); the blocked screen is shown. */
    data class Blocked(val reason: com.v2ray.ang.v2get.V2GetBlockReason) : V2GetNotice()
}

/** What a connection start is doing before the core starts: the servers are measured to find the best one. */
enum class V2GetPhase { None, Tcping, RealPing }

data class V2GetUiState(
    val session: V2GetSession? = null,
    /** The traffic of the running connection: what it has used and its speed. */
    val live: V2GetTraffic.Live = V2GetTraffic.Live(),
    val phase: V2GetPhase = V2GetPhase.None,
    val connection: V2GetConnection = V2GetConnection.Disconnected,
    val notice: V2GetNotice? = null,
    val servers: List<V2GetServer> = emptyList(),
    val selectedGuid: String? = null,
    /** A guest used up the day's limit while connected: the screen stops the connection. */
    val guestLimitHit: Boolean = false,
    /** The tunnel carries no traffic or is very slow: the screen switches server. [switchSeq] counts the requests. */
    val switchSeq: Int = 0,
    /** The first check of a new connection (traffic and speed through the tunnel) is running: the connect page stays. */
    val verifying: Boolean = false,
    /** Which batch of servers is being measured, shown on the connect page. */
    val detail: String = "",
    /** The app is changing server by itself: the connect page stays up meanwhile. */
    val switching: Boolean = false,
    val switchReason: String = "",
    /** A short message for the person, shown once as a toast. */
    val info: String? = null,
    /** The panel's announcement to every account that this phone has not dismissed. */
    val announcement: com.v2ray.ang.v2get.V2GetAnnouncement? = null,
)

/**
 * The state of the V2GET screens. The daemon process alone knows whether the core runs, so the connection
 * follows what it reports through [dataSource], never what a tap on the button asked for.
 */
class V2GetViewModel(private val dataSource: MainDataSource) : ViewModel() {

    private val _uiState = MutableStateFlow(
        V2GetUiState(
            session = V2GetSession.loadLive(),
            servers = V2GetConfigSource.loadServers(),
            selectedGuid = V2GetConfigSource.selectedGuid(),
            announcement = com.v2ray.ang.v2get.V2GetNotices.announcement(),
        )
    )
    val uiState: StateFlow<V2GetUiState> = _uiState.asStateFlow()

    /** The measuring of the exit country of the running connection; ended with the connection. */
    private var countryJob: Job? = null

    /** Reads the traffic figures of the running connection; ended with the connection. */
    private var liveJob: Job? = null

    /** The servers the start did not test for real, in the order to test them once connected. */
    private var alternatives: List<String> = emptyList()

    /** The real tests of the other servers, run beside the connection; ended with it. */
    private var backgroundJob: Job? = null
    private var watchJob: Job? = null

    /** How many times the app may change the server by itself since the person last pressed connect. */
    private var switchBudget = SWITCH_MAX

    /**
     * Until when a "not running" answer is taken for the daemon that is still starting, not for a stopped one. Any
     * state query (the screen asks when it comes back from the VPN permission dialog, say) is answered "not running"
     * until the core is up, which used to end a start the daemon was carrying out. Zero means no start is under way.
     */
    @Volatile
    private var startGraceUntil = 0L

    /** The server tests waiting for the test service to finish, by request id: true when it finished, false when it was cancelled. */
    private val pendingTests = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    init {
        viewModelScope.launch {
            dataSource.mainServiceEvent.collect { event ->
                val startInFlight = System.currentTimeMillis() < startGraceUntil
                _uiState.update { reduce(it, event, startInFlight) }
                when (event) {
                    MainServiceEvent.StateRunning, MainServiceEvent.StateStartSuccess,
                    MainServiceEvent.StateStopSuccess, is MainServiceEvent.StateStartFailure -> startGraceUntil = 0L
                    else -> Unit
                }
                when (event) {
                    MainServiceEvent.StateRunning, MainServiceEvent.StateStartSuccess -> {
                        // The core may have moved to another server by itself (see CoreServiceManager): the screens follow.
                        _uiState.update { it.copy(selectedGuid = V2GetConfigSource.selectedGuid()) }
                        // Only a connection that carries traffic counts: only the start-success signal says it came up.
                        if (event == MainServiceEvent.StateStartSuccess) {
                            _uiState.value.selectedGuid?.let { V2GetSettings.setLastGood(it) }
                        }
                        detectCountry()
                        startLivePolling()
                        startBackgroundTests()
                        startTunnelWatch()
                    }
                    MainServiceEvent.StateNotRunning, MainServiceEvent.StateStopSuccess, is MainServiceEvent.StateStartFailure -> {
                        if (event is MainServiceEvent.StateStartFailure) {
                            _uiState.value.selectedGuid?.let { if (V2GetSettings.lastGood() == it) V2GetSettings.setLastGood("") }
                            // The server that could not start goes to the bad ones.
                            _uiState.value.selectedGuid?.let { V2GetHealth.markBad(it) }
                        }
                        countryJob?.cancel()
                        liveJob?.cancel()
                        backgroundJob?.cancel()
                        watchJob?.cancel()
                        _uiState.update { it.copy(live = V2GetTraffic.Live(), session = V2GetSession.loadLive()) }
                    }
                    is MainServiceEvent.MeasureConfigFinish -> pendingTests.remove(event.requestId)?.complete(true)
                    is MainServiceEvent.MeasureConfigCancelled -> pendingTests.remove(event.requestId)?.complete(false)
                    else -> Unit
                }
            }
        }
        dataSource.queryServiceState()
    }

    /**
     * While the connection runs, the traffic it has used and its speed are read every second, and the account's
     * figures every few seconds: the core reports usage to the panel as it goes, and the screens show what came back.
     */
    private fun startLivePolling() {
        liveJob?.cancel()
        liveJob = viewModelScope.launch {
            while (true) {
                // The usage is the app's own count (the panel's figure plus what was counted since), so it is
                // read every second with the speed, not only when the panel answered.
                val (live, session) = withContext(Dispatchers.IO) { V2GetTraffic.live() to V2GetSession.loadLive() }
                _uiState.update { it.copy(live = live, session = session) }
                // A guest reaching the daily limit: the connection is ended.
                if (session != null && session.token.isEmpty() && V2GetQuota.blockReason(session) == V2GetQuota.Block.QUOTA_EXHAUSTED) {
                    _uiState.update { it.copy(notice = V2GetNotice.QuotaExhausted, guestLimitHit = true) }
                }
                delay(1_000L)
            }
        }
    }

    /**
     * Finds out which country the connection exits in, a few seconds after it came up (the tunnel needs a moment
     * before a request through it is answered), and keeps it for the server so the lists show its flag and name.
     */
    private fun detectCountry() {
        val guid = _uiState.value.selectedGuid ?: return
        countryJob?.cancel()
        countryJob = viewModelScope.launch {
            repeat(COUNTRY_ATTEMPTS) { attempt ->
                delay(if (attempt == 0) 2_000L else 4_000L)
                // The core's own process looks the country up too, for its notification: when it already did, this one
                // only reads the result instead of asking the address service a second time.
                if (V2GetConfigSource.countryOf(guid) != null) {
                    _uiState.update { it.copy(servers = V2GetConfigSource.loadServers()) }
                    return@launch
                }
                val code = withContext(Dispatchers.IO) { V2GetConfigSource.detectExitCountry() }
                if (code != null) {
                    withContext(Dispatchers.IO) { V2GetConfigSource.saveCountry(guid, code) }
                    _uiState.update { it.copy(servers = V2GetConfigSource.loadServers()) }
                    return@launch
                }
            }
        }
    }

    fun refresh() {
        _uiState.update {
            it.copy(
                session = V2GetSession.loadLive(),
                servers = V2GetConfigSource.loadServers(),
                selectedGuid = V2GetConfigSource.selectedGuid(),
                announcement = com.v2ray.ang.v2get.V2GetNotices.announcement(),
            )
        }
        dataSource.queryServiceState()
    }

    /** Reads what the panel's last answer left (the announcement) after the account was checked. */
    fun reloadNotices() {
        _uiState.update { it.copy(announcement = com.v2ray.ang.v2get.V2GetNotices.announcement()) }
    }

    /** Hides the announcement on this phone; a newer one shows again. */
    fun dismissAnnouncement(id: Long) {
        com.v2ray.ang.v2get.V2GetNotices.dismiss(id)
        _uiState.update { it.copy(announcement = null) }
    }

    /** The server the next connection uses. */
    fun selectServer(guid: String) {
        if (V2GetConfigSource.selectServer(guid)) _uiState.update { it.copy(selectedGuid = guid) }
    }

    /**
     * Reads the server list again when the screen opens, so a server added to the file shows without a
     * connection. Only while disconnected: the profiles of a running core are not touched. A failure keeps the
     * list as it was.
     */
    suspend fun reloadServers() {
        if (_uiState.value.connection != V2GetConnection.Disconnected) return
        withContext(Dispatchers.IO) { V2GetConfigSource.refreshIfNeeded() }
        refresh()
    }

    /**
     * Whether a connection may start; when it may not, the notice says why. A start that is allowed shows
     * as connecting until the daemon reports otherwise.
     */
    fun beginStart(): Boolean {
        val session = V2GetSession.loadLive()
        _uiState.update { it.copy(session = session) }
        val notice = when (session?.let { V2GetQuota.blockReason(it) }) {
            V2GetQuota.Block.QUOTA_EXHAUSTED -> V2GetNotice.QuotaExhausted
            V2GetQuota.Block.EXPIRED -> V2GetNotice.Expired
            else -> null
        }
        if (session == null || notice != null) {
            _uiState.update { it.copy(notice = notice) }
            return false
        }
        _uiState.update { it.copy(connection = V2GetConnection.Connecting, guestLimitHit = false, switching = false) }
        armStartGrace()
        return true
    }

    /**
     * Opens the window in which "not running" is ignored, and asks the daemon once more when it closes, so a start
     * that really did not happen (and sent no failure) still ends in the Disconnected state instead of hanging.
     */
    private fun armStartGrace() {
        val until = System.currentTimeMillis() + START_GRACE_MS
        startGraceUntil = until
        viewModelScope.launch {
            delay(START_GRACE_MS + 500L)
            if (startGraceUntil == until && _uiState.value.connection == V2GetConnection.Connecting) {
                startGraceUntil = 0L
                dataSource.queryServiceState()
            }
        }
    }

    /**
     * What a connection asks before it starts: the account figures are checked against the panel, the usage
     * reports still waiting go out, and the configuration is read again from the repository. False, with the
     * reason in a notice, when the connection must not start. A panel that cannot be reached does not block:
     * the figures stored at the last sync decide then, as [beginStart] checks.
     */
    suspend fun prepareStart(auto: Boolean = false, forceBest: Boolean = false): Boolean {
        _uiState.update { it.copy(connection = V2GetConnection.Connecting) }
        var update: com.v2ray.ang.v2get.V2GetUpdateInfo? = null
        var blocked: com.v2ray.ang.v2get.V2GetBlockReason? = null
        val failure: String? = withContext(Dispatchers.IO) {
            V2GetAuthManager.flushPending()
            when (val synced = V2GetAuthManager.syncAccount()) {
                V2GetAuthManager.SyncResult.Unauthorized -> "نشست حساب منقضی شده است؛ دوباره وارد شوید."
                is V2GetAuthManager.SyncResult.UpdateRequired -> {
                    update = synced.info
                    "update"
                }
                is V2GetAuthManager.SyncResult.Blocked -> {
                    blocked = synced.reason
                    "blocked"
                }
                // The geo files first, and the connection stops here without them: a routing rule naming a missing
                // list makes the core refuse the whole configuration, with a message that says little.
                else -> V2GetGeoFiles.ensure() ?: V2GetConfigSource.refreshIfNeeded()
            }
        }
        blocked?.let { reason ->
            _uiState.update { it.copy(connection = V2GetConnection.Disconnected, notice = V2GetNotice.Blocked(reason)) }
            return false
        }
        update?.let { info ->
            _uiState.update { it.copy(connection = V2GetConnection.Disconnected, notice = V2GetNotice.UpdateRequired(info)) }
            return false
        }
        if (failure != null) {
            _uiState.update { it.copy(connection = V2GetConnection.Disconnected, notice = V2GetNotice.Failure(failure)) }
            return false
        }
        // A connection the person did not aim at one server picks the best: every server is measured first.
        // No test of the servers: only the Aether hops get a TCP test, and the fastest one is put in front of the chosen server.
        _uiState.update { it.copy(phase = V2GetPhase.Tcping, detail = "") }
        withContext<Unit>(Dispatchers.IO) {
            V2GetAether.pickBest(V2GetConfigSource.aetherLinks())
            Unit
        }
        _uiState.update { it.copy(phase = V2GetPhase.None, detail = "") }
        _uiState.update { it.copy(servers = V2GetConfigSource.loadServers(), selectedGuid = V2GetConfigSource.selectedGuid()) }
        return beginStart()
    }

    /**
     * A server the person chose by hand is tested too: TCP, then the real test (skipped when it passed one a short
     * while ago). When it does not work, it goes to the bad ones, the best working server takes its place and the
     * person is told.
     */
    private suspend fun verifyChosenServer() {
        val guid = V2GetConfigSource.selectedGuid() ?: return
        val server = V2GetConfigSource.loadServers().firstOrNull { it.guid == guid } ?: return
        if (server.family == "AETHER") return
        if ((V2GetHealth.fresh(guid)?.real ?: -1L) > 0L) return
        var ok = true
        _uiState.update { it.copy(phase = V2GetPhase.Tcping) }
        dataSource.clearAllTestDelayResults(listOf(guid))
        if (runServerTest(listOf(guid), onlyTcp = true, budgetMs = TCP_BUDGET_MS) == false) return
        val tcp = readDelays(listOf(guid))[guid] ?: 0L
        if (tcp > 0L) V2GetHealth.markGood(guid, tcp, -1L) else if (tcp < 0L && server.family !in TCP_UNTESTABLE) ok = false
        if (ok) {
            _uiState.update { it.copy(phase = V2GetPhase.RealPing) }
            dataSource.clearAllTestDelayResults(listOf(guid))
            if (runServerTest(listOf(guid), onlyTcp = false, budgetMs = REAL_BUDGET_MS) == false) return
            val real = readDelays(listOf(guid))[guid] ?: 0L
            if (real > 0L) V2GetHealth.markGood(guid, tcp, real) else if (real < 0L) ok = false
        }
        if (!ok) {
            V2GetHealth.markBad(guid)
            if (V2GetConfigSource.loadServers().size > 1) {
                measureAndSelect()
                if (V2GetConfigSource.selectedGuid() != guid) {
                    _uiState.update { it.copy(info = "سرور انتخابی شما پاسخ نداد؛ سریع‌ترین سرور سالم انتخاب شد") }
                }
            }
        }
        _uiState.update { it.copy(phase = V2GetPhase.None, detail = "") }
    }

    /**
     * Once connected, the tunnel itself is tested: a request through it. When nothing passes twice in a row the server
     * goes to the bad ones and the screen is asked to switch. The first time, a real download measures the speed
     * (kept for choosing later); a very slow server is replaced when a clearly better one is known.
     */
    private fun startTunnelWatch() {
        if (true) { _uiState.update { it.copy(verifying = false) }; return } // tests of the servers are cancelled
        if (watchJob?.isActive == true) return
        // An Aether server gets no test at all: the connection is shown as made.
        val chosen = V2GetConfigSource.loadServers().firstOrNull { it.guid == _uiState.value.selectedGuid }
        if (chosen?.family == "AETHER") {
            _uiState.update { it.copy(verifying = false) }
            return
        }
        // The connect page stays up until the first check is done.
        _uiState.update { it.copy(verifying = true) }
        watchJob = viewModelScope.launch {
            var fails = 0
            var slowStrikes = 0
            var lastSpeedAt = System.currentTimeMillis()
            try {
                delay(VERIFY_SETTLE_MS)
                // The first check decides: a tunnel that passes no traffic, or cannot download even a little, is dropped
                // at once; the speed is measured and kept, and a very slow server is replaced when a better one is known.
                var guid = _uiState.value.selectedGuid
                if (!V2GetProbe.reachable(5_000)) {
                    guid?.let { V2GetHealth.markBad(it) }
                    requestSwitch("dead")
                    return@launch
                }
                val mbps = V2GetProbe.speedMbps()
                if (mbps == null) {
                    guid?.let { V2GetHealth.markBad(it) }
                    requestSwitch("dead")
                    return@launch
                }
                guid?.let { V2GetHealth.markSpeed(it, mbps) }
                // A server that is nearly stopped after its first seconds is set aside at once: the search goes on.
                if (mbps < VERY_SLOW_MBPS && switchBudget > 0 && guid != null) {
                    V2GetHealth.markBad(guid)
                    requestSwitch("slow")
                    return@launch
                }
                if (mbps < SLOW_MBPS && switchBudget > 0 && guid != null && betterAlternative(guid) != null) {
                    requestSwitch("slow")
                    return@launch
                }
                _uiState.update { it.copy(verifying = false) }
                while (_uiState.value.connection == V2GetConnection.Connected) {
                    delay(if (fails > 0) 3_000L else WATCH_INTERVAL_MS)
                    if (_uiState.value.connection != V2GetConnection.Connected) break
                    guid = _uiState.value.selectedGuid
                    if (V2GetProbe.reachable()) {
                        fails = 0
                        // A light speed check now and then: a free server that slows down later is dropped after two low readings.
                        if (System.currentTimeMillis() - lastSpeedAt >= SPEED_RECHECK_MS) {
                            lastSpeedAt = System.currentTimeMillis()
                            val m = V2GetProbe.speedMbps(bytes = 1_500_000, deadlineMs = 4_000L)
                            if (m != null && guid != null) V2GetHealth.markSpeed(guid, m)
                            slowStrikes = if (m != null && m < VERY_SLOW_MBPS) slowStrikes + 1 else 0
                            if (slowStrikes >= 2 && switchBudget > 0 && guid != null) {
                                V2GetHealth.markBad(guid)
                                requestSwitch("slow")
                                return@launch
                            }
                        }
                    } else {
                        fails++
                        if (fails >= 2 && guid != null) {
                            V2GetHealth.markBad(guid)
                            requestSwitch("dead")
                            return@launch
                        }
                    }
                }
            } finally {
                _uiState.update { it.copy(verifying = false) }
            }
        }
    }

    private fun requestSwitch(reason: String) {
        _uiState.update { it.copy(switchSeq = it.switchSeq + 1, switchReason = reason, switching = true) }
    }

    /** A healthy server clearly better than [current] by the score (delay and speed), or null. */
    private fun betterAlternative(current: String): String? {
        // The same fresh measurements the search reads, so what it picks is what is judged better here.
        val fresh = V2GetHealth.freshMap().filterValues { it.real > 0L }.mapValues { it.value.real }
        val scores = V2GetHealth.scores(fresh)
        val mine = scores[current] ?: return null
        val best = scores.filterKeys { it != current }.minByOrNull { it.value } ?: return null
        return if (best.value < mine * 0.7) best.key else null
    }

    /** The server to switch to after a dead or slow tunnel, or null (no budget left, or nothing better). */
    suspend fun switchTarget(current: String, dead: Boolean): String? {
        if (switchBudget <= 0) return null
        val target = if (dead) {
            nextServer(setOf(current))
        } else {
            betterAlternative(current)
        }
        if (target != null) switchBudget--
        return target
    }

    /** The app wants to change server by itself: true while the switches since the last press of connect are not used up. */
    fun allowSwitch(): Boolean {
        if (switchBudget <= 0) return false
        switchBudget--
        return true
    }

    /** The person pressed connect: the app may change the server by itself again. */
    fun resetSwitchBudget() {
        switchBudget = SWITCH_MAX
    }

    /** The switch found no other server: the connect page may close. */
    fun endSwitching() {
        _uiState.update { it.copy(switching = false) }
    }

    fun infoShown() {
        _uiState.update { it.copy(info = null) }
    }

    /**
     * Picks the server the connection starts on, as fast as a working one is found, with a hard time bound: a TCP
     * connection to every server (quick), then the real delay test (a request through the server itself) for the
     * fastest few, a batch at a time. The servers not tested are kept in [alternatives] and tested in the background once the connection is up,
     * so the person never waits for them. A server that cannot be tested by TCP (UDP based) is not dropped by the
     * first step. When no server passed the real test, the lowest TCP time wins; when nothing could be measured, the
     * selection stays as it was.
     */
    private suspend fun selectBestServer() {
        if (V2GetConfigSource.loadServers().size < 2) return
        backgroundJob?.cancel()
        alternatives = emptyList()
        try {
            if (!measureAndSelect()) return
            // Nothing healthy is left: only now the subscription is downloaded again, and the new list is measured once.
            if (V2GetConfigSource.needsRefresh()) {
                withContext(Dispatchers.IO) { V2GetConfigSource.refreshProfile() }
                measureAndSelect()
            }
        } finally {
            _uiState.update { it.copy(phase = V2GetPhase.None, detail = "") }
        }
    }

    /**
     * The servers are measured in batches, so that even a phone with little memory and a list of a thousand servers
     * is never asked for everything at once:
     * 0) the server of the last connection first: one TCP test and one real test.
     * 1) servers that were measured healthy a short while ago are taken from the cache, no test.
     * 2) otherwise the list goes through in batches of 100 (50 on a weak phone): TCP test of the batch, real test of
     *    the survivors (fastest TCP first, three at a time); the first batch with a server that answers the real test
     *    ends the search, the best of them wins. The speed is measured right after connecting (the connect page
     *    stays until then); a server that fails it goes to the bad ones, and the search goes on with the next batch.
     * A test that did not finish (0) says nothing and sets nothing aside; one that failed (below 0) sets it aside.
     * False when the person cancelled the start.
     */
    private suspend fun measureAndSelect(): Boolean {
        // Aether servers run their own core only while connected, so no test can judge them: they are left out of the search.
        val servers = V2GetConfigSource.loadServers().filter { it.guid !in V2GetHealth.bad() && it.family != "AETHER" }
        if (servers.isEmpty()) return true
        val guids = servers.map { it.guid }
        val family = servers.associate { it.guid to it.family }
        dataSource.clearAllTestDelayResults(guids)
        _uiState.update { it.copy(phase = V2GetPhase.Tcping, detail = "") }

        V2GetSettings.lastGood()?.takeIf { it in guids }?.let { last ->
            if (runServerTest(listOf(last), onlyTcp = true, budgetMs = LAST_GOOD_BUDGET_MS) == false) return false
            val lastTcp = readDelays(listOf(last))[last] ?: 0L
            if (lastTcp > 0L) {
                V2GetHealth.markMany(mapOf(last to lastTcp), emptyList())
                // TCP alone proves little: the real test has to answer too before the server is taken without a search.
                _uiState.update { it.copy(phase = V2GetPhase.RealPing) }
                dataSource.clearAllTestDelayResults(listOf(last))
                if (runServerTest(listOf(last), onlyTcp = false, budgetMs = REAL_BUDGET_MS) == false) return false
                val lastReal = readDelays(listOf(last))[last] ?: 0L
                if (lastReal > 0L) {
                    V2GetHealth.markGood(last, lastTcp, lastReal)
                    selectServer(last)
                    alternatives = guids.filter { it != last }
                    return true
                }
                if (lastReal < 0L) {
                    V2GetHealth.markBad(last)
                    V2GetSettings.setLastGood("")
                }
            } else if (lastTcp < 0L && family[last] !in TCP_UNTESTABLE) {
                // It answered "no": set aside. A test that did not finish (0) proves nothing and sets nothing aside.
                V2GetHealth.markBad(last)
                V2GetSettings.setLastGood("")
            }
        }

        val tcp = HashMap<String, Long>()
        val cached = V2GetHealth.freshMap()
        for (s in servers) {
            cached[s.guid]?.let { e -> tcp[s.guid] = e.tcp.takeIf { it > 0L } ?: e.real.takeIf { it > 0L } ?: e.tcp }
        }
        val known = servers.filter { (cached[it.guid]?.real ?: -1L) > 0L && it.guid !in V2GetHealth.bad() }
        if (known.isNotEmpty()) {
            val real = known.associate { it.guid to cached.getValue(it.guid).real }
            val best = bestServer(known, tcp, V2GetHealth.scores(real))
            best?.let { selectServer(it) }
            alternatives = known.map { it.guid }.filter { it != best }
            return true
        }

        val batchSize = if (isWeakDevice()) WEAK_BATCH_SIZE else BATCH_SIZE
        val batches = servers.filter { it.guid !in V2GetHealth.bad() }.chunked(batchSize)
        for ((index, batch) in batches.withIndex()) {
            val detail = "دسته ${index + 1} از ${batches.size}"
            _uiState.update { it.copy(phase = V2GetPhase.Tcping, detail = detail) }
            val need = batch.filter { cached[it.guid] == null }.map { it.guid }
            if (need.isNotEmpty()) {
                dataSource.clearAllTestDelayResults(need)
                if (runServerTest(need, onlyTcp = true, budgetMs = TCP_BATCH_BUDGET_MS) == false) return false
                val measured = readDelays(need)
                tcp.putAll(measured)
                V2GetHealth.markMany(
                    good = measured.filterValues { it > 0L },
                    bad = measured.filter { (g, t) -> t < 0L && family[g] !in TCP_UNTESTABLE }.keys,
                )
            }
            val badNow = V2GetHealth.bad()
            val survivors = batch.filter { it.guid !in badNow }
            val order = realTestOrder(survivors, tcp)
            if (order.isEmpty()) continue

            _uiState.update { it.copy(phase = V2GetPhase.RealPing, detail = detail) }
            val real = HashMap<String, Long>()
            for (group in order.chunked(REAL_BATCH_SIZE)) {
                dataSource.clearAllTestDelayResults(group)
                if (runServerTest(group, onlyTcp = false, budgetMs = REAL_BUDGET_MS) == false) return false
                readDelays(group).forEach { (g, d) ->
                    if (d > 0L) {
                        real[g] = d
                        V2GetHealth.markGood(g, tcp[g] ?: -1L, d)
                    } else if (d < 0L) {
                        V2GetHealth.markBad(g)
                    }
                }
                if (real.size >= REAL_ENOUGH) break
            }
            if (real.isNotEmpty()) {
                val healthy = survivors.filter { it.guid in real }
                val best = bestServer(healthy, tcp, V2GetHealth.scores(real))
                best?.let { selectServer(it) }
                alternatives = healthy.map { it.guid }.filter { it != best }
                return true
            }
        }
        // Not one server answered the real test: nothing is chosen here; the caller downloads the list again
        // when every server is set aside.
        return true
    }

    /**
     * Once the connection is up, the servers the start did not reach are tested for real, one at a time, so that a
     * server is known to work (and how fast) when Zero-Drop needs a replacement. This runs beside the connection and
     * never holds it back; it ends with the connection or when a newer start begins.
     */
    private fun startBackgroundTests() {
        if (true) return // tests of the servers are cancelled
        val connected = _uiState.value.selectedGuid
        val byGuid = _uiState.value.servers.associateBy { it.guid }
        val pending = alternatives.ifEmpty { _uiState.value.servers.map { it.guid } }
            .filter { it != connected && byGuid[it] != null && byGuid[it]?.family != "AETHER" }
        // The running state is announced more than once for one connection: a test already under way is left alone.
        if (backgroundJob?.isActive == true) return
        alternatives = emptyList()
        if (pending.isEmpty() || isWeakDevice()) return
        backgroundJob = viewModelScope.launch {
            // The connection settles first: a second core beside a core that is still starting is what an old phone
            // cannot carry, so the tests begin only once it has been up for a while, and only a few.
            delay(BACKGROUND_TEST_DELAY_MS)
            for (guid in pending.take(BACKGROUND_TEST_MAX)) {
                if (_uiState.value.connection != V2GetConnection.Connected) return@launch
                dataSource.clearAllTestDelayResults(listOf(guid))
                if (runServerTest(listOf(guid), onlyTcp = false, budgetMs = REAL_BUDGET_MS) == false) return@launch
            }
        }
    }

    /** A phone with little memory: the extra cores of the background tests would crowd out the tunnel's own. */
    private fun isWeakDevice(): Boolean = try {
        val manager = com.v2ray.ang.AngApplication.application.getSystemService(android.app.ActivityManager::class.java)
        manager == null || manager.isLowRamDevice || manager.memoryClass < WEAK_DEVICE_MEMORY_CLASS_MB
    } catch (e: Exception) {
        true
    }

    /**
     * The server Zero-Drop moves to after [failed] ones: the one that passed the real test with the lowest delay,
     * else the first that has not failed. Null when every server has failed.
     */
    suspend fun nextServer(failed: Set<String>): String? {
        val servers = _uiState.value.servers
        val delays = readDelays(servers.map { it.guid })
        failed.forEach { V2GetHealth.markBad(it) }
        // A healthy server first (the lowest real delay); only without any, the bad ones are tried.
        val healthy = V2GetHealth.realDelays() + delays.filterValues { it > 0L }
        return nextAlternative(servers, failed + V2GetHealth.bad(), healthy) ?: nextAlternative(servers, failed, delays)
    }

    private suspend fun readDelays(guids: List<String>): Map<String, Long> = withContext(Dispatchers.IO) {
        guids.associateWith { dataSource.decodeAffiliationInfo(it)?.testDelayMillis ?: -1L }
    }

    /**
     * Asks the test service to measure [guids] and waits for it, at most [budgetMs]; what did not finish by then is
     * cancelled. True when it finished, false when it was cancelled from outside, null when the budget ran out.
     */
    private suspend fun runServerTest(guids: List<String>, onlyTcp: Boolean, budgetMs: Long): Boolean? {
        val requestId = UUID.randomUUID().toString()
        val done = CompletableDeferred<Boolean>()
        pendingTests[requestId] = done
        dataSource.sendMsg2TestService(
            TestServiceMessage(AppConfig.MSG_MEASURE_CONFIG_START, serverGuids = guids, onlyTcp = onlyTcp),
            requestId,
        )
        val finished = withTimeoutOrNull(budgetMs) { done.await() }
        pendingTests.remove(requestId)
        if (finished == null) dataSource.cancelAllPing()
        return finished
    }

    /** The person ended a start that was still measuring servers: the tests stop and the screen is idle again. */
    fun cancelStart() {
        startGraceUntil = 0L
        backgroundJob?.cancel()
        watchJob?.cancel()
        dataSource.cancelAllPing()
        pendingTests.values.forEach { it.complete(false) }
        _uiState.update {
            it.copy(connection = V2GetConnection.Disconnected, phase = V2GetPhase.None, verifying = false, switching = false, detail = "")
        }
    }

    /** The person asked to stop: a "not running" answer is the truth again, so the screen follows it at once. */
    fun stopRequested() {
        startGraceUntil = 0L
    }

    /** A start that did not go ahead after [beginStart], such as a refused VPN permission. */
    fun startCancelled() {
        startGraceUntil = 0L
        _uiState.update { it.copy(connection = V2GetConnection.Disconnected) }
    }

    fun noticeShown() {
        _uiState.update { it.copy(notice = null) }
    }

    override fun onCleared() {
        dataSource.close()
    }

    class Factory(private val dataSource: MainDataSource) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = V2GetViewModel(dataSource) as T
    }

    companion object {
        private const val COUNTRY_ATTEMPTS = 4
        private const val TCP_BUDGET_MS = 3_500L

        /** The one TCP test of the last good server. */
        private const val LAST_GOOD_BUDGET_MS = 1_500L

        /** The real tests of the start: at most this many servers, this many at a time, so the start ends in seconds. */
        private const val REAL_TEST_MAX = 6
        private const val REAL_BATCH_SIZE = 3

        /** The real tests stop once this many servers answered, so the fastest of several is chosen. */
        private const val REAL_ENOUGH = 3

        /** The background tests wait this long after the connection is up, and test at most this many servers. */
        private const val BACKGROUND_TEST_DELAY_MS = 20_000L
        private const val BACKGROUND_TEST_MAX = 5
        private const val SWITCH_MAX = 6

        /** Servers measured at a time: a list of a thousand is gone through in batches, the phone never takes it all at once. */
        private const val BATCH_SIZE = 100
        private const val WEAK_BATCH_SIZE = 50
        private const val TCP_BATCH_BUDGET_MS = 8_000L
        private const val VERIFY_SETTLE_MS = 1_000L
        private const val WATCH_INTERVAL_MS = 30_000L

        /** A measured download speed under this (megabits per second) counts as slow. */
        private const val SLOW_MBPS = 2.0

        /** Under this (about 100 KB/s) a server is dropped, even when no better one is known yet. */
        private const val VERY_SLOW_MBPS = 0.8

        /** The light speed check while connected comes this often. */
        private const val SPEED_RECHECK_MS = 4 * 60 * 1000L

        /** Below this heap class (in MB) a phone is treated as weak and runs no background tests. */
        private const val WEAK_DEVICE_MEMORY_CLASS_MB = 192

        /** One batch of real tests; a batch of dead servers costs no more than this. */
        private const val REAL_BUDGET_MS = 6_000L

        /** How long a "not running" answer is ignored after a start began: the daemon is still starting then. */
        internal const val START_GRACE_MS = 20_000L

        /** The kinds of server a TCP connection says nothing about: they speak UDP. */
        private val TCP_UNTESTABLE = setOf("HYSTERIA2", "WIREGUARD", "AETHER")

        /**
         * The servers worth the real delay test: those whose TCP test answered, and those a TCP test cannot judge.
         * When every one failed, every one stays: a failed test is not proof when the phone's own network is the problem.
         */
        internal fun tcpSurvivors(servers: List<V2GetServer>, tcp: Map<String, Long>): List<String> {
            val alive = servers.filter { (tcp[it.guid] ?: -1L) > 0L || it.family in TCP_UNTESTABLE }.map { it.guid }
            return alive.ifEmpty { servers.map { it.guid } }
        }

        /**
         * The order the survivors get the real test in: the fastest TCP answer first, the ones a TCP test cannot judge
         * after those that answered, in the order of the list.
         */
        internal fun realTestOrder(servers: List<V2GetServer>, tcp: Map<String, Long>): List<String> {
            val alive = tcpSurvivors(servers, tcp)
            val (answered, silent) = alive.partition { (tcp[it] ?: -1L) > 0L }
            return answered.sortedBy { tcp.getValue(it) } + silent
        }

        /** The replacement after failures: the lowest real delay that is positive, else the first server not failed. */
        internal fun nextAlternative(servers: List<V2GetServer>, failed: Set<String>, delays: Map<String, Long>): String? {
            val left = servers.filter { it.guid !in failed }
            return left.filter { (delays[it.guid] ?: -1L) > 0L }.minByOrNull { delays.getValue(it.guid) }?.guid
                ?: left.firstOrNull()?.guid
        }

        /**
         * The best server: the lowest real delay among the survivors; failing any, the lowest TCP time; failing any,
         * the first survivor. Null only without servers.
         */
        internal fun bestServer(servers: List<V2GetServer>, tcp: Map<String, Long>, real: Map<String, Long>): String? {
            if (servers.isEmpty()) return null
            val alive = tcpSurvivors(servers, tcp)
            alive.filter { (real[it] ?: -1L) > 0L }.minByOrNull { real.getValue(it) }?.let { return it }
            alive.filter { (tcp[it] ?: -1L) > 0L }.minByOrNull { tcp.getValue(it) }?.let { return it }
            return alive.first()
        }

        internal fun reduce(state: V2GetUiState, event: MainServiceEvent, startInFlight: Boolean = false): V2GetUiState = when (event) {
            MainServiceEvent.StateRunning,
            MainServiceEvent.StateStartSuccess -> state.copy(connection = V2GetConnection.Connected)

            // "Not running" is also what a state query answers while the servers are still being measured for the
            // start: nothing runs yet, and the start under way is not over.
            MainServiceEvent.StateStopSuccess ->
                if (state.phase != V2GetPhase.None) state else state.copy(connection = V2GetConnection.Disconnected)

            // The same answer while the daemon is still starting a connection just asked for is not a stop.
            MainServiceEvent.StateNotRunning ->
                if (state.phase != V2GetPhase.None ||
                    (startInFlight && state.connection == V2GetConnection.Connecting)
                ) state else state.copy(connection = V2GetConnection.Disconnected)

            is MainServiceEvent.StateConnecting -> state.copy(connection = V2GetConnection.Connecting)

            is MainServiceEvent.StateStartFailure -> state.copy(
                connection = V2GetConnection.Disconnected,
                notice = V2GetNotice.StartFailure(event.message.orEmpty()),
            )

            else -> state
        }
    }
}
