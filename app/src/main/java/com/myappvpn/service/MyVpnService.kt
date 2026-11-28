package com.myappvpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.myappvpn.BuildConfig
import com.myappvpn.R
import com.myappvpn.data.datastore.AppPreferences
import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.repository.DnsRepository
import com.myappvpn.util.DnsConfigInjector
import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.data.repository.ConfigRepository
import com.myappvpn.domain.usecase.ConnectVpnUseCase
import com.myappvpn.domain.validation.AppPathProbe
import com.myappvpn.domain.validation.AppPathReport
import com.myappvpn.domain.validation.AppPathResult
import com.myappvpn.ui.MainActivity
import com.myappvpn.util.HotspotHelper
import com.myappvpn.util.RussianApps
import com.myappvpn.util.SplitTunnelPolicy
import com.myappvpn.util.XrayConfigBuilder
import com.myappvpn.util.XrayPoolPreflight
import com.myappvpn.data.repository.BrokenServerRegistry
import com.myappvpn.data.repository.NetworkKey
import com.myappvpn.data.repository.NetworkKeyProvider
import com.myappvpn.data.repository.ServerHealthLedger
import com.myappvpn.domain.validation.MicroTestResult
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

@AndroidEntryPoint
class MyVpnService : VpnService() {

    companion object {
        const val TAG = "MyVpnService"
        // Balancer pre-flight (`xray run -test` + bisection, see preflightBalancer): total time
        // cap, per-run timeout, max runs, cached verdicts.
        private const val PREFLIGHT_BUDGET_MS = 5_000L
        private const val PREFLIGHT_RUN_TIMEOUT_MS = 3_000L
        private const val PREFLIGHT_MAX_RUNS = 40
        private const val PREFLIGHT_CACHE_SIZE = 6
        const val ACTION_CONNECT = "com.myappvpn.CONNECT"
        const val ACTION_DISCONNECT = "com.myappvpn.DISCONNECT"
        // Hot-switch to a specific server while the tunnel is up (swaps Xray outbound, keeps TUN).
        const val ACTION_SWITCH_SERVER = "com.myappvpn.SWITCH_SERVER"
        const val EXTRA_SERVER_ID = "server_id"
        // Hot-switch back to Auto (balancer) while the tunnel is up. Extras: EXTRA_XRAY_CONFIG
        // (balancer config WITHOUT auth), EXTRA_SERVER_NAME, EXTRA_POOL_IDS, EXTRA_HOTSPOT_SHARING
        // (ignored — the session's hotspot setting is kept).
        const val ACTION_SWITCH_AUTO = "com.myappvpn.SWITCH_AUTO"
        const val EXTRA_XRAY_CONFIG = "xray_config"
        const val EXTRA_SOCKS_PORT = "socks_port"
        const val EXTRA_SERVER_NAME = "server_name"
        const val EXTRA_HOTSPOT_SHARING = "hotspot_sharing"
        const val EXTRA_BALANCER_MODE = "balancer_mode"
        // Ordered server ids matching proxy-0..N in the balancer config (index = N). Lets the
        // service map the active/pinned `proxy-N` (from `xray api bi/bo`) back to a real server.
        const val EXTRA_POOL_IDS = "pool_ids"
        // OpenFlux (Beta) connect: ACTION_CONNECT with EXTRA_OPENFLUX=true + URL/token, and NO
        // EXTRA_XRAY_CONFIG — the service builds the Xray→bridge chain itself (it owns the random
        // session ports, incl. the bridge's). EXTRA_SERVER_NAME / EXTRA_HOTSPOT_SHARING as usual.
        const val EXTRA_OPENFLUX = "openflux"
        const val EXTRA_OPENFLUX_URL = "openflux_url"
        const val EXTRA_OPENFLUX_TOKEN = "openflux_token"
        /** true = the URL/token are the author's demo exit → never show/log its host. */
        const val EXTRA_OPENFLUX_DEMO = "openflux_demo"
        /** Bridge `-transport`: "v2" (default, URL/token) | "mailru" | "cups" | "session" (link). */
        const val EXTRA_OPENFLUX_TRANSPORT = "openflux_transport"
        /** Carrier channels: document link / room code / openflux:// share link. */
        const val EXTRA_OPENFLUX_LINK = "openflux_link"
        /** Share links: optional encryption key. */
        const val EXTRA_OPENFLUX_SECRET = "openflux_secret"
        /** [connectedServer] id of an OpenFlux session (synthetic profile, not in Room). */
        const val OPENFLUX_SERVER_ID = "__openflux__"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "vpn_service"
        // OpenFlux carrier asks for a browser check (captcha) → separate, audible notification.
        private const val CAPTCHA_NOTIFICATION_ID = 1002
        private const val CAPTCHA_CHANNEL_ID = "openflux_check"
        // Carrier channels: after "connecting", wait this long for "connected" before going CONNECTED.
        private const val OPENFLUX_CARRIER_CONNECT_WAIT_MS = 20_000L
        // Sticky balancer: only re-check the active route's Telegram reachability this often.
        private const val BALANCER_PROBE_INTERVAL_MS = 5 * 60_000L
        // Auto balancer pool size (same as ConnectVpnUseCase's POOL_LIMIT) for rebuilds.
        private const val BALANCER_POOL_LIMIT = 50
        private const val OWNER_CHECK_PREFS = "owner_check"
        private const val KEY_OWNER_LOOKUP_BROKEN_FP = "lookup_broken_fingerprint"
        // Network handover during connect: how long the connect waits for the debounce / rate
        // limit before restarting Xray, how often a check may be cut short by a handover before
        // the connect goes on unverified, and the longest pause for the new network to settle.
        private const val HANDOVER_CONNECT_WAIT_MS = 8_000L
        private const val HANDOVER_MAX_CONNECT_RETRIES = 4
        private const val HANDOVER_SETTLE_WAIT_MS = 5_000L
        // "Too slow / dead" = couldn't FULLY load Telegram within this budget (one probe).
        private const val TELEGRAM_PROBE_TIMEOUT_MS = 18_000
        // OpenFlux connect: wait this long for the exit's first OFSTATUS before going CONNECTED.
        private const val OPENFLUX_FIRST_STATUS_TIMEOUT_MS = 8_000L

        private val _vpnState = MutableStateFlow(VpnState.DISCONNECTED)
        val vpnState: StateFlow<VpnState> = _vpnState.asStateFlow()

        // Hotspot proxy endpoint of the live session: non-null only while CONNECTED with hotspot
        // sharing enabled and a hotspot IP present when the current Xray config was built.
        private val _hotspotInfo = MutableStateFlow<HotspotInfo?>(null)
        val hotspotInfo: StateFlow<HotspotInfo?> = _hotspotInfo.asStateFlow()

        private val _connectedServer = MutableStateFlow<ServerProfile?>(null)
        val connectedServer: StateFlow<ServerProfile?> = _connectedServer.asStateFlow()

        // AUTO while a balancer session exists, MANUAL while a single-server session exists,
        // OPENFLUX while an OpenFlux (Beta) session exists, null when DISCONNECTED/ERROR.
        private val _activeMode = MutableStateFlow<ActiveMode?>(null)
        val activeMode: StateFlow<ActiveMode?> = _activeMode.asStateFlow()

        // OpenFlux (Beta) refusal reported by the exit: "busy" (demo full), "expired" (this
        // install's one-time demo trial is used up), "ended" (demo campaign over), "quota" (demo
        // daily traffic budget spent), "noclient" (outdated app) or "badtoken" (wrong token/URL).
        // Each one STOPS the session (see stopOnOpenFluxRefusal) and the reason stays here after
        // the teardown so the UI can explain it; cleared when the next connect starts (or via
        // clearOpenFluxStatus()). null = no refusal.
        private val _openFluxStatus = MutableStateFlow<String?>(null)
        val openFluxStatus: StateFlow<String?> = _openFluxStatus.asStateFlow()
        val OPENFLUX_REFUSALS = setOf("busy", "expired", "ended", "quota", "noclient", "badtoken", "unsupported")

        /** Dismiss a stale refusal reason (e.g. the user left OpenFlux mode). */
        fun clearOpenFluxStatus() { _openFluxStatus.value = null }

        // Demo exit only: trial seconds / traffic MB left as last reported by the bridge (at each
        // session start). null when not connected via OpenFlux or the exit doesn't report it.
        private val _openFluxDemoLeftSec = MutableStateFlow<Int?>(null)
        val openFluxDemoLeftSec: StateFlow<Int?> = _openFluxDemoLeftSec.asStateFlow()
        /** SystemClock.elapsedRealtime() when [openFluxDemoLeftSec] was last received. */
        @Volatile var openFluxDemoLeftSecAt: Long = 0L
            private set
        private val _openFluxDemoLeftMb = MutableStateFlow<Int?>(null)
        val openFluxDemoLeftMb: StateFlow<Int?> = _openFluxDemoLeftMb.asStateFlow()

        // OpenFlux carrier channels: the carrier traffic currently rides ("mailru", "cupsonline",
        // "session", or a session link's active carrier like "yandex"). null = direct / no session.
        private val _openFluxCarrier = MutableStateFlow<String?>(null)
        val openFluxCarrier: StateFlow<String?> = _openFluxCarrier.asStateFlow()

        // A carrier waits for a browser check at this URL (CaptchaActivity). null = none.
        private val _openFluxCaptcha = MutableStateFlow<String?>(null)
        val openFluxCaptcha: StateFlow<String?> = _openFluxCaptcha.asStateFlow()

        // Bridge of the live service instance (for cookies from CaptchaActivity).
        @Volatile private var liveOpenFluxManager: OpenFluxManager? = null

        /**
         * Cookies ("a=1; b=2") from a solved browser check → the running bridge's stdin.
         * false = no OpenFlux bridge running / not delivered.
         */
        fun submitOpenFluxCookies(header: String): Boolean =
            liveOpenFluxManager?.sendCookies(header) == true

        // True while a hot-switch (to a server or back to Auto) is being applied.
        private val _switching = MutableStateFlow(false)
        val switching: StateFlow<Boolean> = _switching.asStateFlow()

        // Do APPS get internet through the tunnel? (DNS via the TUN resolver + TLS to the answer,
        // see AppPathProbe). Orthogonal to vpnState; UNKNOWN when not checked / not applicable.
        private val _appPathHealth = MutableStateFlow<AppPathHealth>(AppPathHealth.UNKNOWN)
        val appPathHealth: StateFlow<AppPathHealth> = _appPathHealth.asStateFlow()

        // Bumped by requestAutoRetry(): a live Auto session (watchdog / kill-switch recovery)
        // retries its server search at once instead of waiting for the back-off.
        private val autoRetrySeq = MutableStateFlow(0L)

        /**
         * "Try again" for Auto (EXHAUSTED / no internet): the running Auto session starts its
         * search over at once (tried list cleared, fresh pool). false = no live Auto session
         * (the caller connects instead).
         */
        fun requestAutoRetry(): Boolean {
            val live = _activeMode.value == ActiveMode.AUTO &&
                (_vpnState.value == VpnState.CONNECTED || _vpnState.value == VpnState.BLOCKED)
            if (live) autoRetrySeq.update { it + 1 }
            return live
        }

        /** Last app-path check of this process, one line (for diagnostics; no secrets). */
        @Volatile var lastAppPathReport: String? = null
            private set

        // Local SOCKS port of the live tunnel (0 = not connected; random per session). Lets the app route its OWN
        // requests (e.g. subscription refresh) THROUGH the tunnel — the app is excluded from its
        // TUN, so without this its traffic goes over the restricted operator network directly.
        @Volatile var activeSocksPort: Int = 0

        /** Developer report: SystemClock.elapsedRealtime() when connect() brought the tunnel up; 0 = none. */
        @Volatile var sessionStartedAt: Long = 0L
            private set

        /** Developer report: raw owner-check counters of the live TUN; null = no TUN. */
        fun ownerCheckSnapshot(): OwnerCheckSnapshot? = liveOwnerServer?.let {
            OwnerCheckSnapshot(it.queries.get(), it.denied.get(), it.errors.get(), it.lastDenied, it.ownerCheckDegraded)
        }

        // Socket-owner server of the live TUN (GitHub issue #8) — read by diagnostics.
        @Volatile private var liveOwnerServer: OwnerUidServer? = null
        // Why the owner check is off for the live TUN (Android 10 policy); null = on / no TUN.
        @Volatile private var liveOwnerOffReason: String? = null

        /**
         * One-line state of the tun2socks socket-owner check for diagnostics, e.g.
         * "on, queries=120 denied=3 errors=0 ownerCheckDegraded=false, last denied: tcp 172.19.0.1:40000 1.2.3.4:443 (…)"
         * or "off (api 29 < 30)". null = no TUN (not connected).
         */
        fun ownerCheckStats(): String? {
            val s = liveOwnerServer ?: return liveOwnerOffReason?.let { "off ($it)" }
            return buildString {
                append("on, queries=${s.queries.get()} denied=${s.denied.get()} errors=${s.errors.get()}")
                append(" ownerCheckDegraded=${s.ownerCheckDegraded}")
                if (s.ownerCheckDegraded) append(" invalidUidAllowed=${s.invalidUidAllowed}")
                s.lastDenied?.let { append(", last denied: ").append(it) }
            }
        }
    }

    @Inject lateinit var preferences: AppPreferences
    @Inject lateinit var trafficMonitor: TrafficMonitor
    @Inject lateinit var configRepository: ConfigRepository
    @Inject lateinit var xrayMicroTest: com.myappvpn.domain.validation.XrayMicroTest
    @Inject lateinit var dnsRepository: DnsRepository
    // Always-on VPN / system restart: reconnect in the stored mode (see startAlwaysOn()).
    @Inject lateinit var connectVpnUseCase: ConnectVpnUseCase
    // Auto: per-network server health (successes / failures with cooldowns) + network identity.
    @Inject lateinit var healthLedger: ServerHealthLedger
    @Inject lateinit var networkKeyProvider: NetworkKeyProvider

    // User's custom DNS for this session (null = built-in defaults). Read at connect, updated by
    // startDnsObserver(); applied to every Xray config in prepareConfig().
    @Volatile private var currentDns: EffectiveDns? = null
    private var dnsObserverJob: Job? = null
    // OpenFlux: the DNS setting whose non-DoH:443 entries we last logged as dropped (log once).
    @Volatile private var openFluxDnsWarnedFor: EffectiveDns? = null

    // An uncaught exception in any service coroutine must not crash the process (that would drop
    // the TUN and leak traffic): log it and, if a session is live, engage the kill-switch.
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> onUncaughtCoroutineError(e) }
    )
    private lateinit var xrayManager: XrayManager
    private lateinit var tun2SocksManager: Tun2SocksManager
    // Answers tun2socks' per-flow "who owns this socket?" queries; one per established TUN
    // (recreated in buildTun, stopped in cleanupProcesses). null → tun2socks runs without the check.
    @Volatile private var ownerUidServer: OwnerUidServer? = null
    private lateinit var openFluxManager: OpenFluxManager

    /** OpenFlux (Beta) session parameters (URL/token from the connect intent). */
    private class OpenFluxTarget(
        val url: String, val token: String, val demo: Boolean,
        val transport: String = "v2", val link: String = "", val secret: String = "",
    ) {
        val direct: Boolean get() = transport == "v2"
        override fun toString(): String = "OpenFluxTarget(demo=$demo, transport=$transport)"   // never leak URL/token/link
    }

    // OpenFlux session: Xray's "proxy" outbound → local bridge (libofbridge) → user's PHP exit.
    // Read on the main thread (switch filtering) → volatile.
    @Volatile private var openFluxMode = false
    // Session generation: incremented at the start of every connect() (under opMutex). An async
    // refusal stop captures it and only tears down if it still matches (else it's stale).
    @Volatile private var sessionGen = 0L
    private var openFlux: OpenFluxTarget? = null
    // Bridge listen port + SOCKS5 credentials (random per session; kept across bridge restarts).
    private var bridgePort = 0
    private var bridgeUser = ""
    private var bridgePass = ""
    // AppPreferences.installId() (sent to the exit as -client), cached after the first read.
    @Volatile private var installIdCache: String? = null

    private var tunFd: ParcelFileDescriptor? = null

    /** Random loopback ports of the current session (picked at connect, kept until teardown). */
    private data class LocalPorts(val socks: Int)
    private var ports = LocalPorts(10808)
    private val currentSocksPort: Int get() = ports.socks
    private var currentServerName: String = "Unknown"
    private var hotspotSharingEnabled = false
    // Stable hotspot SOCKS credentials (from preferences) — set at connect when sharing is on.
    private var hotspotCreds: Pair<String, String>? = null
    // Stable per-install hotspot ports (http to socks, from preferences) — set together with creds.
    private var hotspotPorts: Pair<Int, Int>? = null
    // Set when Xray couldn't start with the control-API Unix socket: from then on configs are
    // started without the API (Auto mode works, just without balancer pinning).
    @Volatile private var apiDisabled = false
    // Hotspot endpoint baked into the most recent prepared config (null = no hotspot inbounds).
    @Volatile private var configHotspot: HotspotInfo? = null

    // Default-network tracking (underlying network for the VPN + handover detection).
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastDefaultNetwork: Network? = null
    // Set when the default network changes (Wi-Fi ↔ mobile); the watchdog consumes it and resets
    // its failure streak so a handover isn't treated as a server failure.
    @Volatile private var networkSwitched = false
    // Handover handling: which network the running Xray uses, debounce / rate limit of the
    // restart that drops connections stuck on the old network, "a check overlapped a handover".
    private val handover = NetworkHandoverPolicy()
    // Bumped on every default-network change / loss: a running connect-time check gives up on it.
    private val networkChanges = MutableStateFlow(0L)
    // Debounced restart of Xray (+ OpenFlux bridge) after a handover (see scheduleHandoverRestart).
    private var handoverJob: Job? = null
    // Always-on / system-restart connect that is resolving the stored mode (main thread only).
    private var alwaysOnJob: Job? = null
    @Volatile private var lastUncaughtBlackholeAt = 0L
    // Balancer (auto) mode: Xray observatory picks/switches the active server in-core.
    private var balancerMode = false
    private var lastXrayConfig: String = ""   // authed config of the current session (for restart)
    // Balancer pool: ordered server ids where index == proxy-N in the Xray config (set from
    // EXTRA_POOL_IDS). Lets us map the active/pinned proxy back to a real server.
    private var balancerPoolIds: List<String> = emptyList()
    // Current balancer override (e.g. "proxy-33") that we pinned via `xray api bo`, or null.
    private var pinnedTag: String? = null
        set(value) {
            field = value
            // The Xray-error counter attributes observatory failures to the pinned tag only.
            if (::xrayManager.isInitialized) xrayManager.pinnedOutboundTag = value
        }
    private var watchdogJob: Job? = null
    // App-path check bookkeeping of the session (new per connect; watchdog-owned afterwards).
    private var appPathTracker = AppPathTracker()
    // Set by beginAppPathVerification(): the next watchdog checks the app path right away
    // (after a hot-switch / recovery) instead of after its grace period.
    @Volatile private var verifyAppPathOnWatchdogStart = false
    // Auto: pins that failed the connect-time app-path check (the connect ended with "no
    // internet") — seeds the first watchdog's app-path episode, not blamed yet.
    @Volatile private var connectAppPathFailedTags: Set<String> = emptySet()
    // Auto: servers tried on this network this session, escalations (next pool slice) and the
    // EXHAUSTED back-off. New per session / switch to Auto; reset on a network change.
    private var escalation = AutoEscalation()
    // Auto search state shown OVER the app-path health (SEARCHING while walking servers,
    // EXHAUSTED while backing off); null = plain app-path health. See setHealth().
    @Volatile private var healthOverlay: AppPathHealth? = null
    private var splitTunnelObserverJob: Job? = null
    private var backgroundProbeJob: Job? = null
    private var poolReverifyJob: Job? = null
    // Kill-switch: keep TUN up + block traffic on unexpected failure, then auto-recover.
    private var killSwitchEnabled = true
    // "Обход DPI" (TLS ClientHello fragmentation), read once per connect; see prepareConfig.
    @Volatile private var tlsFragmentEnabled = false
    // "Российские приложения без VPN" → Russian SITES go direct as well (routing rules, see
    // prepareConfig). Read at connect, updated live by the split-tunnel observer.
    @Volatile private var ruSitesDirect = false
    private var recoveryJob: Job? = null

    // Latest startId seen by onStartCommand. disconnect() stops via stopSelf(lastStartId) (never the
    // unconditional stopSelf()), so a start request AMS delivered after it isn't killed.
    // Main thread only.
    private var lastStartId: Int = 0
    // In-flight connect / disconnect coroutines (touched on the main thread only).
    private var connectJob: Job? = null
    private var disconnectJob: Job? = null
    // The disconnectJob the current connectJob waits for (null = it didn't wait). Main thread.
    private var connectQueuedBehind: Job? = null

    // Serializes EVERY state-mutating operation (connect body, hot-switches, watchdog actions,
    // recovery attempts, split-tunnel TUN rebuild, disconnect teardown) so they never race on
    // xrayManager / tunFd / session fields. NOT reentrant: only top-level entry points take it;
    // everything they call is lock-free ("*Locked" = caller must hold opMutex).
    private val opMutex = Mutex()

    /** A user hot-switch request. Latest wins (see [pendingSwitch]). */
    private sealed class SwitchRequest {
        data class Server(val serverId: String) : SwitchRequest()
        data class Auto(val config: String, val name: String, val poolIds: List<String>) : SwitchRequest()
    }

    // Latest not-yet-applied user switch. Requests that arrive while the initial connect is in
    // flight wait here until connect() finishes (dropped if it fails); later ones overwrite it.
    private val pendingSwitch = AtomicReference<SwitchRequest?>(null)

    // Parent of all switch coroutines — disconnect cancels its children so a running/queued switch
    // releases opMutex promptly and can't resurrect the session behind the teardown.
    private val switchParent = SupervisorJob(serviceScope.coroutineContext[Job])

    // Per-session SOCKS5 auth credentials — prevents other apps from using our proxy
    // (CVE: unauthenticated local SOCKS proxy deanonymization, see habr.com/ru/articles/1020080)
    @Volatile private var proxyUser: String = ""
    @Volatile private var proxyPass: String = ""

    override fun onCreate() {
        super.onCreate()
        xrayManager = XrayManager(this)
        tun2SocksManager = Tun2SocksManager(this)
        openFluxManager = OpenFluxManager(this)
        liveOpenFluxManager = openFluxManager
        createNotificationChannel()
        // Bridge exit status while in OpenFlux mode: a refusal (busy / expired / ended / quota /
        // noclient / badtoken) is published and ends the session. Outside OpenFlux mode the
        // published reason is left alone — it must survive the teardown for the UI.
        serviceScope.launch {
            openFluxManager.status.collect { s ->
                if (!openFluxMode) return@collect
                when {
                    s in OPENFLUX_REFUSALS -> {
                        val gen = sessionGen   // the session this refusal belongs to
                        _openFluxStatus.value = s
                        stopOnOpenFluxRefusal(s, gen)
                    }
                    // "" = bridge (re)started / stopped by the kill-switch — nothing new.
                    s.isEmpty() -> Unit
                    else -> _openFluxStatus.value = null   // "ok" (or "error": transient, not surfaced)
                }
            }
        }
        serviceScope.launch {
            openFluxManager.leftSec.collect {
                openFluxDemoLeftSecAt = android.os.SystemClock.elapsedRealtime()
                _openFluxDemoLeftSec.value = if (openFluxMode) it else null
            }
        }
        serviceScope.launch {
            openFluxManager.leftMb.collect { _openFluxDemoLeftMb.value = if (openFluxMode) it else null }
        }
        serviceScope.launch {
            openFluxManager.carrier.collect { _openFluxCarrier.value = if (openFluxMode) it else null }
        }
        // Carrier captcha: publish for the in-app prompt + a notification opening CaptchaActivity.
        serviceScope.launch {
            openFluxManager.captchaUrl.collect { url ->
                val shown = if (openFluxMode) url else null
                _openFluxCaptcha.value = shown
                if (shown != null) showCaptchaNotification(shown) else cancelCaptchaNotification()
            }
        }
    }

    private fun showCaptchaNotification(url: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CAPTCHA_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CAPTCHA_CHANNEL_ID, getString(R.string.openflux_captcha_channel),
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val open = PendingIntent.getActivity(
                this, 2,
                com.myappvpn.ui.CaptchaActivity.intent(this, url),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(this, CAPTCHA_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_vpn_key)
                .setContentTitle(getString(R.string.openflux_captcha_title))
                .setContentText(getString(R.string.openflux_captcha_notif_text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(CAPTCHA_NOTIFICATION_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "Captcha notification failed: ${e.javaClass.simpleName}")
        }
    }

    private fun cancelCaptchaNotification() {
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(CAPTCHA_NOTIFICATION_ID) }
    }

    /**
     * The OpenFlux exit refused us (see [OPENFLUX_REFUSALS]): end the session like a normal
     * disconnect — no kill-switch, no retries — keeping [openFluxStatus] = [reason] for the UI.
     * A connect still in flight handles a refusal itself (it waits for the first answer), so we
     * only act after it finished and only if the SAME OpenFlux session ([gen] = [sessionGen] when
     * the refusal was observed) is still there — checked under opMutex, so a stale refusal can't
     * kill a newer session. Any thread.
     */
    private fun stopOnOpenFluxRefusal(reason: String, gen: Long) {
        Handler(Looper.getMainLooper()).post {
            if (!openFluxMode || gen != sessionGen || disconnectJob?.isActive == true) return@post
            val inFlightConnect = connectJob?.takeIf { it.isActive }
            Log.w(TAG, "OpenFlux exit refused the session ('$reason') — stopping")
            disconnectJob = serviceScope.launch {
                inFlightConnect?.join()
                val stopped = opMutex.withLock {
                    // The connect already stopped / a teardown ran / a newer session took over.
                    if (!openFluxMode || gen != sessionGen) {
                        Log.i(TAG, "Stale OpenFlux refusal ('$reason') dropped")
                        return@withLock false
                    }
                    _vpnState.value = VpnState.DISCONNECTING
                    pendingSwitch.set(null)
                    teardownSessionLocked()   // also cancels watchdog / recovery / observers
                    // The reason outlives the session so the UI can explain it.
                    _openFluxStatus.value = reason
                    _vpnState.value = VpnState.DISCONNECTED
                    true
                }
                if (!stopped) return@launch
                Log.i(TAG, "VPN disconnected (OpenFlux refusal)")
                withContext(Dispatchers.Main) {
                    val newerConnect = connectJob?.let { it !== inFlightConnect && it.isActive } == true
                    if (!newerConnect) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(lastStartId)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // We are started via startForegroundService → startForeground MUST happen promptly for
        // EVERY start, synchronously, before any early return (else ForegroundServiceDidNotStart-
        // InTimeException). Later code updates the notification text.
        enterForegroundNow(if (intent?.action == ACTION_DISCONNECT) VpnState.DISCONNECTING else null)

        when (intent?.action) {
            ACTION_CONNECT -> {
                val ofTarget = if (intent.getBooleanExtra(EXTRA_OPENFLUX, false)) {
                    val url = intent.getStringExtra(EXTRA_OPENFLUX_URL)?.trim().orEmpty()
                    val token = intent.getStringExtra(EXTRA_OPENFLUX_TOKEN)?.trim().orEmpty()
                    val transport = intent.getStringExtra(EXTRA_OPENFLUX_TRANSPORT)?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: "v2"
                    val link = intent.getStringExtra(EXTRA_OPENFLUX_LINK)?.trim().orEmpty()
                    val secret = intent.getStringExtra(EXTRA_OPENFLUX_SECRET)?.trim().orEmpty()
                    val usable = if (transport == "v2") url.isNotEmpty() && token.isNotEmpty() else link.isNotEmpty()
                    if (!usable) {
                        Log.w(TAG, "OpenFlux CONNECT without URL/token/link — ignored")
                        stopIfIdle(startId)
                        return START_NOT_STICKY
                    }
                    OpenFluxTarget(
                        url, token, intent.getBooleanExtra(EXTRA_OPENFLUX_DEMO, false),
                        transport = transport, link = link, secret = secret,
                    )
                } else null
                // OpenFlux: the service builds the chain config itself (needs the session ports).
                val xrayConfig = if (ofTarget != null) "" else intent.getStringExtra(EXTRA_XRAY_CONFIG)
                if (xrayConfig == null) {
                    Log.w(TAG, "CONNECT without config — ignored")
                    stopIfIdle(startId)
                    return START_NOT_STICKY
                }
                val st = _vpnState.value
                val disconnectInFlight = disconnectJob?.takeIf { it.isActive }
                if (disconnectInFlight != null) {
                    // A disconnect is tearing the current session down (its state may not even
                    // be published yet, e.g. CONNECT→DISCONNECT→CONNECT back-to-back): don't drop
                    // this CONNECT — queue it behind the teardown. Only ignore it if a connect is
                    // already queued behind this very disconnect.
                    if (connectJob?.isActive == true && connectQueuedBehind === disconnectInFlight) {
                        Log.w(TAG, "CONNECT ignored — a connect is already queued behind the disconnect")
                        return START_NOT_STICKY
                    }
                } else if (st == VpnState.CONNECTED || st == VpnState.CONNECTING || connectJob?.isActive == true) {
                    // A second connect would build a new TUN and leak the old fd / processes.
                    Log.w(TAG, "CONNECT ignored — session already $st")
                    return START_NOT_STICKY
                }
                // EXTRA_SOCKS_PORT is ignored: local ports are random per session (see connect()).
                val serverName = intent.getStringExtra(EXTRA_SERVER_NAME) ?: "Unknown"
                val hotspotSharing = intent.getBooleanExtra(EXTRA_HOTSPOT_SHARING, false)
                val balancer = intent.getBooleanExtra(EXTRA_BALANCER_MODE, false)
                // Authoritative proxy-N → server id mapping (index = N), as built into the config.
                val poolIds = intent.getStringArrayListExtra(EXTRA_POOL_IDS) ?: emptyList<String>()
                // If a disconnect is still tearing down, let it finish first (it would otherwise
                // kill the processes this connect starts).
                val pendingDisconnect = disconnectInFlight
                connectQueuedBehind = pendingDisconnect
                connectJob = serviceScope.launch {
                    pendingDisconnect?.join()
                    connect(xrayConfig, serverName, hotspotSharing, balancer && ofTarget == null, poolIds, ofTarget)
                }
            }
            ACTION_SWITCH_SERVER -> {
                val serverId = intent.getStringExtra(EXTRA_SERVER_ID)
                if (serverId == null) {
                    stopIfIdle(startId)
                    return START_NOT_STICKY
                }
                requestSwitch(SwitchRequest.Server(serverId), startId)
            }
            ACTION_SWITCH_AUTO -> {
                val config = intent.getStringExtra(EXTRA_XRAY_CONFIG)
                if (config == null) {
                    Log.w(TAG, "SWITCH_AUTO without config — ignored")
                    stopIfIdle(startId)
                    return START_NOT_STICKY
                }
                val name = intent.getStringExtra(EXTRA_SERVER_NAME) ?: "Auto"
                val poolIds = intent.getStringArrayListExtra(EXTRA_POOL_IDS)?.toList() ?: emptyList()
                // EXTRA_HOTSPOT_SHARING is intentionally ignored: the session's value is kept.
                requestSwitch(SwitchRequest.Auto(config, name, poolIds), startId)
            }
            ACTION_DISCONNECT -> {
                val inFlightConnect = connectJob
                disconnectJob = serviceScope.launch { disconnect(inFlightConnect) }
            }
            null, VpnService.SERVICE_INTERFACE -> {
                // Always-on VPN / system (re)start: null intent or android.net.VpnService action.
                startAlwaysOn(startId)
            }
            else -> {
                Log.w(TAG, "Unknown start intent (${intent?.action}) — ignoring")
                stopIfIdle(startId)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Always-on VPN: connect in the stored mode via [ConnectVpnUseCase] (which sends ACTION_CONNECT
     * back to us): Auto → balancer; Manual → the pinned server (Auto if none). No-op when a session
     * already exists. If building the connect fails, the session goes to ERROR. Main thread.
     */
    private fun startAlwaysOn(startId: Int) {
        val st = _vpnState.value
        val busy = st == VpnState.CONNECTED || st == VpnState.CONNECTING || st == VpnState.BLOCKED ||
            connectJob?.isActive == true || alwaysOnJob?.isActive == true
        if (busy) {
            Log.i(TAG, "Always-on start ignored — session already $st")
            return
        }
        Log.i(TAG, "Always-on / system start — connecting in the stored mode")
        val pendingDisconnect = disconnectJob
        alwaysOnJob = serviceScope.launch {
            pendingDisconnect?.join()
            try {
                if (preferences.openfluxEnabled.first()) {
                    connectVpnUseCase.connectOpenFlux()   // throws if URL/token are missing
                } else {
                    val auto = preferences.autoMode.first()
                    val pinned = if (auto) null else configRepository.getSelectedServer()
                    if (pinned != null) connectVpnUseCase(pinned) else connectVpnUseCase.connectAuto()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Always-on connect failed: ${e.message}")
                opMutex.withLock {
                    // Only if no connect took over meanwhile.
                    if (_vpnState.value != VpnState.CONNECTED && _vpnState.value != VpnState.CONNECTING) failSession()
                }
            }
        }
    }

    /** Synchronous startForeground for the current start request. */
    private fun enterForegroundNow(stateOverride: VpnState?) {
        val st = stateOverride ?: when (_vpnState.value) {
            VpnState.CONNECTED, VpnState.BLOCKED -> _vpnState.value   // keep live session text
            else -> VpnState.CONNECTING                               // "Подключение…"
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification(currentServerName, st))
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
        }
    }

    /** For a start request we won't act on: drop foreground + stop, unless a session is live. */
    private fun stopIfIdle(startId: Int) {
        val st = _vpnState.value
        val busy = st == VpnState.CONNECTED || st == VpnState.CONNECTING ||
            st == VpnState.BLOCKED || st == VpnState.DISCONNECTING ||
            connectJob?.isActive == true || disconnectJob?.isActive == true ||
            alwaysOnJob?.isActive == true
        if (busy) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    // ── Hot-switch requests (main thread) ───────────────────────────────────────

    /**
     * Queue a user switch (latest wins) and launch a coroutine that applies it. If the initial
     * connect is still in flight (e.g. long balancer warm-up), the request waits for it to finish
     * and is applied right after a successful connect (dropped if connect fails).
     */
    private fun requestSwitch(req: SwitchRequest, startId: Int) {
        val st = _vpnState.value
        val inFlightConnect = connectJob?.takeIf { it.isActive }
        val live = st == VpnState.CONNECTED || st == VpnState.BLOCKED || st == VpnState.CONNECTING
        if (inFlightConnect == null && (!live || disconnectJob?.isActive == true)) {
            Log.w(TAG, "Switch ignored — no live session ($st)")
            stopIfIdle(startId)
            return
        }
        if (openFluxMode && inFlightConnect == null) {
            // Don't even preempt the watchdog: leaving OpenFlux is a controller-driven reconnect.
            Log.i(TAG, "Switch ignored — OpenFlux session (controller reconnects instead)")
            return
        }
        pendingSwitch.set(req)   // latest wins
        if (inFlightConnect != null) Log.i(TAG, "Switch queued until connect completes")
        serviceScope.launch(switchParent) { applyPendingSwitch(inFlightConnect) }
    }

    private suspend fun applyPendingSwitch(inFlightConnect: Job?) {
        inFlightConnect?.join()
        // A sibling switch coroutine may already have consumed the latest request.
        if (pendingSwitch.get() == null) return
        // Preempt background ops BEFORE taking the lock — cancellation makes them release it.
        watchdogJob?.cancel()
        recoveryJob?.cancel()
        opMutex.withLock {
            val req = pendingSwitch.getAndSet(null)
            val st = _vpnState.value
            if (req == null || tunFd == null || (st != VpnState.CONNECTED && st != VpnState.BLOCKED)) {
                if (req != null) Log.w(TAG, "Switch dropped — no live tunnel ($st)")
                resumeMonitoringLocked()
                return
            }
            if (openFluxMode) {
                // Leaving OpenFlux is a full reconnect driven by ConnectionController.
                Log.i(TAG, "Switch ignored — OpenFlux session (controller reconnects instead)")
                resumeMonitoringLocked()
                return
            }
            when (req) {
                is SwitchRequest.Server -> switchToServerLocked(req.serverId)
                is SwitchRequest.Auto -> switchToAutoLocked(req.config, req.name, req.poolIds)
            }
        }
    }

    /** Restart whichever background monitor matches the current state (after a no-op switch). */
    private fun resumeMonitoringLocked() {
        when (_vpnState.value) {
            VpnState.CONNECTED -> if (watchdogJob?.isActive != true) startWatchdog()
            VpnState.BLOCKED -> if (recoveryJob?.isActive != true) scheduleRecovery()
            else -> Unit
        }
    }

    // ── Connect ────────────────────────────────────────────────────────────────

    private suspend fun connect(
        xrayConfig: String,
        serverName: String,
        hotspotSharing: Boolean = false,
        balancer: Boolean = false,
        poolIds: List<String> = emptyList(),
        openFluxTarget: OpenFluxTarget? = null,
    ) { opMutex.withLock {
        sessionGen++   // only written under opMutex
        // Leftovers of a previous session (e.g. BLOCKED kill-switch TUN, ERROR) — release them
        // so we never overwrite (leak) a live TUN fd / processes.
        if (tunFd != null || xrayManager.isRunning || openFluxManager.isRunning) cleanupProcesses()
        handover.reset()
        // A refusal reason of the previous OpenFlux session is kept past its teardown for the
        // UI — a new connect (any mode) starts clean.
        _openFluxStatus.value = null
        currentServerName = serverName
        hotspotSharingEnabled = hotspotSharing
        openFluxMode = openFluxTarget != null
        openFlux = openFluxTarget
        balancerMode = balancer && !openFluxMode
        balancerPoolIds = if (balancerMode) poolIds else emptyList()
        resetAutoSearchState()
        _activeMode.value = when {
            openFluxMode -> ActiveMode.OPENFLUX
            balancerMode -> ActiveMode.AUTO
            else -> ActiveMode.MANUAL
        }
        try {
            killSwitchEnabled = preferences.killSwitchEnabled.first()
            tlsFragmentEnabled = preferences.tlsFragmentEnabled.first()
            if (tlsFragmentEnabled) Log.i(TAG, "DPI bypass: TLS ClientHello fragmentation ON")
            ruSitesDirect = preferences.ruBypassEnabled.first()
            currentDns = try {
                dnsRepository.effectiveConfig()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Custom DNS load failed, using defaults: ${e.message}")
                null
            }
            _vpnState.value = VpnState.CONNECTING
            startForeground(NOTIFICATION_ID, buildNotification(serverName, VpnState.CONNECTING))

            // Random loopback SOCKS port for this session. Fixed well-known ports
            // could be pre-bound by another app whenever Xray isn't listening.
            // OpenFlux: one more port for the local bridge + its own random SOCKS5 credentials.
            // (No loopback HTTP inbound any more; the control API is a private Unix socket.)
            val picked = LocalProxyAuth.pickFreeLoopbackPorts(if (openFluxMode) 2 else 1)
            ports = LocalPorts(socks = picked[0])
            if (openFluxMode) {
                bridgePort = picked[1]
                val (bu, bp) = LocalProxyAuth.randomCredentials()
                bridgeUser = bu
                bridgePass = bp
            }

            // Hotspot sharing: stable credentials + per-install random ports for the hotspot inbounds.
            hotspotCreds = if (!hotspotSharing) null else try {
                hotspotPorts = preferences.ensureHotspotPorts()
                preferences.ensureHotspotCredentials()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Hotspot credentials unavailable — sharing disabled for this session: ${e.message}")
                null
            }

            // Generate per-session proxy auth to prevent other apps from using our SOCKS5 proxy
            generateProxyAuth()
            // OpenFlux: the bridge must be listening BEFORE Xray (its "proxy" outbound dials it).
            if (openFluxMode && !startOpenFluxBridge()) {
                failConnect("Failed to start OpenFlux bridge")
                return
            }
            val authedConfig = prepareConfig(if (openFluxMode) openFluxChainTemplate() else xrayConfig)
            lastXrayConfig = authedConfig
            LocalProxyAuth.setSession(proxyUser, proxyPass)

            // 1. Start XRay
            if (!startXray(authedConfig)) {
                failConnect("Failed to start XRay")
                return
            }

            // OpenFlux: don't go CONNECTED before the exit's first session answer. A refusal
            // (busy / expired / …) ends the connect cleanly; "ok"/"error"/timeout → go on (the
            // watchdog handles a silent exit).
            if (openFluxMode) {
                val first = withTimeoutOrNull(OPENFLUX_FIRST_STATUS_TIMEOUT_MS) {
                    openFluxManager.status.first { it.isNotEmpty() }
                }
                if (first in OPENFLUX_REFUSALS) {
                    stopForOpenFluxRefusalLocked(first!!)
                    return
                }
                if (first == null) Log.w(TAG, "OpenFlux: no exit answer within ${OPENFLUX_FIRST_STATUS_TIMEOUT_MS / 1000} s — continuing")
                // Carrier channels report "connecting" at once: give the carrier a moment to join
                // its document/room (or the node's handshake). A captcha or "error" → go on (the
                // in-app prompt / watchdog take over); so does a timeout.
                if (first == "connecting") {
                    val joined = withTimeoutOrNull(OPENFLUX_CARRIER_CONNECT_WAIT_MS) {
                        combine(openFluxManager.status, openFluxManager.captchaUrl) { s, c -> s != "connecting" || c != null }
                            .first { it }
                    }
                    Log.i(TAG, "OpenFlux carrier: ${if (joined == null) "still connecting — continuing" else openFluxManager.status.value}")
                }
            }
            activeSocksPort = currentSocksPort   // expose for in-tunnel subscription refresh
            sessionStartedAt = android.os.SystemClock.elapsedRealtime()

            // 2. Establish TUN interface with current split-tunnel settings
            tunFd = buildTun() ?: run {
                failConnect("Failed to establish TUN interface")
                return
            }
            registerNetworkCallback()

            // 3. Start tun2socks (native fork+exec for proper fd inheritance)
            if (!tun2SocksManager.start(tunFd = tunFd!!.fd, socksPort = currentSocksPort, proxyUser = proxyUser, proxyPass = proxyPass, ownerSocket = ownerUidServer?.name)) {
                failConnect("Failed to start tun2socks")
                return
            }

            // 4. Start traffic monitoring
            trafficMonitor.start()

            // Balancer: stay in CONNECTING (UI shows "searching") until the observatory finds
            // a server that actually reaches Telegram, so CONNECTED is honest. Then PIN that pick
            // (xray api bo) so the route stays put instead of drifting on ping jitter.
            if (balancerMode) {
                pinnedTag = null
                // balancerPoolIds already set from EXTRA_POOL_IDS (authoritative proxy-N mapping).
                // Pin a server we already know works ON THIS NETWORK at once (the app-path check
                // below judges it); with none known, rolling side-test waves pick one.
                pinFirst("connect")
            }

            // Running processes ≠ working internet for apps: check the apps' own path (DNS via
            // the TUN resolver → dns-out, then TLS to the answer) before saying "connected".
            // Auto tries other servers on failure; manual connects with a warning.
            appPathTracker = AppPathTracker()
            if (openFluxMode) setHealth(AppPathHealth.UNKNOWN)
            else if (!verifyAppPathOnConnectLocked()) {
                failConnect("Xray restart after a network change failed")
                return
            }

            _vpnState.value = VpnState.CONNECTED
            _connectedServer.value = if (openFluxMode) {
                openFluxProfile()   // synthetic — never touches the Room selection
            } else if (balancerMode) {
                connectedServerForTag(pinnedTag) ?: balancerPlaceholder(serverName)
            } else {
                safeDb("selected server") { configRepository.getSelectedServer() }
            }
            updateNotification(serverName, VpnState.CONNECTED)
            publishHotspotInfo()
            if (BuildConfig.DEBUG) Log.i(TAG, "VPN connected via $serverName")

            // 5. Observe split-tunnel changes → rebuild TUN seamlessly
            startSplitTunnelObserver()
            startDnsObserver()

            // 6. Watchdog — sticky-pin health + seamless re-pin on real failure
            startWatchdog()

            // 7. Background re-verify of the 24h working pool — drop entries that went dead
            startWorkingPoolReverify()

        } catch (e: CancellationException) {
            throw e   // cancelled by disconnect()/onDestroy — they own the teardown
        } catch (e: Exception) {
            failConnect("Connect failed: ${e.message}")
        }
    } }

    // ── OpenFlux (Beta) ──────────────────────────────────────────────────────────

    /**
     * UI model of an OpenFlux session: "OpenFlux · <host of the phpbox URL>" (no path/query) for
     * the user's own exit, "OpenFlux · демо" for the author's demo exit (its host is never shown).
     */
    private fun openFluxProfile(): ServerProfile {
        val target = openFlux
        val label = if (target?.demo == true) {
            "демо"
        } else if (target != null && !target.direct) {
            // Carrier channels: no exit host in the settings — name the channel (never the link).
            when (target.transport) {
                "mailru" -> "Mail.ru"
                "cups" -> "Cups"
                else -> "ссылка"
            }
        } else {
            target?.url?.let { u -> runCatching { java.net.URI(u).host }.getOrNull() }
                ?.takeIf { it.isNotBlank() } ?: "?"
        }
        return ServerProfile(
            id = OPENFLUX_SERVER_ID, name = "OpenFlux · $label", flag = "🧪",
            country = "OpenFlux", address = "", port = 0, vlessUri = "",
        )
    }

    /** Xray → bridge chain template for the current session ports (prepareConfig adds auth etc.). */
    private fun openFluxChainTemplate(): String =
        XrayConfigBuilder.buildSocksChain(ports.socks, bridgePort, bridgeUser, bridgePass)

    /** (Re)start the bridge on the session's bridge port/credentials. Caller holds opMutex. */
    private suspend fun startOpenFluxBridge(): Boolean {
        val target = openFlux ?: return false
        // Stable per install → cached; the first call happens inside connect()'s try.
        val clientId = installIdCache ?: preferences.installId().also { installIdCache = it }
        return openFluxManager.start(
            target.url, target.token, clientId, bridgePort, bridgeUser, bridgePass, target.demo,
            transport = target.transport, link = target.link, secret = target.secret,
        )
    }

    /**
     * Connect-time refusal by the OpenFlux exit: tear down like a normal disconnect (no ERROR,
     * no kill-switch), keep [openFluxStatus] = [reason], then leave the foreground once the
     * connect coroutine has returned. Caller (connect) holds opMutex.
     */
    private fun stopForOpenFluxRefusalLocked(reason: String) {
        Log.w(TAG, "OpenFlux exit refused the session ('$reason') — stopping")
        pendingSwitch.set(null)
        teardownSessionLocked()
        _openFluxStatus.value = reason
        _vpnState.value = VpnState.DISCONNECTED
        serviceScope.launch(Dispatchers.Main) {
            // connectJob is main-thread state: read it here. It is the calling connect (CONNECT
            // is ignored while that is active) or, if it already finished, possibly a newer one.
            val job = connectJob
            job?.join()
            // Skip if a newer connect / a user disconnect took over meanwhile.
            if (_vpnState.value == VpnState.DISCONNECTED && connectJob === job) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(lastStartId)
            }
        }
    }

    /**
     * Rebuild the whole OpenFlux chain under the live TUN: restart the bridge (same port/creds;
     * a fresh port if that one got taken meanwhile), then start Xray with a freshly built chain
     * config. Used by the watchdog's one-shot restart and by kill-switch recovery (replaces the
     * blackhole Xray). Caller holds opMutex.
     */
    private suspend fun recoverOpenFluxLocked(): Boolean {
        openFluxManager.stop()
        if (!startOpenFluxBridge()) {
            Log.w(TAG, "OpenFlux bridge restart failed — retrying on a fresh port")
            bridgePort = LocalProxyAuth.pickFreeLoopbackPorts(1)[0]
            if (!startOpenFluxBridge()) return false
        }
        val cfg = prepareConfig(openFluxChainTemplate())
        if (!startXray(cfg)) return false   // start() replaces the old / blackhole process
        lastXrayConfig = cfg
        return true
    }

    /** UI model for the Auto session before/without a resolved pinned server. */
    private fun balancerPlaceholder(name: String) = ServerProfile(
        id = "__balancer__", name = name, flag = "⚖️",
        country = "Auto", address = "", port = 0, vlessUri = "",
    )

    /**
     * Initial connect failed: tear everything down, publish ERROR and leave the foreground
     * state so the service doesn't linger with a stale "connecting" notification.
     * Caller holds opMutex.
     */
    private fun failConnect(reason: String) {
        Log.e(TAG, reason)
        pendingSwitch.set(null)   // a switch queued behind a failed connect is dropped
        failSession()
    }

    /**
     * Session is unrecoverable (or kill switch is off): tear down, publish ERROR and leave the
     * foreground so no stale "active" notification lingers. Caller holds opMutex.
     */
    private fun failSession() {
        cleanupProcesses()
        activeSocksPort = 0
        LocalProxyAuth.clearSession()
        _vpnState.value = VpnState.ERROR
        Handler(Looper.getMainLooper()).post {
            // Skip if a new connect already started meanwhile (it owns the foreground now).
            if (_vpnState.value == VpnState.ERROR && connectJob?.isActive != true) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(lastStartId)
            }
        }
    }

    // ── Proxy auth (CVE mitigation) ──────────────────────────────────────────

    /** Generate random credentials for this VPN session. */
    private fun generateProxyAuth() {
        val (u, p) = LocalProxyAuth.randomCredentials()
        proxyUser = u
        proxyPass = p
    }

    /**
     * THE config chokepoint — every Xray start (connect, hot-switch, auto-switch, recovery,
     * rebuild, restart, kill-switch blackhole) goes through here. Idempotent. It:
     *  1. rewrites the local inbounds to the session's random loopback ports and forces them to
     *     listen on 127.0.0.1 only ([rewriteLocalPorts]);
     *  2. adds the hotspot inbounds (bound to the CURRENT hotspot IP only) when sharing is on;
     *  3. injects the per-session SOCKS/HTTP auth into the loopback inbounds (never hotspot-*);
     *  4. inserts the loopback/TUN-subnet (and hotspot→private) block rules;
     *  5. applies the user's custom DNS ([withDns] = false for the blackhole config, which has no
     *     proxy outbound for the resolver rule to point at).
     * Also records the hotspot endpoint baked into this config in [configHotspot].
     */
    private fun prepareConfig(configJson: String, withDns: Boolean = true): String {
        val root = JSONObject(configJson)

        // Hotspot endpoint for this config: re-resolved every time so a restart never tries to
        // bind an IP that disappeared (hotspot turned off) — and picks it up once it appears.
        val creds = hotspotCreds
        val hPorts = hotspotPorts
        val hotspotIp = if (hotspotSharingEnabled && creds != null && hPorts != null) HotspotHelper.getHotspotIp(this) else null
        val hotspot = if (hotspotIp != null && creds != null && hPorts != null) {
            HotspotInfo(hotspotIp, hPorts.first, hPorts.second, creds.first, creds.second)
        } else null

        rewriteLocalPorts(root, ports, hotspot)
        injectProxyAuth(root)
        // DPI bypass: VPN-server outbounds get a ClientHello-fragmenting finalmask.tcp "fragment".
        // Never for OpenFlux (its chain goes to the local bridge); `false` strips it (idempotent).
        XrayConfigBuilder.applyTlsFragment(root, tlsFragmentEnabled && !openFluxMode)
        // "Российские приложения без VPN": Russian sites/IPs → direct (blocked-in-RU media → proxy
        // first). Never for OpenFlux: its exit is already in Russia and the chain stays the only
        // path. Never for the blackhole ([withDns] = false): it has no proxy and no "direct".
        XrayConfigBuilder.applyRuSitesDirect(root, ruSitesDirect && !openFluxMode && withDns)
        // Hotspot inbounds: only real hotspot clients may use them — connections from the phone
        // itself (its hotspot IP, loopback, or any address outside the hotspot subnet) are
        // blackholed, so apps outside the tunnel can't CONNECT through the no-auth HTTP inbound
        // to learn the exit IP (issue #8).
        XrayConfigBuilder.applyLocalBlockRules(
            root,
            if (hotspot != null) listOf(HotspotInfo.TAG_HTTP, HotspotInfo.TAG_SOCKS) else emptyList(),
            hotspotIp = hotspot?.ip,
            hotspotPrefix = hotspot?.ip?.let { HotspotHelper.getPrefixLength(it) } ?: 24,
        )
        configHotspot = hotspot

        val rendered = root.toString(2)
        // The bundled Xray once refused the API Unix socket → keep the API off (see startXray).
        val authed = if (apiDisabled) stripApi(rendered) ?: rendered else rendered
        if (!withDns) return authed
        val userDns = currentDns ?: return authed
        // OpenFlux: the resolver's traffic goes to the bridge, which only does TCP CONNECT to
        // 80/443 — plain UDP/TCP DNS and DoH on other ports would silently fail (CONNECTED but
        // nothing resolves). Keep DoH:443 only (default DoH if none is left).
        val dns = if (openFluxMode) {
            DnsConfigInjector.restrictToDoh443(userDns).also { filtered ->
                if (filtered !== userDns && openFluxDnsWarnedFor != userDns) {
                    openFluxDnsWarnedFor = userDns   // log once per DNS setting, not per restart
                    val kept = userDns.servers.count { it in filtered.servers }
                    val fallback = if (kept == 0) " — using default DoH" else ""
                    Log.w(TAG, "OpenFlux: dropped ${userDns.servers.size - kept} non-DoH:443 DNS " +
                        "server(s) (bridge only reaches 80/443)$fallback")
                }
            }
        } else userDns
        return try {
            DnsConfigInjector.inject(authed, dns)
        } catch (e: Exception) {
            Log.e(TAG, "DNS inject failed, keeping default DNS: ${e.message}")
            authed
        }
    }

    /**
     * Local inbounds → session SOCKS port, loopback-only; the loopback HTTP inbound is dropped and
     * the API inbound moves to the private Unix socket. Old hotspot-* inbounds are dropped and, if
     * [hotspot] is non-null, re-added bound to the hotspot IP (never 0.0.0.0):
     * hotspot-http (no auth — Android's Wi-Fi proxy can't authenticate; the hotspot password is
     * the gate) and hotspot-socks (stable user/password, UDP).
     */
    private fun rewriteLocalPorts(root: JSONObject, p: LocalPorts, hotspot: HotspotInfo?) {
        val old = root.optJSONArray("inbounds") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until old.length()) {
            val inbound = old.optJSONObject(i) ?: continue
            val tag = inbound.optString("tag")
            if (tag.startsWith("hotspot-")) continue
            // No loopback HTTP inbound: nothing in the app uses it (tun2socks, in-tunnel refresh
            // and micro-tests are SOCKS-only) — one less local listener to probe.
            if (tag == "http") continue
            if (tag == "api") {
                // Control API → private Unix socket (never a TCP port other apps could reach).
                out.put(XrayConfigBuilder.apiInbound(xrayManager.apiSocketPath))
                continue
            }
            val settings = inbound.optJSONObject("settings") ?: JSONObject().also { inbound.put("settings", it) }
            if (tag == "socks") {
                inbound.put("port", p.socks)
                settings.put("ip", "127.0.0.1")
            }
            inbound.put("listen", "127.0.0.1")   // main inbounds are ALWAYS loopback-only
            out.put(inbound)
        }
        // ObservatoryService is never queried by the app; only RoutingService (balancer bo/bi).
        root.optJSONObject("api")?.put("services", JSONArray().apply { put("RoutingService") })
        if (hotspot != null) {
            out.put(JSONObject().apply {
                put("tag", HotspotInfo.TAG_HTTP)
                put("port", hotspot.httpPort)
                put("listen", hotspot.ip)
                put("protocol", "http")
                put("sniffing", XrayConfigBuilder.sniffing())   // same as the main inbound
                put("settings", JSONObject().apply { put("allowTransparent", false) })
            })
            out.put(JSONObject().apply {
                put("tag", HotspotInfo.TAG_SOCKS)
                put("port", hotspot.socksPort)
                put("listen", hotspot.ip)
                put("protocol", "socks")
                put("sniffing", XrayConfigBuilder.sniffing())
                put("settings", JSONObject().apply {
                    put("auth", "password")
                    put("accounts", JSONArray().apply {
                        put(JSONObject().apply {
                            put("user", hotspot.user)
                            put("pass", hotspot.pass)
                        })
                    })
                    put("udp", true)
                    put("ip", hotspot.ip)
                })
            })
        }
        root.put("inbounds", out)
    }

    /**
     * Inject the per-session SOCKS5/HTTP auth into the LOOPBACK inbounds so no unauthenticated
     * local app can use our proxy to discover the exit IP. hotspot-* inbounds keep their own
     * (stable / no) auth.
     */
    private fun injectProxyAuth(root: JSONObject) {
        val inbounds = root.optJSONArray("inbounds") ?: return
        for (i in 0 until inbounds.length()) {
            val inbound = inbounds.optJSONObject(i) ?: continue
            if (inbound.optString("tag").startsWith("hotspot-")) continue
            val settings = inbound.optJSONObject("settings") ?: JSONObject().also { inbound.put("settings", it) }
            val accounts = JSONArray().apply {
                put(JSONObject().apply {
                    put("user", proxyUser)
                    put("pass", proxyPass)
                })
            }
            when (inbound.optString("protocol")) {
                "socks" -> {
                    settings.put("auth", "password")
                    settings.put("accounts", accounts)
                }
                "http" -> {
                    settings.put("accounts", accounts)
                }
            }
        }
    }

    /** Publish the hotspot endpoint of the running config (call on every → CONNECTED). */
    private fun publishHotspotInfo() {
        _hotspotInfo.value = if (_vpnState.value == VpnState.CONNECTED) configHotspot else null
    }

    /**
     * Custom DNS changed while connected → re-inject into the live config and restart Xray
     * (no API for hot DNS reload). TUN and tun2socks stay as they are.
     */
    @OptIn(FlowPreview::class)
    private fun startDnsObserver() {
        dnsObserverJob?.cancel()
        dnsObserverJob = serviceScope.launch {
            dnsRepository.effective
                .drop(1)          // initial value was applied at connect
                .debounce(800)    // several quick edits on the DNS screen → one restart
                .collect { dns ->
                    opMutex.withLock {
                        currentDns = dns
                        // restartXray() re-runs prepareConfig → re-injects the new currentDns.
                        restartXrayForSettingsLocked("DNS")
                    }
                }
        }
    }

    /**
     * A setting baked into the Xray config changed while connected → restart Xray with the
     * re-prepared config (no API for hot reload). TUN and tun2socks stay. Caller holds opMutex.
     */
    private suspend fun restartXrayForSettingsLocked(what: String) {
        if (_vpnState.value != VpnState.CONNECTED || lastXrayConfig.isEmpty()) return
        Log.i(TAG, "$what settings changed — restarting Xray")
        if (!restartXray()) {
            enterBlackhole("xray restart after $what change failed")
            return
        }
        publishHotspotInfo()
        if (balancerMode) {
            val prev = pinnedTag
            pinnedTag = null   // restart drops the balancer override
            repinAfterRestart(prev, "settings restart")
            connectedServerForTag(pinnedTag)?.let { _connectedServer.value = it }
        }
        // DNS / routing changes are the likeliest way to break (or fix) the apps' path, and Auto
        // may sit on a new pin: re-verify now instead of showing the old verdict for a tick.
        beginAppPathVerification()
        startWatchdog()
    }

    // ── TUN building ───────────────────────────────────────────────────────────

    /**
     * Creates (or recreates) the TUN interface with the current split-tunnel preferences.
     * Calling this while connected rebuilds the interface seamlessly — Android handles
     * the handover when establish() is called again from the same VpnService instance.
     */
    private suspend fun buildTun(): ParcelFileDescriptor? {
        // User's split settings + "Российские приложения без VPN" (stored settings untouched).
        val ruBypass = preferences.ruBypassEnabled.first()
        val (ruUserExcluded, ruUserIncluded) = preferences.ruBypassUserChoice.first()
        val effectiveSplit = SplitTunnelPolicy.resolve(
            splitEnabled = preferences.splitTunnelEnabled.first(),
            mode = preferences.splitTunnelMode.first(),
            userApps = preferences.excludedApps.first(),
            ruBypassEnabled = ruBypass,
            installedRuApps = if (ruBypass) {
                withContext(Dispatchers.IO) { RussianApps.findInstalled(packageManager, packageName) }
            } else emptySet(),
            ruUserExcluded = ruUserExcluded,
            ruUserIncluded = ruUserIncluded,
        )
        val splitEnabled = effectiveSplit.enabled
        val splitMode = effectiveSplit.mode
        // "Selected apps": bypass VPN in EXCLUDE mode, the only apps via VPN in INCLUDE mode.
        val selectedApps = effectiveSplit.apps

        fun newBaseBuilder(): Builder = Builder()
            .setSession("MyAppVPN")
            // Small, rarely-used private subnets: 10.0.0.x/24 collided with common home LANs.
            .addAddress("172.19.0.1", 30)
            .addAddress("fdfe:dcba:9876::1", 126)   // IPv6 — prevents leak outside tunnel
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .setMtu(1500)
            // Placeholder resolver INSIDE the TUN subnet: every :53 query is hijacked to Xray's DNS
            // anyway. NOT 1.1.1.1/8.8.8.8 — Chrome-based browsers see a known DoH provider and
            // auto-upgrade to their own DoH, bypassing our DNS (custom servers, IPv4-only answers);
            // in OpenFlux mode that handed browsers IPv6 addresses the exit can't dial.
            .addDnsServer("172.19.0.2")
            .addDnsServer("fdfe:dcba:9876::2")
            // Follow the system default network; the network callback pins the actual one.
            .setUnderlyingNetworks(null)
            .apply {
                // VPN itself isn't metered — metering is inherited from the underlying network.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setMetered(false)
            }

        var builder = newBaseBuilder()

        // NOTE: VpnService.Builder forbids mixing addAllowedApplication and
        // addDisallowedApplication (UnsupportedOperationException). INCLUDE mode therefore uses
        // ONLY the allow-list; our own package stays outside the tunnel simply by not being in it
        // (prevents the XRay→TUN routing loop just like the disallow does in EXCLUDE mode).
        val includeSelection = selectedApps.filter { it != packageName }
        var allowedCount = 0
        var excludedCount = 0   // other apps disallowed (EXCLUDE list / RU bypass)
        if (splitEnabled && splitMode == AppPreferences.SPLIT_MODE_INCLUDE && includeSelection.isNotEmpty()) {
            includeSelection.forEach { pkg ->
                try {
                    builder.addAllowedApplication(pkg)
                    allowedCount++
                } catch (e: PackageManager.NameNotFoundException) {
                    Log.w(TAG, "Split tunnel (include): package not found — $pkg")
                }
            }
            if (allowedCount > 0) {
                Log.i(TAG, "Split tunnel (include): $allowedCount apps routed via VPN")
            } else {
                // Every selected package is gone → with no allowed apps the builder would route
                // EVERYTHING (incl. our own Xray) into the TUN. Rebuild as full VPN instead.
                Log.w(TAG, "Split tunnel (include): no selected app is installed — falling back to full VPN")
                builder = newBaseBuilder()
            }
        }

        if (allowedCount == 0) {
            if (splitEnabled && splitMode == AppPreferences.SPLIT_MODE_INCLUDE && includeSelection.isEmpty()) {
                Log.w(TAG, "Split tunnel (include): selection is empty — full VPN for all apps")
            }

            // Always exclude our own package to prevent XRay→TUN routing loop
            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: PackageManager.NameNotFoundException) {
                Log.w(TAG, "Could not exclude own package: ${e.message}")
            }

            // EXCLUDE mode: user-selected apps bypass VPN
            if (splitEnabled && splitMode != AppPreferences.SPLIT_MODE_INCLUDE && selectedApps.isNotEmpty()) {
                selectedApps.forEach { pkg ->
                    if (pkg == packageName) return@forEach
                    try {
                        builder.addDisallowedApplication(pkg)
                        excludedCount++
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "Split tunnel: package not found — $pkg")
                    }
                }
                Log.i(TAG, "Split tunnel: excluded $excludedCount apps")
            }
            // INCLUDE list with no installed app → full-VPN fallback: still keep the RU-bypassed
            // apps out of the tunnel.
            if (splitEnabled && splitMode == AppPreferences.SPLIT_MODE_INCLUDE) {
                effectiveSplit.fallbackExcluded.forEach { pkg ->
                    if (pkg == packageName) return@forEach
                    try {
                        builder.addDisallowedApplication(pkg)
                        excludedCount++
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "Split tunnel (fallback): package not found — $pkg")
                    }
                }
                if (excludedCount > 0) Log.i(TAG, "Split tunnel (fallback): $excludedCount Russian apps excluded")
            }
        }

        val fd = builder.establish() ?: return null
        // INCLUDE mode: also restrict the owner check to the routed apps (defence in depth).
        val ownerAllowedAppIds = if (allowedCount > 0) {
            OwnerUidServer.appIdsForPackages(packageManager, includeSelection)
        } else null
        // Only a session where no other app is outside the VPN may conclude "lookup broken"
        // from its own traffic (M3: excluded apps probing tun0 also get INVALID_UID).
        restartOwnerUidServer(
            ownerAllowedAppIds,
            degradeFromTraffic = OwnerCheckPolicy.mayDegradeFromTraffic(
                appsOutsideVpn = allowedCount > 0 || excludedCount > 0,
                ruBypass = ruBypass,
            ),
        )
        return fd
    }

    /**
     * Replaces the socket-owner server for a freshly established TUN (issue #8: apps OUTSIDE the
     * VPN binding to tun0 must not reach the exit). Fail-open: if the socket can't be bound,
     * tun2socks simply runs without -owner-socket.
     */
    private fun restartOwnerUidServer(allowedAppIds: Set<Int>?, degradeFromTraffic: Boolean) {
        ownerUidServer?.stop()
        if (!OwnerCheckPolicy.isOwnerCheckEnabled(Build.VERSION.SDK_INT)) {
            // Android 10: getConnectionOwnerUid returns INVALID_UID for legit sockets on some
            // devices → every TCP flow would be dropped. tun2socks runs without -owner-socket.
            ownerUidServer = null
            liveOwnerServer = null
            liveOwnerOffReason = "api ${Build.VERSION.SDK_INT} < ${OwnerCheckPolicy.MIN_SDK_FOR_OWNER_CHECK}"
            Log.i(TAG, "Owner check: off on API ${Build.VERSION.SDK_INT} (policy)")
            return
        }
        liveOwnerOffReason = null
        val knownBroken = ownerLookupKnownBroken()
        val server = OwnerUidServer(
            this, allowedAppIds,
            degradeFromTraffic = degradeFromTraffic,
            knownBroken = knownBroken,
            onDegradedFromTraffic = ::rememberOwnerLookupBroken,
        )
        if (server.start()) {
            ownerUidServer = server
            liveOwnerServer = server
            Log.i(TAG, "Owner check: on (include-list ${allowedAppIds?.size ?: "off"}, " +
                "degrade=${if (knownBroken) "known-broken" else if (degradeFromTraffic) "from-traffic" else "never"})")
        } else {
            ownerUidServer = null
            liveOwnerServer = null
            Log.w(TAG, "Owner check: OwnerUidServer failed to start — tun2socks runs without it")
        }
    }

    /**
     * getConnectionOwnerUid proved broken on this device + build (a clean full-tunnel session saw
     * mostly INVALID_UID). Keyed by Build.FINGERPRINT: an OS update re-tests.
     */
    private fun ownerLookupKnownBroken(): Boolean = try {
        getSharedPreferences(OWNER_CHECK_PREFS, MODE_PRIVATE)
            .getString(KEY_OWNER_LOOKUP_BROKEN_FP, null) == Build.FINGERPRINT
    } catch (e: Exception) {
        false
    }

    /** Called from an OwnerUidServer thread at most once per session. */
    private fun rememberOwnerLookupBroken() {
        try {
            getSharedPreferences(OWNER_CHECK_PREFS, MODE_PRIVATE).edit()
                .putString(KEY_OWNER_LOOKUP_BROKEN_FP, Build.FINGERPRINT).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Could not remember the owner-lookup verdict: ${e.message}")
        }
    }

    private fun stopOwnerUidServer() {
        ownerUidServer?.stop()
        ownerUidServer = null
        liveOwnerServer = null
        liveOwnerOffReason = null
    }

    // ── Underlying network tracking ────────────────────────────────────────────

    /**
     * Track the default (physical) network while a session exists: our own app is excluded from
     * the TUN, so this callback sees the real Wi-Fi / mobile network. Point the VPN's underlying
     * network at it (correct metering/caps for apps) and flag handovers for the watchdog.
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        // The first onAvailable after registering is the CURRENT network, not a handover —
        // a value left over from the previous session made every connect look like one.
        lastDefaultNetwork = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Our app is outside the TUN, so this should never be a VPN — but a VPN network
                // must never become our underlying network nor count as a handover.
                val caps = try { cm.getNetworkCapabilities(network) } catch (_: Exception) { null }
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    Log.d(TAG, "Default network callback reported a VPN network — ignored")
                    return
                }
                lastDefaultNetwork = network
                try { setUnderlyingNetworks(arrayOf(network)) } catch (e: Exception) {
                    Log.w(TAG, "setUnderlyingNetworks failed: ${e.message}")
                }
                // Only a different Network counts (onAvailable isn't called for capabilities /
                // LinkProperties churn of the same one).
                if (handover.onNetworkAvailable(network.networkHandle, nowMs())) {
                    Log.i(TAG, "Default network changed — handover (now ${transportName(caps)})")
                    networkSwitched = true
                    networkChanges.update { it + 1 }
                    scheduleHandoverRestart()
                }
            }

            override fun onLost(network: Network) {
                if (lastDefaultNetwork == network) {
                    try { setUnderlyingNetworks(null) } catch (_: Exception) {}
                }
                if (handover.onNetworkLost(network.networkHandle, nowMs())) {
                    Log.i(TAG, "Default network lost — waiting for the next one")
                    networkChanges.update { it + 1 }
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "registerDefaultNetworkCallback failed: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        synchronized(handoverLock) { handoverJob?.cancel(); handoverJob = null }
        val cb = networkCallback ?: return
        networkCallback = null
        lastDefaultNetwork = null
        networkSwitched = false
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {}
    }

    // ── Default-network handover ───────────────────────────────────────────────

    private val handoverLock = Any()

    private fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()

    private fun transportName(caps: NetworkCapabilities?): String = when {
        caps == null -> "unknown"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        else -> "other"
    }

    /** Handle of the current physical default network (never the VPN), or null if none. */
    private fun currentNetworkKey(): Long? {
        lastDefaultNetwork?.let { return it.networkHandle }
        return try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return null
            val net = cm.activeNetwork ?: return null
            val vpn = cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            if (vpn) null else net.networkHandle
        } catch (_: Exception) { null }
    }

    /**
     * Debounced, rate-limited restart after a default-network change (see [NetworkHandoverPolicy]).
     * One worker per burst of changes:
     *  - CONNECTING: the connect (holds opMutex) handles it itself — its app-path check gives up
     *    on the change and [applyHandoverLocked] restarts Xray before re-checking; this worker
     *    waits for the connect to finish and then only acts if the connect didn't.
     *  - CONNECTED: preempt the watchdog, restart Xray (OpenFlux: bridge + Xray) under opMutex,
     *    re-pin the same server (it isn't at fault) and re-verify the app path.
     *  - BLOCKED: nothing — the blackhole Xray has no upstream sockets, and every recovery
     *    attempt starts a fresh Xray on the current network.
     */
    private fun scheduleHandoverRestart() = synchronized(handoverLock) {
        if (handoverJob?.isActive == true) return@synchronized   // the running worker re-reads the policy
        handoverJob = serviceScope.launch {
            while (isActive) {
                when (val d = handover.decide(nowMs())) {
                    NetworkHandoverPolicy.Decision.None -> return@launch
                    is NetworkHandoverPolicy.Decision.Wait -> delay(d.ms)
                    NetworkHandoverPolicy.Decision.Restart -> when (_vpnState.value) {
                        VpnState.CONNECTING -> _vpnState.first { it != VpnState.CONNECTING }
                        VpnState.CONNECTED -> {
                            // Probes run outside the lock and would fail on the stale route —
                            // stop the watchdog first (cancellation makes a lock holder release it).
                            watchdogJob?.cancel()
                            val done = opMutex.withLock {
                                if (_vpnState.value != VpnState.CONNECTED || tunFd == null) return@withLock true
                                if (handover.decide(nowMs()) != NetworkHandoverPolicy.Decision.Restart) {
                                    // Someone (a switch) restarted Xray meanwhile, or rate-limited.
                                    resumeMonitoringLocked()
                                    return@withLock handover.decide(nowMs()) == NetworkHandoverPolicy.Decision.None
                                }
                                if (!restartForHandoverLocked()) {
                                    enterBlackhole("xray restart after network change failed")
                                    return@withLock true
                                }
                                beginAppPathVerification()
                                startWatchdog()
                                true
                            }
                            if (done) return@launch
                        }
                        else -> return@launch
                    }
                }
            }
        }
    }

    /**
     * Restart Xray (OpenFlux: bridge + Xray) with the session's config so connections stuck on
     * the old network are dropped; TUN + tun2socks stay. Auto: re-pin the SAME server — the
     * network changed, not the server. Caller holds opMutex. false = the restart failed.
     */
    private suspend fun restartForHandoverLocked(): Boolean {
        val prevPin = pinnedTag
        // Auto: a different network has its own server verdicts — start the walk over (tried
        // cleared). If the old network had already escalated / given up, rebuild the pool for
        // the new one right away instead of restarting the last (dead) slice.
        var freshPool = false
        var rebuilt = false
        if (balancerMode) {
            val hadEscalated = escalation.exhausted || escalation.escalations > 0
            if (escalation.onNetwork(netKey().value)) {
                Log.i(TAG, "Handover to another network — Auto search state reset (tried list cleared)")
                healthOverlay = null
                freshPool = hadEscalated
            }
        }
        Log.i(TAG, "Network handover — restarting ${if (openFluxMode) "OpenFlux bridge + Xray" else "Xray"} " +
            "to drop connections on the old network")
        val ok = if (freshPool) {
            when (rebuildBalancer(refetch = false, tried = emptySet())) {
                RebuildResult.OK -> { rebuilt = true; true }
                RebuildResult.EMPTY -> restartXray()
                RebuildResult.FAILED -> false
            }
        } else if (openFluxMode) {
            if (openFluxManager.captchaUrl.value != null) {
                // A carrier waits for the user's browser check — a bridge restart would lose it.
                // Xray alone (DNS, direct sockets) is cheap; the bridge re-dials its upstream itself.
                restartXray()
            } else {
                recoverOpenFluxLocked().also { if (it) publishHotspotInfo() }
            }
        } else {
            restartXray()
        }
        if (!ok) return false
        if (balancerMode) {
            val samePool = !rebuilt   // a rebuild re-numbers proxy-N
            pinnedTag = null   // restart drops the balancer override
            val repinned = samePool && prevPin != null &&
                (pinBalancer(prevPin) || run { delay(500L); pinBalancer(prevPin) })
            if (repinned) {
                pinnedTag = prevPin
                Log.i(TAG, "Handover: kept the pin on $prevPin")
            } else {
                pinFirst("handover")
            }
            connectedServerForTag(pinnedTag)?.let { _connectedServer.value = it }
        }
        return true
    }

    /**
     * Connect-time (caller holds opMutex): if the default network changed under the running
     * Xray, wait out the debounce / rate limit (bounded) and restart it. Returns null if nothing
     * was needed, true after a restart, false if the restart failed.
     */
    private suspend fun applyHandoverLocked(): Boolean? {
        val deadline = nowMs() + HANDOVER_CONNECT_WAIT_MS
        while (true) {
            when (val d = handover.decide(nowMs())) {
                NetworkHandoverPolicy.Decision.None -> return null
                is NetworkHandoverPolicy.Decision.Wait -> {
                    val left = deadline - nowMs()
                    if (left <= 0) return null
                    delay(minOf(d.ms, left))
                }
                NetworkHandoverPolicy.Decision.Restart -> return restartForHandoverLocked()
            }
        }
    }

    /** Result of a connect-time app-path check that may be cut short by a handover. */
    private sealed class ConnectCheck {
        data class Done(val report: AppPathReport?) : ConnectCheck()
        object Interrupted : ConnectCheck()
    }

    /**
     * [runAppPathCheck], abandoned as soon as the default network changes (its answer would
     * only describe the dying network). A finished check that overlapped a handover window is
     * reported as [ConnectCheck.Interrupted] too.
     */
    private suspend fun runAppPathCheckUnlessHandover(): ConnectCheck {
        val seen = networkChanges.value
        val startedAt = nowMs()
        val result = coroutineScope {
            val probe = async { ConnectCheck.Done(runAppPathCheck()) }
            val change = async { networkChanges.first { it != seen }; ConnectCheck.Interrupted }
            kotlinx.coroutines.selects.select<ConnectCheck> {
                probe.onAwait { it }
                change.onAwait { it }
            }.also { probe.cancel(); change.cancel() }
        }
        if (result is ConnectCheck.Done && result.report != null &&
            AppPathPolicy.isFailure(result.report.result) && handover.unsettledSince(startedAt, nowMs())
        ) return ConnectCheck.Interrupted
        return result
    }

    // ── Split tunnel hot-reload ────────────────────────────────────────────────

    /**
     * Watches DataStore for split-tunnel changes while VPN is connected.
     * On change: rebuilds TUN + restarts tun2socks. XRay keeps running — no server reconnect needed.
     */
    @OptIn(FlowPreview::class)
    private fun startSplitTunnelObserver() {
        splitTunnelObserverJob?.cancel()
        splitTunnelObserverJob = serviceScope.launch {
            combine(
                preferences.splitTunnelEnabled,
                preferences.splitTunnelMode,
                preferences.excludedApps,
                preferences.ruBypassEnabled,
                preferences.ruBypassUserChoice,
            ) { enabled, mode, apps, ruBypass, ruChoice -> listOf(enabled, mode, apps, ruBypass, ruChoice) }
                // Each pref flow re-emits on ANY DataStore write — ignore unrelated keys.
                .distinctUntilChanged()
                .drop(1) // skip the initial emission (already applied at connect)
                // Bulk ops / rapid toggles → rebuild the TUN once after things settle.
                .debounce(600)
                .collect { v ->
                    reconnectTun()
                    // The same toggle routes Russian SITES direct — that part lives in the Xray
                    // config, not in the TUN.
                    val ru = v[3] as Boolean
                    if (ru != ruSitesDirect) opMutex.withLock {
                        ruSitesDirect = ru
                        if (!openFluxMode) restartXrayForSettingsLocked("Russian sites routing")
                    }
                }
        }
    }

    /**
     * Rebuilds TUN and restarts tun2socks with new split-tunnel settings.
     * XRay is NOT touched — the VLESS connection to the server is preserved.
     */
    private suspend fun reconnectTun() = opMutex.withLock { reconnectTunLocked() }

    private suspend fun reconnectTunLocked() {
        if (_vpnState.value != VpnState.CONNECTED || tunFd == null) return
        Log.i(TAG, "Split tunnel settings changed — rebuilding TUN interface")

        // Stop tun2socks that holds the old TUN fd
        tun2SocksManager.stop()

        // Build new TUN (Android replaces the old one automatically)
        val newFd = buildTun()
        if (newFd == null) {
            Log.e(TAG, "Failed to rebuild TUN after split tunnel change")
            enterBlackhole("TUN rebuild failed")
            return
        }

        // The old fd is now invalid — close it and keep the new one
        tunFd?.close()
        tunFd = newFd
        // The fresh interface starts with underlying=null — re-pin the tracked default network.
        lastDefaultNetwork?.let { net ->
            try { setUnderlyingNetworks(arrayOf(net)) } catch (_: Exception) {}
        }

        // Restart tun2socks with the fresh fd
        if (!tun2SocksManager.start(tunFd = newFd.fd, socksPort = currentSocksPort, proxyUser = proxyUser, proxyPass = proxyPass, ownerSocket = ownerUidServer?.name)) {
            Log.e(TAG, "Failed to restart tun2socks after TUN rebuild")
            enterBlackhole("tun2socks restart after TUN rebuild failed")
            return
        }

        Log.i(TAG, "TUN rebuilt — split tunnel settings applied without reconnect")
    }

    // ── App-path check ─────────────────────────────────────────────────────────

    /**
     * One app-path check on the live session (usually well under a second; up to ~7.5 s on
     * timeouts). null = not applicable (OpenFlux,
     * no credentials) or switched off for this session after repeated UNSUPPORTED results.
     * The blocking probe runs detached and is only awaited, so a disconnect cancelling the caller
     * never waits for its sockets to time out.
     */
    private suspend fun runAppPathCheck(): AppPathReport? {
        if (openFluxMode || !appPathTracker.enabled) return null
        val port = currentSocksPort
        val user = proxyUser
        val pass = proxyPass
        if (port <= 0 || user.isEmpty()) return null
        // Russian sites go direct with "Российские приложения без VPN" — a ya.ru probe would then
        // test the phone's own internet, not the tunnel.
        val domains = if (ruSitesDirect) AppPathProbe.NON_RU_DOMAINS else AppPathProbe.DEFAULT_DOMAINS
        val report = serviceScope.async(Dispatchers.IO) { AppPathProbe(port, user, pass).run(domains) }.await()
        lastAppPathReport = report.toString()
        if (report.result == AppPathResult.OK) Log.d(TAG, "App path: $report")
        else Log.w(TAG, "App path: $report")
        return report
    }

    /**
     * Watchdog flavour of [runAppPathCheck]: a failure that overlapped a default-network handover
     * is retried once after the new network settled, and dropped (null = "no verdict") if it
     * overlaps again — never counted against the server.
     */
    private suspend fun runAppPathCheckSettled(): AppPathReport? {
        repeat(2) { attempt ->
            val started = nowMs()
            val r = runAppPathCheck()
            if (r == null || !AppPathPolicy.isFailure(r.result) || !handover.unsettledSince(started, nowMs())) return r
            Log.i(TAG, "App path: failure overlapped a network handover — not counted")
            if (attempt == 0) delay(handover.settleRemainingMs(nowMs()).coerceIn(1_000L, HANDOVER_SETTLE_WAIT_MS))
        }
        return null
    }

    /**
     * Initial connect (state CONNECTING, caller holds opMutex): check the app path and decide via
     * [AppPathPolicy.onConnectCheck] — retry the same server once (Auto skips that on a timeout),
     * in Auto re-pin up to [AppPathPolicy.MAX_CONNECT_ALTERNATIVES] other servers (the next
     * known-good one, else the winner of a fresh side-test search), and finally publish the
     * health the session goes CONNECTED with. Never blocks the connect for good: an unavailable
     * check falls back to the old behaviour (UNKNOWN health, plain "connected").
     *
     * Default-network handover: a check running when the network changes is abandoned, and a
     * failed one that overlapped the handover window doesn't count — Xray is restarted on the
     * new network ([applyHandoverLocked], same pin) and the check runs again. No server is marked
     * failed or re-pinned for it. Returns false only if that restart failed (connect fails).
     *
     * Auto bookkeeping (per network, [healthLedger]): the pin that passes gets recordSuccess +
     * the VERIFIED stamp (the only place a connect stamps it). Failed pins join the session's
     * tried list; they are recorded as failures when another server passed (proof) or when their
     * own check timed out / failed at TCP (the exit carries nothing). A fast DNS-only failure
     * with nothing passing stays unblamed (may be the user's DNS) and seeds the watchdog's
     * episode. Budget: [AppPathPolicy.connectBudgetLeft] — counted alternatives, wall clock only
     * after the first [AppPathPolicy.MIN_CONNECT_ALTERNATIVES].
     */
    private suspend fun verifyAppPathOnConnectLocked(): Boolean {
        appPathTracker.restart(AppPathHealth.CHECKING)
        setHealth(AppPathHealth.CHECKING)
        connectAppPathFailedTags = emptySet()
        var retriedSame = false
        var alternatives = 0
        var handoverRetries = 0
        var checks = 0
        val startedAt = nowMs()
        // Warm-up found no pin → the route that is checked is the balancer's own pick: count it
        // as tried so the first "alternative" isn't the same server again.
        val firstTag = pinnedTag ?: if (balancerMode && !apiDisabled) balancerInfo().second else null
        val tried = LinkedHashSet<String>().apply { firstTag?.let { add(it) } }
        // Tags whose own check proved a server-side failure (timeout / TCP), see the doc above.
        val hardFailed = HashSet<String>()
        while (true) {
            when (applyHandoverLocked()) {
                false -> return false
                true -> {
                    // Fresh Xray on the new network: start the check over on the same server.
                    retriedSame = false
                    appPathTracker.restart(AppPathHealth.CHECKING)
                    setHealth(AppPathHealth.CHECKING)
                }
                null -> Unit
            }
            if (checks > 0 && !AppPathPolicy.connectBudgetLeft(alternatives, nowMs() - startedAt)) {
                Log.w(TAG, "App path: connect check budget used up after $checks checks / $alternatives " +
                    "alternatives — the watchdog continues")
                if (balancerMode) {
                    val failedTags = tried.toSet() - setOfNotNull(pinnedTag)
                    connectAppPathFailedTags = failedTags
                    blameConnectPins(failedTags, hardFailed, proven = false)
                }
                appPathTracker.restart(AppPathHealth.CHECKING)
                setHealth(AppPathHealth.CHECKING)
                verifyAppPathOnWatchdogStart = true
                return true
            }
            val report = when (val check = runAppPathCheckUnlessHandover()) {
                is ConnectCheck.Done -> check.report
                ConnectCheck.Interrupted -> {
                    if (++handoverRetries > HANDOVER_MAX_CONNECT_RETRIES) {
                        // The network keeps changing: go CONNECTED unverified rather than blame
                        // servers; the watchdog re-checks once things settle.
                        Log.w(TAG, "App path: network keeps changing — connecting unverified")
                        setHealth(AppPathHealth.UNKNOWN)
                        return true
                    }
                    Log.i(TAG, "App path check overlapped a network handover — re-checking after it")
                    // Restart pending → the loop top does it (after the debounce). Otherwise give
                    // the new network a moment before the next check.
                    if (handover.decide(nowMs()) == NetworkHandoverPolicy.Decision.None) {
                        delay(handover.settleRemainingMs(nowMs()).coerceIn(500L, HANDOVER_SETTLE_WAIT_MS))
                    }
                    continue
                }
            }
            if (report == null) {
                setHealth(AppPathHealth.UNKNOWN)
                return true
            }
            checks++
            appPathTracker.record(report.result)
            val failed = AppPathPolicy.isFailure(report.result)
            val timedOut = failed && AppPathPolicy.isTimeout(report)
            if (failed && (timedOut || report.result == AppPathResult.TCP_FAIL)) pinnedTag?.let { hardFailed += it }
            val next = if (failed && (retriedSame || timedOut) && balancerMode && !apiDisabled &&
                alternatives < AppPathPolicy.MAX_CONNECT_ALTERNATIVES
            ) {
                // The current pin is out for this session either way (the search must skip it).
                escalation.markTried(tagToServerId(pinnedTag))
                nextConnectAlternativeTag(tried)
            } else null
            val decision = AppPathPolicy.onConnectCheck(
                report.result, autoMode = balancerMode, retriedSame = retriedSame,
                alternativesTried = alternatives, hasAlternative = next != null, timedOut = timedOut,
            )
            when (decision) {
                AppPathPolicy.ConnectDecision.RETRY_SAME_SERVER -> {
                    retriedSame = true
                    delay(1_000L)
                }
                AppPathPolicy.ConnectDecision.TRY_NEXT_SERVER -> {
                    val tag = next!!
                    tried.add(tag)
                    alternatives++
                    if (timedOut) Log.i(TAG, "App path timed out on $pinnedTag — not re-checking it, moving on")
                    if (!pinTag(tag)) {
                        Log.w(TAG, "App path: re-pin to $tag failed")
                        val failedTags = tried.toSet() - tag
                        connectAppPathFailedTags = failedTags
                        blameConnectPins(failedTags, hardFailed, proven = false)
                        setHealth(AppPathHealth.NO_INTERNET)
                        return true
                    }
                    Log.i(TAG, "App path failed — re-pinned to $tag (server=${tagToServerId(tag)})")
                    retriedSame = true   // the resolver is warm now: one check per alternative
                    appPathTracker.restart(AppPathHealth.CHECKING)
                    setHealth(AppPathHealth.CHECKING)
                    delay(1_000L)
                }
                else -> {
                    if (balancerMode) {
                        when (decision) {
                            AppPathPolicy.ConnectDecision.CONNECTED_OK -> {
                                // Another server serves apps → the earlier picks were at fault.
                                blameConnectPins(tried.toSet() - setOfNotNull(pinnedTag), hardFailed, proven = true)
                                onAutoRouteVerified(pinnedTag)
                            }
                            AppPathPolicy.ConnectDecision.CONNECTED_NO_INTERNET -> {
                                connectAppPathFailedTags = tried.toSet()
                                blameConnectPins(tried, hardFailed, proven = false)
                            }
                            else -> Unit
                        }
                    }
                    setHealth(AppPathPolicy.healthFor(decision))
                    return true
                }
            }
        }
    }

    /**
     * Connect-time alternative: the next known-good tag from [pinFirst] first (servers that
     * worked on this network beat a fresh search), then the winner of a side-test search over
     * the untried rest of the pool, then the observatory's pick ([nextAlternativeTag]).
     */
    private suspend fun nextConnectAlternativeTag(tried: Set<String>): String? {
        val holes = blackholeTags()
        firstPinAlternates.firstOrNull { it !in tried && it !in holes }?.let { return it }
        val triedIds = tried.mapNotNullTo(HashSet()) { tagToServerId(it) }
        searchBest("connect alternative", triedIds)?.let { return it }
        return nextAlternativeTag(tried, observatoryOnly = true)
    }

    /**
     * Auto, connect check settled: failed connect pins join the session's tried list; they are
     * recorded as failures on this network when [proven] (another server passed) or their own
     * check failed hard ([hardFailed]: timeout / TCP).
     */
    private suspend fun blameConnectPins(tags: Collection<String>, hardFailed: Set<String>, proven: Boolean) {
        for (t in tags) {
            val id = tagToServerId(t) ?: continue
            escalation.markTried(id)
            if (proven || t in hardFailed) ledgerFailure(id)
        }
    }

    /**
     * Re-pin target without a side test: walks the WHOLE pool minus [tried] (tags) and minus the
     * session's tried servers — the observatory's pick first; blackhole members are skipped.
     * [observatoryOnly]: only the observatory's pick (a search already covered the rest).
     */
    private suspend fun nextAlternativeTag(tried: Set<String>, observatoryOnly: Boolean = false): String? {
        val (_, selects) = balancerInfo()
        val sessionTried = balancerPoolIds.indices
            .filter { balancerPoolIds[it] in escalation.tried }
            .mapTo(HashSet()) { "proxy-$it" }
        return FirstPinPolicy.nextAlternative(
            tried + sessionTried, emptyList(), selects,
            if (observatoryOnly) 0 else balancerPoolIds.size, blackholeTags(),
        )
    }

    /**
     * A new route is live after a hot-switch / re-pin / recovery (already CONNECTED): show
     * "checking…" and let the next watchdog check the app path right away.
     */
    private fun beginAppPathVerification(checkOnWatchdogStart: Boolean = true) {
        if (openFluxMode || !appPathTracker.enabled) {
            setHealth(AppPathHealth.UNKNOWN)
            return
        }
        appPathTracker.restart(AppPathHealth.CHECKING)
        setHealth(appPathTracker.health)
        verifyAppPathOnWatchdogStart = checkOnWatchdogStart
    }

    // ── Watchdog ───────────────────────────────────────────────────────────────

    /**
     * Health monitor. Probes run WITHOUT the lock; every action that touches xray / tun2socks /
     * the pin runs under opMutex and re-checks that this watchdog is still current first (a user
     * switch / disconnect cancels it and may already have changed the session).
     *
     * Auto (balancer): sticky pin, seamless re-pin, full rebuild when the pool is dead.
     * Manual (single server): NO silent failover — the user's pinned server is restarted once with
     * the same config; if it still fails, the kill-switch blocks traffic and recovery keeps retrying
     * that same server.
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        if (openFluxMode) {
            startOpenFluxWatchdog()
            return
        }
        watchdogJob = serviceScope.launch {
            // Still the live watchdog of a CONNECTED session? (checked under the lock before acting)
            fun stillCurrent() = isActive && _vpnState.value == VpnState.CONNECTED

            // Auto: consecutive real TUNNEL failures (Telegram probe / Xray errors) of the pin —
            // drives re-pin and rebuild. App-path-only failures live in [autoEpisode].
            var failStreak = 0
            // Manual: separate HTTP (kill switch) and app-path (restart + warning) tracks.
            val manual = ManualHealthTracker()
            // When to run the app-path check (frequent only while unverified / failing).
            val cadence = AppPathCadence()
            // Auto: "apps' path fails while Telegram works" episode (deferred blame, hold).
            val autoEpisode = AutoAppPathEpisode().apply {
                seed(connectAppPathFailedTags)
                connectAppPathFailedTags = emptySet()
            }
            // Fresh route after a switch / recovery: check the apps' path now (and once more on
            // failure) instead of after the grace period.
            val verifyFirst = verifyAppPathOnWatchdogStart
            verifyAppPathOnWatchdogStart = false
            var startFailing = false
            if (verifyFirst) {
                // After a handover restart: let the new network settle first.
                delay(maxOf(1_500L, handover.settleRemainingMs(nowMs())))
                var r = runAppPathCheckSettled()
                if (r != null && appPathTracker.record(r.result)) {
                    delay(1_500L)
                    r = runAppPathCheckSettled()
                    if (r != null) appPathTracker.record(r.result)
                }
                if (r != null) cadence.onChecked(nowMs(), AppPathPolicy.isFailure(r.result))
                if (stillCurrent()) {
                    setHealth(if (r == null) AppPathHealth.UNKNOWN else appPathTracker.health)
                }
                startFailing = r != null && AppPathPolicy.isFailure(r.result)
            } else if (_appPathHealth.value == AppPathHealth.NO_INTERNET) {
                startFailing = true   // connected with failed app-path checks → act on the next tick
            } else if (_appPathHealth.value == AppPathHealth.OK) {
                cadence.onChecked(nowMs(), failed = false)   // the connect check just passed
            }
            // Jittered grace period (skipped when the route is already known to fail).
            if (!startFailing) delay(30_000L + (Math.random() * 10_000L).toLong())
            var successRecorded = false
            var lastTgProbeAt = 0L   // balancer: timestamp of last Telegram reachability probe
            var holdLogged = false
            // Auto: user "retry" requests already handled by this watchdog.
            var seenRetry = autoRetrySeq.value
            // Auto: the last failover search was cut by its budget with untried servers left —
            // the next tick goes straight on with the search (no re-probing the failed pin).
            var walkOn = false

            /** Auto: one failover step + confirmation of a new pin. false = stop this watchdog. */
            suspend fun failoverStep(): Boolean {
                when (val f = autoFailover({ stillCurrent() })) {
                    Failover.Aborted -> return false
                    Failover.Exhausted -> cadence.enterBackoff()
                    Failover.Searching -> {
                        walkOn = true
                        lastTgProbeAt = 0L
                    }
                    is Failover.Pinned -> {
                        if (f.rebuilt) autoEpisode.reset()
                        Log.i(TAG, "Balancer re-pinned to ${f.tag}${if (f.rebuilt) " (new pool slice)" else ""} — confirming…")
                        // CONFIRM the new pin serves the apps before trusting it.
                        delay(2_000L)
                        val confirmStart = nowMs()
                        val ap = runAppPathCheckSettled()
                        if (ap != null) cadence.onChecked(nowMs(), AppPathPolicy.isFailure(ap.result))
                        val apBad = ap != null && appPathTracker.record(ap.result)
                        if (stillCurrent()) setHealth(if (ap == null) AppPathHealth.UNKNOWN else appPathTracker.health)
                        when {
                            ap?.result == AppPathResult.OK -> {
                                onAutoRouteVerified(f.tag, autoEpisode.onRouteOk(f.tag))
                                failStreak = 0
                                holdLogged = false
                                lastTgProbeAt = System.currentTimeMillis()
                                Log.i(TAG, "Balancer re-pin to ${f.tag}: apps' path works")
                            }
                            apBad && handover.unsettledSince(confirmStart, nowMs()) -> {
                                Log.i(TAG, "Balancer re-pin to ${f.tag}: confirm overlapped a network handover — not counted")
                                lastTgProbeAt = 0L
                            }
                            ap == null -> {
                                // No apps'-path verdict: the tunnel probe decides (no VERIFIED stamp).
                                val ok = withContext(Dispatchers.IO) { isTelegramReachableViaSocks(currentSocksPort) }
                                if (ok) failStreak = 0 else lastTgProbeAt = 0L
                            }
                            else -> {
                                // Still failing: the next (fast) tick judges it and walks on.
                                Log.w(TAG, "Balancer re-pin to ${f.tag}: apps' path still failing")
                                lastTgProbeAt = 0L
                            }
                        }
                    }
                }
                return true
            }
            while (isActive) {
                // Randomized intervals to avoid DPI fingerprinting fixed-cadence health checks
                val jitter = (Math.random() * 15_000L).toLong()
                val fast = startFailing || if (balancerMode) {
                    !escalation.exhausted && (
                        walkOn || failStreak > 0 || (appPathTracker.failStreak > 0 && !autoEpisode.holding) ||
                            appPathTracker.health == AppPathHealth.CHECKING
                        )
                } else {
                    manual.needsFastTick || appPathTracker.health == AppPathHealth.CHECKING
                }
                startFailing = false
                // Sleep until the next tick — or until the user asks Auto to retry right now.
                val userRetry = withTimeoutOrNull(if (fast) 8_000L + jitter else 30_000L + jitter) {
                    autoRetrySeq.first { it != seenRetry }
                } != null
                seenRetry = autoRetrySeq.value
                if (_vpnState.value != VpnState.CONNECTED) break

                // Wi-Fi ↔ mobile handover since the last tick: probes failing around it say
                // nothing about the server — start a fresh failure episode.
                if (networkSwitched) {
                    networkSwitched = false
                    if (failStreak > 0 || manual.httpFailStreak > 0 || manual.appPathFailStreak > 0 || manual.httpRestartUsed) {
                        Log.i(TAG, "Network handover — resetting failure streak")
                    }
                    failStreak = 0
                    manual.reset()
                    autoEpisode.reset()
                    holdLogged = false
                    continue
                }

                // Auto, EXHAUSTED: nothing is searched until the back-off is due, the user asks
                // (retryAuto) or the network changes (handover restart resets the state). The
                // regular checks below still run (slowly): a passing route ends it.
                if (balancerMode && (userRetry || escalation.isRetryDue(System.currentTimeMillis()))) {
                    val why = if (userRetry) "user retry" else "back-off retry"
                    Log.i(TAG, "Auto: $why — starting the server search over (fresh pool, tried list cleared)")
                    escalation.beginRetry()
                    healthOverlay = null
                    autoEpisode.reset()
                    holdLogged = false
                    val ok = opMutex.withLock {
                        if (!stillCurrent()) return@withLock null
                        when (rebuildBalancer(refetch = true, tried = emptySet())) {
                            RebuildResult.FAILED -> {
                                enterBlackhole("balancer rebuild failed")
                                return@withLock false
                            }
                            RebuildResult.EMPTY, RebuildResult.OK -> Unit
                        }
                        pinFirst(why)
                        connectedServerForTag(pinnedTag)?.let { _connectedServer.value = it }
                        beginAppPathVerification(checkOnWatchdogStart = false)
                        true
                    }
                    if (ok != true) break
                    failStreak = 0
                    lastTgProbeAt = 0L   // judge the new route on this very tick
                }

                // XRay process crash → restart the same config (both modes; never switch server)
                if (!xrayManager.isRunning) {
                    if (balancerMode) {
                        Log.w(TAG, "XRay died (balancer) — restarting same config")
                        val restarted = opMutex.withLock {
                            if (!stillCurrent()) return@withLock null
                            if (!restartXray()) {
                                enterBlackhole("balancer xray restart failed")
                                return@withLock false
                            }
                            val prev = pinnedTag
                            pinnedTag = null              // restart drops the override
                            repinAfterRestart(prev, "xray restart")
                            connectedServerForTag(pinnedTag)?.let { _connectedServer.value = it }
                            true
                        }
                        if (restarted != true) break
                        lastTgProbeAt = System.currentTimeMillis()
                        failStreak = 0
                        continue
                    }
                    Log.w(TAG, "XRay died (manual) — restarting the pinned server's config")
                    safeDb("xray-died stats") {
                        configRepository.getSelectedServer()?.let {
                            configRepository.incrementConsecutiveFailure(it.id)
                        }
                    }
                    val restarted = opMutex.withLock {
                        if (!stillCurrent()) return@withLock null
                        if (manual.httpRestartUsed || !restartXray()) {
                            enterBlackhole("manual xray died, restart failed")
                            return@withLock false
                        }
                        true
                    }
                    if (restarted != true) break
                    manual.onRestarted(forHttp = true)
                    continue
                }

                // tun2socks crash → restart it on the existing TUN fd (Xray + TUN stay as-is).
                if (!tun2SocksManager.isRunning) {
                    Log.w(TAG, "tun2socks died while CONNECTED — restarting on existing TUN")
                    val restarted = opMutex.withLock {
                        if (!stillCurrent()) return@withLock null
                        if (tun2SocksManager.isRunning) return@withLock true
                        val fd = tunFd
                        val ok = fd != null && tun2SocksManager.start(
                            tunFd = fd.fd, socksPort = currentSocksPort, proxyUser = proxyUser, proxyPass = proxyPass,
                            ownerSocket = ownerUidServer?.name,
                        )
                        if (!ok) {
                            Log.e(TAG, "tun2socks restart failed")
                            enterBlackhole("tun2socks restart failed")
                        }
                        ok
                    }
                    if (restarted != true) break
                    Log.i(TAG, "tun2socks restarted")
                }

                // If underlying network is gone (Doze / airplane) — skip, not a VPN failure
                if (!isUnderlyingNetworkAvailable()) {
                    Log.d(TAG, "No underlying network (Doze?) — skipping health check")
                    failStreak = 0
                    manual.clearStreaks()
                    continue
                }

                // Probes of this tick that fail around a default-network change say nothing about
                // the server (stale sockets on the old network) — see the handover guards below.
                val tickStart = nowMs()
                // High XRay error rate (pinned-outbound dial/TLS failures, see XrayRouteErrorClassifier)
                // = the tunnel may be broken → probe now; the probe decides (ignored right after a
                // handover: connections dying on the old network log errors).
                val xrayErrorsHigh = xrayManager.errorRate > 10 && !handover.unsettledSince(tickStart, tickStart)

                // The apps' own path (DNS via 172.19.0.2:53 → dns-out, TLS to the answer). Our
                // other probes hand the exit a DOMAIN and would stay green while every app fails
                // on DNS. Every tick only while the route is unverified / failing; once OK every
                // ~5 min ([AppPathCadence]); backed off once a failure is acknowledged.
                val appPathDue = !xrayErrorsHigh &&
                    cadence.isDue(nowMs(), appPathTracker.health, appPathTracker.failStreak)
                val appPath = if (appPathDue) runAppPathCheckSettled() else null
                if (appPath != null) cadence.onChecked(nowMs(), AppPathPolicy.isFailure(appPath.result))
                val appPathFailed = appPath != null && appPathTracker.record(appPath.result)
                if (!stillCurrent()) break
                if (appPath != null) setHealth(appPathTracker.health)

                if (balancerMode) {
                    if (walkOn) {
                        walkOn = false
                        if (!escalation.exhausted) {
                            Log.i(TAG, "Auto: continuing the search (untried servers left in this pool)")
                            if (!failoverStep()) break
                            continue
                        }
                    }
                    // ── STICKY balancer health (pin orchestrator) ──
                    // Re-evaluate only every ~5 min. The route is PINNED (xray api bo), so it never
                    // drifts on ping jitter. The tunnel signal is real Telegram reachability. On a
                    // failure of the pin the app walks on ([autoFailover]): side-test waves over
                    // the untried rest of the pool → pin the winner (seamless, NO Xray restart);
                    // pool used up → rebuild with the next slice (bounded escalations) → EXHAUSTED
                    // with back-off retries. An apps'-path-only failure (Telegram OK) is the
                    // server's unless a strong discriminator says otherwise ([AutoAppPathEpisode]).
                    val now = System.currentTimeMillis()
                    if (!xrayErrorsHigh && !appPathFailed && now - lastTgProbeAt < BALANCER_PROBE_INTERVAL_MS) continue
                    lastTgProbeAt = now

                    var appPathBad = appPathFailed
                    var appPathPassed = appPath?.result == AppPathResult.OK
                    var lastReport = appPath
                    if (appPathBad && !autoEpisode.holding) {
                        // One immediate confirm re-check so a single transient blip doesn't churn.
                        delay(1_500L)
                        val again = runAppPathCheckSettled()
                        if (again != null) cadence.onChecked(nowMs(), AppPathPolicy.isFailure(again.result))
                        appPathBad = again != null && appPathTracker.record(again.result)
                        appPathPassed = again?.result == AppPathResult.OK
                        if (again != null) lastReport = again
                        if (again != null && stillCurrent()) setHealth(appPathTracker.health)
                    }
                    // The tunnel itself (also run when the apps' path failed: it tells a server
                    // problem from an apps-only one). One confirm re-probe against blips.
                    // Xray errors can't be pinned to one outbound (lines carry no tag), so they
                    // only bring this probe forward — the probe itself is the verdict.
                    var tunnelOk = withContext(Dispatchers.IO) { isTelegramReachableViaSocks(currentSocksPort) }
                    if (!tunnelOk) {
                        tunnelOk = withContext(Dispatchers.IO) { isTelegramReachableViaSocks(currentSocksPort) }
                    }
                    if (!stillCurrent()) break
                    if ((!tunnelOk || appPathBad) && handover.unsettledSince(tickStart, nowMs())) {
                        Log.i(TAG, "Balancer: check failed around a network handover — not counted")
                        lastTgProbeAt = 0L   // probe again on the next tick
                        continue
                    }

                    if (tunnelOk && !appPathBad) {
                        failStreak = 0   // pinned route works → stay (sticky)
                        if (appPathPassed) {
                            // VERIFIED / ledger success only after a real apps'-path pass; deferred
                            // (DNS-only) failures of this episode are blamed now.
                            onAutoRouteVerified(pinnedTag, autoEpisode.onRouteOk(pinnedTag))
                            holdLogged = false
                        }
                        if (pinnedTag == null && !apiDisabled && !escalation.exhausted) {
                            // lost pin → re-establish (known-good / search / observatory, never a blackhole)
                            opMutex.withLock {
                                if (stillCurrent() && pinnedTag == null) pinFirst("lost pin")
                            }
                        }
                    } else if (escalation.exhausted) {
                        // Nothing better exists on this network: keep the last route, re-check
                        // slowly, search again when the back-off is due / on retry / new network.
                        cadence.enterBackoff()
                    } else {
                        val failedTag = pinnedTag
                        val failedId = tagToServerId(failedTag)
                        var hold = false
                        if (tunnelOk) {
                            // ── Only the apps' path fails; Telegram works through the same pin ──
                            failStreak = 0
                            // Strong "not the server" discriminator: a neutral endpoint passes too
                            // and the apps fail on DNS. Anything else is the server's failure.
                            val neutralOk = withContext(Dispatchers.IO) { isNeutralReachableViaSocks(currentSocksPort) }
                            val notServer = neutralOk && lastReport?.result == AppPathResult.DNS_FAIL
                            if (!stillCurrent()) break
                            when (autoEpisode.onAppPathOnlyFailure(failedTag, notServer)) {
                                AutoAppPathEpisode.Action.HOLD -> hold = true
                                AutoAppPathEpisode.Action.REPIN -> {
                                    if (!notServer) failedId?.let { ledgerFailure(it) }
                                    Log.w(TAG, "App path failed on $failedTag (Telegram OK, neutral=${if (neutralOk) "ok" else "FAIL"}, " +
                                        "${lastReport?.result}) — ${if (notServer) "DNS-only, blame deferred" else "server failure"}; walking on")
                                }
                            }
                        } else {
                            // ── The tunnel itself failed (Telegram unreachable / Xray errors) ──
                            autoEpisode.reset()
                            holdLogged = false
                            failStreak++
                            Log.w(TAG, "Balancer: pinned route $failedTag failed #$failStreak (appPath=${if (appPathBad) "FAIL" else "ok/n.a."}, " +
                                "xrayErrors=${xrayManager.errorRate}) — walking on")
                            failedId?.let { ledgerFailure(it) }
                        }
                        if (hold) {
                            cadence.enterBackoff()
                            if (!holdLogged) {
                                holdLogged = true
                                Log.w(TAG, "App path fails on DNS on ${autoEpisode.failedTags.size} servers while Telegram and a " +
                                    "neutral endpoint work — not the servers' fault: keeping the pin, warning shown, back-off")
                            }
                        } else {
                            escalation.markTried(failedId)
                            if (!failoverStep()) break
                        }
                    }
                } else {
                    // ── Single-server (manual) mode: probe every tick, never switch server ──
                    // High Xray error rate alone is not a failure: the HTTP probe must fail too.
                    val internetOk = isInternetReachableViaSocks(currentSocksPort)
                    if (xrayErrorsHigh && internetOk) {
                        Log.i(TAG, "XRay errorRate=${xrayManager.errorRate}, but the HTTP probe passes — not counted")
                    }
                    if (!stillCurrent()) break
                    if ((!internetOk || appPathFailed) && handover.unsettledSince(tickStart, nowMs())) {
                        Log.i(TAG, "Health check failed around a network handover — not counted")
                        continue
                    }
                    val appPathVerdict: Boolean? = when {
                        appPathFailed -> true
                        appPath?.result == AppPathResult.OK -> false
                        else -> null
                    }
                    val action = manual.onTick(internetOk, appPathVerdict)
                    if (action != ManualHealthTracker.Action.HEALTHY && action != ManualHealthTracker.Action.NO_VERDICT &&
                        action != ManualHealthTracker.Action.APP_PATH_WARNED
                    ) {
                        Log.w(TAG, "Health check: $action (http=${if (internetOk) "ok" else "FAIL"} #${manual.httpFailStreak}, " +
                            "appPath=${appPath?.result ?: "n/a"} #${manual.appPathFailStreak}, xrayErrors=${xrayManager.errorRate})")
                    }
                    when (action) {
                        ManualHealthTracker.Action.FAILING,
                        ManualHealthTracker.Action.NO_VERDICT,
                        ManualHealthTracker.Action.APP_PATH_WARNED -> Unit
                        ManualHealthTracker.Action.APP_PATH_WARN -> {
                            // Only the apps' path (DNS / TLS to the answer) fails, even after a
                            // restart. Blocking everything wouldn't help: keep the session and
                            // the "no internet through this server" warning — the user decides
                            // (another server / Auto). Re-checked with back-off; a pass clears it.
                            Log.w(TAG, "Manual server: apps' path still failing after restart — warning shown, session kept")
                            cadence.enterBackoff()
                            safeDb("failure stats") {
                                configRepository.getSelectedServer()?.let { ledgerFailure(it.id) }   // per network, not global
                            }
                        }
                        ManualHealthTracker.Action.KILL_SWITCH,
                        ManualHealthTracker.Action.RESTART_HTTP -> {
                            // Stats only — the user's pin is NOT changed.
                            safeDb("failure stats") {
                                configRepository.getSelectedServer()?.let {
                                    configRepository.recordFailure(it.id)
                                    ledgerFailure(it.id)   // per network (a global mark would poison it for other networks)
                                }
                            }
                            if (action == ManualHealthTracker.Action.KILL_SWITCH) {
                                Log.w(TAG, "Manual server still unreachable after restart — kill-switch")
                                opMutex.withLock {
                                    if (stillCurrent()) enterBlackhole("manual server unreachable")
                                }
                                break
                            }
                        }
                        ManualHealthTracker.Action.RESTART_APP_PATH,
                        ManualHealthTracker.Action.HEALTHY -> Unit
                    }
                    if (action == ManualHealthTracker.Action.RESTART_HTTP || action == ManualHealthTracker.Action.RESTART_APP_PATH) {
                        Log.w(TAG, "2 consecutive failures — restarting the pinned server once")
                        val restarted = opMutex.withLock {
                            if (!stillCurrent()) return@withLock null
                            if (!restartXray()) {
                                enterBlackhole("manual xray restart failed")
                                return@withLock false
                            }
                            true
                        }
                        if (restarted != true) break
                        manual.onRestarted(forHttp = action == ManualHealthTracker.Action.RESTART_HTTP)
                        continue
                    }
                    if (action != ManualHealthTracker.Action.HEALTHY) continue

                    safeDb("selected server") { configRepository.getSelectedServer() }?.let { server ->
                        // Mark as verified + reset consecutive failures on first success — the
                        // VERIFIED stamp / ledger success only once the apps' path passed (or the
                        // check is unavailable this session).
                        val appPathVerified = appPathTracker.health == AppPathHealth.OK || !appPathTracker.enabled
                        if (!successRecorded && appPathVerified) {
                            successRecorded = true
                            safeDb("success stats") {
                                configRepository.recordSuccess(server.id)
                                configRepository.markVerified(server.id)
                                configRepository.resetConsecutiveFailures(server.id)
                            }
                            ledgerSuccess(server.id)
                            Log.d(TAG, "Server verified: ${server.name}")
                            // Start background probe to build the verified reserve (manual list)
                            startBackgroundProbe()
                        }

                        // ── Quick speed check: stats only (manual mode never switches) ──
                        val speed = withContext(Dispatchers.IO) {
                            measureQuickSpeedMbps(currentSocksPort)
                        }
                        if (speed > 0f) {
                            safeDb("updateSpeed") { configRepository.updateSpeed(server.id, speed) }
                            Log.d(TAG, "Speed: ${"%.0f".format(speed * 1024)} KB/s")
                        }
                        if (speed in 0.01f..0.09f) {
                            Log.w(TAG, "Throttled? ${"%.0f".format(speed * 1024)} KB/s — staying on the pinned server")
                        }
                    }
                }
            }
        }
    }

    /**
     * OpenFlux (Beta) watchdog: bridge alive (restart on the same port/creds if it died), Xray
     * alive, tun2socks alive, then the generic internet probe through the session SOCKS. Two
     * failed probes → rebuild bridge + Xray once; still failing → kill-switch (recovery keeps
     * rebuilding the chain). No throttling/speed checks, background probe or pool re-verify —
     * there is no server list in this mode. Same locking discipline as [startWatchdog].
     */
    private fun startOpenFluxWatchdog() {
        watchdogJob = serviceScope.launch {
            // A refusal (stop pending) is never "current": no restart / kill-switch over it.
            fun stillCurrent() = isActive && _vpnState.value == VpnState.CONNECTED && openFluxMode &&
                openFluxManager.status.value !in OPENFLUX_REFUSALS

            delay(20_000L + (Math.random() * 10_000L).toLong()) // jittered grace period
            var failStreak = 0
            var restartUsed = false   // one bridge+xray rebuild per failure episode
            while (isActive) {
                val jitter = (Math.random() * 15_000L).toLong()
                delay(if (failStreak == 0) 30_000L + jitter else 8_000L + jitter)
                if (!stillCurrent()) break

                if (networkSwitched) {
                    networkSwitched = false
                    if (failStreak > 0 || restartUsed) Log.i(TAG, "Network handover — resetting failure streak")
                    failStreak = 0
                    restartUsed = false
                    continue
                }

                // Bridge died → restart it on the same port/credentials (Xray keeps dialing it).
                if (!openFluxManager.isRunning) {
                    Log.w(TAG, "OpenFlux bridge died — restarting")
                    val ok = opMutex.withLock {
                        if (!stillCurrent()) return@withLock null
                        if (openFluxManager.isRunning) return@withLock true
                        if (startOpenFluxBridge()) return@withLock true
                        // Port taken meanwhile? Full chain rebuild moves the bridge to a fresh port.
                        if (recoverOpenFluxLocked()) {
                            publishHotspotInfo()
                            return@withLock true
                        }
                        enterBlackhole("openflux bridge restart failed")
                        false
                    }
                    if (ok != true) break
                }

                // Xray crash → restart the same chain config.
                if (!xrayManager.isRunning) {
                    Log.w(TAG, "XRay died (OpenFlux) — restarting the chain config")
                    val ok = opMutex.withLock {
                        if (!stillCurrent()) return@withLock null
                        if (restartUsed || !restartXray()) {
                            enterBlackhole("openflux xray died, restart failed")
                            return@withLock false
                        }
                        true
                    }
                    if (ok != true) break
                    restartUsed = true
                    failStreak = 0
                    continue
                }

                // tun2socks crash → restart it on the existing TUN fd.
                if (!tun2SocksManager.isRunning) {
                    Log.w(TAG, "tun2socks died while CONNECTED (OpenFlux) — restarting on existing TUN")
                    val ok = opMutex.withLock {
                        if (!stillCurrent()) return@withLock null
                        if (ensureTun2SocksLocked()) return@withLock true
                        enterBlackhole("tun2socks restart failed")
                        false
                    }
                    if (ok != true) break
                }

                if (!isUnderlyingNetworkAvailable()) {
                    Log.d(TAG, "No underlying network (Doze?) — skipping health check")
                    failStreak = 0
                    continue
                }

                // Exit refused us (busy / expired / ended / quota / noclient / badtoken): the
                // session is being stopped by stopOnOpenFluxRefusal — never restart/blackhole.
                val bridgeState = openFluxManager.status.value
                if (bridgeState in OPENFLUX_REFUSALS) {
                    Log.i(TAG, "OpenFlux exit reports '$bridgeState' — session stop pending")
                    break
                }

                // A carrier waits for the user's browser check: a restart would only lose it.
                if (openFluxManager.captchaUrl.value != null) {
                    Log.i(TAG, "OpenFlux carrier waits for a browser check — skipping health check")
                    failStreak = 0
                    continue
                }

                // Carrier channels say "error" when the carrier stays disconnected for a minute:
                // a failed check without probing (→ the usual one-shot restart, then kill-switch).
                val tickStart = nowMs()
                val internetOk = if (bridgeState == "error" && openFlux?.direct == false) {
                    false
                } else withContext(Dispatchers.IO) { isInternetReachableViaSocks(currentSocksPort) }
                if (!stillCurrent()) break
                if (internetOk) {
                    failStreak = 0
                    restartUsed = false
                    continue
                }
                if (handover.unsettledSince(tickStart, nowMs())) {
                    Log.i(TAG, "OpenFlux health check failed around a network handover — not counted")
                    continue
                }

                failStreak++
                Log.w(TAG, "OpenFlux health check failed #$failStreak")
                if (failStreak < 2) continue
                if (restartUsed) {
                    Log.w(TAG, "OpenFlux still unreachable after restart — kill-switch")
                    opMutex.withLock {
                        if (stillCurrent()) enterBlackhole("openflux unreachable")
                    }
                    break
                }
                Log.w(TAG, "2 consecutive failures — restarting OpenFlux bridge + Xray once")
                val ok = opMutex.withLock {
                    if (!stillCurrent()) return@withLock null
                    if (!recoverOpenFluxLocked()) {
                        enterBlackhole("openflux chain restart failed")
                        return@withLock false
                    }
                    publishHotspotInfo()   // prepareConfig re-resolved the hotspot IP
                    true
                }
                if (ok != true) break
                restartUsed = true
                failStreak = 0
            }
        }
    }

    // ── 24h working-pool re-verify ───────────────────────────────────────────────

    /**
     * Periodically re-tests servers in the "Рабочt за 24ч" pool (verified within 24h) that aren't
     * the currently-pinned one, and clears the stamp of any that went dead — so the manual-fallback
     * list stays trustworthy. Uses the single-server micro-test (real reachability) on a spare port.
     */
    private fun startWorkingPoolReverify() {
        poolReverifyJob?.cancel()
        poolReverifyJob = null
        if (openFluxMode) return   // no server pool in OpenFlux mode
        poolReverifyJob = serviceScope.launch {
            while (isActive && _vpnState.value == VpnState.CONNECTED) {
                delay(10 * 60_000L)   // every ~10 min
                if (_vpnState.value != VpnState.CONNECTED) break
                val cutoff = System.currentTimeMillis() - 24 * 60 * 60_000L
                val pinnedId = tagToServerId(pinnedTag)
                val pool = (safeDb("servers") { configRepository.servers.first() } ?: emptyList())
                    .filter { it.verifiedAt > cutoff && it.id != pinnedId }
                    .sortedBy { it.verifiedAt }   // oldest stamp first (most likely stale)
                    .take(5)
                for (s in pool) {
                    if (!isActive || _vpnState.value != VpnState.CONNECTED) break
                    delay(20_000L)   // slow pace — don't drain battery/data
                    val testStart = nowMs()
                    val ok = withContext(Dispatchers.IO) { xrayMicroTest.test(s).success }
                    if (!ok && handover.unsettledSince(testStart, nowMs())) {
                        Log.i(TAG, "Pool re-verify: ${s.name} test overlapped a network handover — not counted")
                    } else if (!ok) {
                        // Per network: failing from HERE doesn't make it dead everywhere.
                        ledgerFailure(s.id)
                        Log.i(TAG, "Pool re-verify: ${s.name} not working on this network — recorded")
                    }
                }
            }
        }
    }

    // ── Background Probe ──────────────────────────────────────────────────────

    /**
     * Runs in background while VPN is connected.
     * Tests HANDSHAKE_OK servers that didn't make it to Stage 3 during initial validation.
     * Each micro-test uses its own random loopback port + credentials (see XrayMicroTest).
     * Verified servers are saved to DB — available for watchdog failover.
     */
    private fun startBackgroundProbe() {
        backgroundProbeJob?.cancel()
        backgroundProbeJob = null
        if (openFluxMode) return   // no server list to probe in OpenFlux mode
        backgroundProbeJob = serviceScope.launch {
            delay(60_000L) // wait 1 min after connection stabilizes
            val currentId = safeDb("selected server") { configRepository.getSelectedServer() }?.id ?: return@launch

            // Get HANDSHAKE_OK servers that aren't already VERIFIED
            val candidates = (safeDb("servers") { configRepository.servers.first() } ?: emptyList())
                .filter {
                    it.id != currentId &&
                    it.handshakeOk &&
                    it.validationState != "VERIFIED" &&
                    it.country != "Russia" // respect geo preference
                }
                .sortedBy { it.medianLatencyMs.let { ms -> if (ms <= 0) Int.MAX_VALUE else ms } }
                .take(20)

            if (candidates.isEmpty()) {
                Log.d(TAG, "Background probe: no candidates")
                return@launch
            }

            Log.i(TAG, "Background probe: testing ${candidates.size} servers")
            var verified = 0
            for (server in candidates) {
                if (!isActive || _vpnState.value != VpnState.CONNECTED) break
                // Slow pace: 1 test every 30s to avoid draining battery/data
                delay(30_000L)
                val result = xrayMicroTest.test(server)   // own random port + credentials
                if (result.success) {
                    safeDb("markVerified") { configRepository.markVerified(server.id) }
                    verified++
                    Log.i(TAG, "Background verified: ${server.name} (${server.country})")
                }
                if (verified >= 5) break // enough reserves
            }
            Log.i(TAG, "Background probe done: $verified new verified servers")
        }
    }

    /**
     * Run a DB/repository call from a background loop: a DB error is logged and yields null
     * instead of killing the watchdog / probe loop. Cancellation is rethrown.
     */
    private suspend fun <T> safeDb(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "DB call failed ($what): ${e.message}")
        null
    }

    /**
     * Uncaught exception in a service coroutine (CoroutineExceptionHandler of [serviceScope]).
     * Never crash the process: log, and if a session is live engage the kill-switch (under the
     * lock, from a fresh coroutine) so traffic stays blocked instead of leaking.
     */
    private fun onUncaughtCoroutineError(e: Throwable) {
        Log.e(TAG, "Uncaught coroutine error: ${e.javaClass.simpleName}: ${e.message}", e)
        val st = _vpnState.value
        // CONNECTING is owned by connect()/switch code, which handles its own failures.
        if (st != VpnState.CONNECTED && st != VpnState.BLOCKED) return
        // Re-entrancy guard: if the blackhole itself throws deterministically, the handler would
        // relaunch it forever (one Xray start per round). Engage at most once per 30 s; a repeat
        // failure within that window tears the session down instead.
        val now = System.currentTimeMillis()
        val repeat = now - lastUncaughtBlackholeAt < 30_000L
        lastUncaughtBlackholeAt = now
        try {
            serviceScope.launch {
                opMutex.withLock {
                    val cur = _vpnState.value
                    if (cur != VpnState.CONNECTED && cur != VpnState.BLOCKED) return@withLock
                    if (repeat) {
                        Log.e(TAG, "Repeated uncaught errors — stopping the session")
                        failSession()
                        return@withLock
                    }
                    try {
                        enterBlackhole("uncaught error: ${e.javaClass.simpleName}")
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e2: Exception) {
                        Log.e(TAG, "Blackhole failed after uncaught error: ${e2.message}")
                        failSession()
                    }
                }
            }
        } catch (_: Exception) { /* scope already cancelled (onDestroy) */ }
    }

    /**
     * Returns true if the physical network (WiFi / mobile) is available.
     * Returns false during Doze mode or airplane mode — callers should skip VPN health checks.
     */
    private fun isUnderlyingNetworkAvailable(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Standard connectivity check endpoints — look like normal Android/Chrome traffic to DPI.
     * Randomly rotated to avoid a fixed request pattern.
     */
    private val HEALTH_CHECK_URLS = listOf(
        "https://www.google.com/generate_204",              // Android default captive portal check
        "https://cp.cloudflare.com/",                       // Cloudflare connectivity
        "https://connectivitycheck.gstatic.com/generate_204", // Google captive portal
        "https://www.gstatic.com/generate_204",             // Google static
        "https://t.me/",                                    // Telegram — also validates RU-blocking bypass
    )

    /**
     * Checks internet reachability through the VLESS tunnel.
     * Uses standard connectivity check endpoints (indistinguishable from normal Android traffic).
     * Randomly picks 2 from the pool to avoid a fixed pattern.
     */
    private fun isInternetReachableViaSocks(port: Int): Boolean {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        val urls = HEALTH_CHECK_URLS.shuffled().take(2)
        for (url in urls) {
            try {
                val conn = java.net.URL(url)
                    .openConnection(proxy) as java.net.HttpURLConnection
                conn.connectTimeout = 5_000
                conn.readTimeout    = 5_000
                conn.requestMethod  = "HEAD"
                conn.instanceFollowRedirects = true
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..399) return true
            } catch (_: Exception) { /* try next URL */ }
        }
        return false
    }

    /**
     * Auto's "not the server's fault" discriminator: a neutral generate_204 endpoint (no
     * Telegram, no RU-blocklist name) answers through the session SOCKS. Exit-resolved names, so
     * it says the exit carries traffic even when the apps' DNS path fails.
     */
    private fun isNeutralReachableViaSocks(port: Int): Boolean {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        val urls = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204").shuffled()
        for (url in urls) {
            try {
                val conn = java.net.URL(url).openConnection(proxy) as java.net.HttpURLConnection
                conn.connectTimeout = 5_000
                conn.readTimeout = 5_000
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) return true
            } catch (_: Exception) { /* try the next one */ }
        }
        return false
    }

    /**
     * Poll Telegram reachability until success or timeout (balancer warm-up).
     * Returns true as soon as Telegram responds through the tunnel.
     */
    private suspend fun awaitTelegramReachable(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (_vpnState.value != VpnState.CONNECTING) return false
            if (withContext(Dispatchers.IO) { isTelegramReachableViaSocks(currentSocksPort) }) return true
            delay(1_500L)
        }
        return false
    }

    /**
     * Full Telegram-API probe through the tunnel: GET https://api.telegram.org/ and READ THE WHOLE
     * RESPONSE BODY (not just the status line) within [timeoutMs]. Returns elapsed ms on success, or
     * -1 on timeout/error. Reading the body to completion is what catches a "mega slow" proxy: it
     * may return headers instantly but then crawl — such a route won't finish the read in budget (or
     * will, but slowly → caller can reject by elapsed time).
     */
    private fun probeTelegramElapsedMs(port: Int, timeoutMs: Int = TELEGRAM_PROBE_TIMEOUT_MS): Int {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        return try {
            val start = System.currentTimeMillis()
            val conn = java.net.URL("https://api.telegram.org/")
                .openConnection(proxy) as java.net.HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            val code = conn.responseCode
            // Drain the body fully within the budget (404 body is in errorStream).
            (runCatching { conn.inputStream }.getOrNull() ?: conn.errorStream)?.use { it.readBytes() }
            conn.disconnect()
            if (code > 0) (System.currentTimeMillis() - start).toInt() else -1
        } catch (_: Exception) {
            -1
        }
    }

    /** Reachable = a full Telegram response arrived within the budget. */
    private fun isTelegramReachableViaSocks(port: Int): Boolean = probeTelegramElapsedMs(port) >= 0

    /**
     * Quick speed probe: downloads 30-70 KB through the tunnel (randomized to avoid DPI fingerprinting).
     * Used by watchdog to detect DPI throttling.
     */
    private fun measureQuickSpeedMbps(socksPort: Int): Float = try {
        val downloadBytes = 30_000 + (Math.random() * 40_000).toInt() // 30-70 KB
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        val conn = java.net.URL("https://speed.cloudflare.com/__down?bytes=$downloadBytes")
            .openConnection(proxy) as java.net.HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout    = 8_000
        conn.instanceFollowRedirects = true
        conn.connect()
        val start = System.currentTimeMillis()
        var bytes = 0L
        val buf = ByteArray(4096)
        conn.inputStream.use { stream ->
            var read: Int
            while (stream.read(buf).also { read = it } != -1) bytes += read
        }
        conn.disconnect()
        val elapsed = (System.currentTimeMillis() - start) / 1000.0
        if (elapsed > 0 && bytes > 5_000) (bytes / elapsed / (1024.0 * 1024.0)).toFloat() else 0f
    } catch (e: Exception) {
        Log.d(TAG, "Quick speed test failed: ${e.message}")
        0f
    }

    // ── Balancer control API (xray api bo/bi) ───────────────────────────────────
    // bo/bi confirmed working on the bundled Xray 26.2.6 (over the old loopback TCP API):
    //   bo --server=unix://<apiSocket> -b balancer <proxy-N>    → seamless override (no restart)
    //   bi --server=unix://<apiSocket> balancer                 → text with "Selecting Override" + "Selects"
    // The API listens on a Unix socket in the app-private files dir (not a loopback port), so
    // other apps on the phone can't drive RoutingService (AddRule → "direct", override, …).

    private fun apiServerArg() = xrayManager.apiServerArg

    /**
     * Reads `xray api bi`. Returns (overrideTag, selectsTag): the current override target and the
     * balancer's own best-alive pick (leastLoad "Selects"). Either may be null.
     */
    private suspend fun balancerInfo(): Pair<String?, String?> {
        val out = xrayManager.xrayApi("bi", apiServerArg(), "balancer") ?: return null to null
        var section = ""
        var override: String? = null
        var selects: String? = null
        for (line in out.lines()) {
            val t = line.trim()
            when {
                t.startsWith("- Selecting Override") -> section = "override"
                t.startsWith("- Selects") -> section = "selects"
                else -> Regex("proxy-\\d+").find(t)?.value?.let { tag ->
                    when (section) {
                        "override" -> if (override == null) override = tag
                        "selects" -> if (selects == null) selects = tag
                    }
                }
            }
        }
        return override to selects
    }

    /** Pin the balancer to a proxy tag via `bo` (seamless, no restart). Empty output = success. */
    private suspend fun pinBalancer(tag: String): Boolean {
        val res = xrayManager.xrayApi("bo", apiServerArg(), "-b", "balancer", tag) ?: return false
        return !(res.contains("error", true) || res.contains("not defined") || res.contains("usage:"))
    }

    /** Map a proxy-N tag → real server id via the ordered pool (index == N). */
    private fun tagToServerId(tag: String?): String? {
        val idx = tag?.removePrefix("proxy-")?.toIntOrNull() ?: return null
        return balancerPoolIds.getOrNull(idx)
    }

    /** Connected-server UI model for a pinned tag (real flag/country), or null. */
    private suspend fun connectedServerForTag(tag: String?): ServerProfile? {
        val id = tagToServerId(tag) ?: return null
        return safeDb("servers") { configRepository.servers.first() }?.firstOrNull { it.id == id }
    }

    // ── Auto: health publishing, per-network ledger, blackholes ─────────────────

    /**
     * Publish the app-path health; an Auto search state ([healthOverlay]: SEARCHING / EXHAUSTED)
     * stays on top of it unless the apps' path is OK.
     */
    private fun setHealth(h: AppPathHealth) {
        val o = healthOverlay
        _appPathHealth.value = if (o != null && h != AppPathHealth.OK) o else h
    }

    /** No session / new route type: plain UNKNOWN, search state dropped. */
    private fun clearHealth() {
        healthOverlay = null
        _appPathHealth.value = AppPathHealth.UNKNOWN
    }

    private fun publishSearching(tried: Int, total: Int) {
        if (healthOverlay is AppPathHealth.EXHAUSTED) return
        val s = AppPathHealth.SEARCHING(tried, maxOf(total, tried))
        healthOverlay = s
        _appPathHealth.value = s
    }

    private fun endSearching() {
        if (healthOverlay is AppPathHealth.SEARCHING) {
            healthOverlay = null
            _appPathHealth.value = appPathTracker.health
        }
    }

    /** New Auto session / switch to Auto: fresh search state for the current network. */
    private fun resetAutoSearchState() {
        escalation = AutoEscalation().apply { onNetwork(netKey().value) }
        healthOverlay = null
        firstPinAlternates = emptyList()
    }

    private fun netKey(): NetworkKey = try {
        networkKeyProvider.current()
    } catch (e: Exception) {
        NetworkKey("unknown")
    }

    private suspend fun ledgerSuccess(serverId: String, net: NetworkKey = netKey()) {
        safeDb("ledger success") { healthLedger.recordSuccess(net, serverId) }
    }

    private suspend fun ledgerFailure(serverId: String, net: NetworkKey = netKey()) {
        safeDb("ledger failure") { healthLedger.recordFailure(net, serverId) }
    }

    @Volatile private var blackholeCacheFor: String? = null
    @Volatile private var blackholeCache: Set<String> = emptySet()

    /**
     * Pool members of the running config that are blackholes (pre-flight quarantine / outbound
     * guard: `protocol == "blackhole"` under a proxy-N tag). Never pinned, never "alternatives".
     */
    private fun blackholeTags(): Set<String> {
        val cfg = lastXrayConfig
        if (cfg !== blackholeCacheFor) {
            blackholeCache = XrayConfigBuilder.blackholeMemberTags(cfg)
            blackholeCacheFor = cfg
        }
        return blackholeCache
    }

    /**
     * Auto: [tag] passed the apps' path — the ONLY place Auto earns a VERIFIED stamp and a
     * ledger success on this network. [blame] = earlier pins of the episode proven at fault.
     * Ends EXHAUSTED / escalation.
     */
    private suspend fun onAutoRouteVerified(tag: String?, blame: List<String> = emptyList()) {
        val net = netKey()
        for (t in blame) {
            val id = tagToServerId(t) ?: continue
            escalation.markTried(id)
            ledgerFailure(id, net)
        }
        // The apps' path works: the search state ends even when the route has no known pin
        // (API disabled / observatory routing), else EXHAUSTED would stick on a working tunnel.
        escalation.onSuccess()
        if (healthOverlay != null) {
            healthOverlay = null
            setHealth(appPathTracker.health)
        }
        val id = tagToServerId(tag) ?: return
        ledgerSuccess(id, net)
        safeDb("markVerified") { configRepository.markVerified(id) }
    }

    // ── Auto: pinning and searching ─────────────────────────────────────────────

    /** `bo` [tag] (one short retry: Xray may have just restarted) and make it the session's pin. */
    private suspend fun pinTag(tag: String): Boolean {
        if (tag in blackholeTags()) return false
        if (!(pinBalancer(tag) || run { delay(300L); pinBalancer(tag) })) return false
        pinnedTag = tag
        connectedServerForTag(tag)?.let { _connectedServer.value = it }
        return true
    }

    /** After a same-config Xray restart: keep [prev] (same pool, same server), else [pinFirst]. */
    private suspend fun repinAfterRestart(prev: String?, why: String) {
        if (prev != null && pinTag(prev)) {
            Log.i(TAG, "$why: kept the pin on $prev")
            return
        }
        pinFirst(why)
    }

    /** Known-good tags [pinFirst] did not pin — tried first as connect-time alternatives. */
    private var firstPinAlternates: List<String> = emptyList()

    /**
     * Auto first pin (connect, switch to Auto, rebuild, recovery, lost pin) — see [FirstPinPolicy]:
     *  1. a server that passed the apps' path on THIS network recently (ledger) → `bo` at once,
     *     NO test and NO new stamp: the app-path check that follows is the verdict, and when it
     *     fails the walk continues (next known-good, then searches) — it never stops there;
     *  2. none → rolling side-test waves ([searchBest]), first success pinned;
     *  3. nothing → the observatory's pick if it isn't a blackhole / tried.
     * Caller holds opMutex (or owns the session exclusively).
     */
    private suspend fun pinFirst(why: String) {
        firstPinAlternates = emptyList()
        if (apiDisabled || balancerPoolIds.isEmpty()) return
        val t0 = nowMs()
        val holes = blackholeTags()
        val recent = safeDb("ledger") {
            healthLedger.recentSuccesses(netKey(), FirstPinPolicy.KNOWN_GOOD_WITHIN_MS)
        } ?: emptyList()
        val known = FirstPinPolicy.knownGood(balancerPoolIds, recent, holes, escalation.tried)
        known.firstOrNull()?.let { first ->
            val tag = "proxy-$first"
            if (pinTag(tag)) {
                firstPinAlternates = known.drop(1).map { "proxy-$it" }
                Log.i(TAG, "First pin ($why): KNOWN-GOOD $tag (worked on this network, server=${balancerPoolIds[first]}) " +
                    "in ${nowMs() - t0} ms — app-path check decides (${firstPinAlternates.size} more known-good)")
                return
            }
            Log.w(TAG, "First pin ($why): pin to known-good $tag failed — searching instead")
        }
        val found = searchBest(why)
        if (found != null && pinTag(found)) {
            Log.i(TAG, "First pin ($why): $found won the side-test search (server=${tagToServerId(found)}) in ${nowMs() - t0} ms")
            return
        }
        val sel = nextAlternativeTag(emptySet(), observatoryOnly = true)
        if (sel != null && pinTag(sel)) {
            Log.i(TAG, "First pin ($why): observatory pick $sel (no side test passed)")
        } else {
            Log.i(TAG, "First pin ($why): no pin after ${nowMs() - t0} ms — the balancer routes, the app-path check decides")
        }
    }

    private data class SearchOutcome(val tag: String?, val candidates: Int)

    private suspend fun searchBest(why: String, extraExcludeIds: Set<String> = emptySet()): String? =
        search(why, extraExcludeIds).tag

    /**
     * Rolling side-test waves over the untried rest of the pool, in pool order
     * ([FirstPinPolicy.searchOrder] / [FirstPinPolicy.firstSuccessRolling]): ≤
     * [FirstPinPolicy.SEARCH_CONCURRENCY] at once, ≤ [FirstPinPolicy.PROBE_TIMEOUT_MS] each,
     * ≤ [FirstPinPolicy.SEARCH_BUDGET_MS] in all; the UI shows SEARCHING(tried, total). Every
     * finished loser joins the session's tried list; when someone won (so this network works),
     * losers with a server verdict are also recorded as failures in the ledger. Does NOT pin.
     * [SearchOutcome.candidates] = 0 → nothing untried left in this pool (slice exhausted).
     */
    private suspend fun search(why: String, extraExcludeIds: Set<String> = emptySet()): SearchOutcome {
        if (apiDisabled || balancerPoolIds.isEmpty()) return SearchOutcome(null, 0)
        val pool = balancerPoolIds
        val byId = (safeDb("servers") { configRepository.servers.first() } ?: emptyList()).associateBy { it.id }
        val holes = blackholeTags()
        val order = FirstPinPolicy.searchOrder(pool, byId.keys, escalation.tried + extraExcludeIds, holes)
        if (order.isEmpty()) return SearchOutcome(null, 0)
        val net = netKey()
        val total = pool.size - holes.size
        val base = escalation.tried.size
        val t0 = nowMs()
        publishSearching(base, total)
        val losers = java.util.Collections.synchronizedList(ArrayList<MicroTestResult>())
        val winner = try {
            FirstPinPolicy.firstSuccessRolling(
                order.mapNotNull { byId[pool[it]] },
                FirstPinPolicy.SEARCH_CONCURRENCY,
                FirstPinPolicy.SEARCH_BUDGET_MS,
                onFinished = { _, done -> publishSearching(base + done, total) },
            ) { s ->
                val r = xrayMicroTest.quickProbe(s, FirstPinPolicy.PROBE_TIMEOUT_MS, FirstPinPolicy.PORT_WAIT_MS)
                if (r.success) r else { losers += r; null }
            }
        } finally {
            endSearching()
        }
        val failed = synchronized(losers) { losers.toList() }
        escalation.markTried(failed.map { it.serverId })
        if (winner != null) {
            failed.filter { it.isServerVerdict }.forEach { ledgerFailure(it.serverId, net) }
        }
        val idx = winner?.let { pool.indexOf(it.serverId) } ?: -1
        val reasons = failed.groupingBy { it.errorReason?.substringBefore(':')?.take(32) ?: "?" }.eachCount()
        Log.i(TAG, "Search ($why): ${order.size} candidates, ${failed.size} failed $reasons, " +
            (if (idx >= 0) "winner proxy-$idx (${winner?.latencyMs} ms)" else "no winner") + " in ${nowMs() - t0} ms")
        return SearchOutcome(if (idx >= 0) "proxy-$idx" else null, order.size)
    }

    /** Outcome of [autoFailover]. */
    private sealed class Failover {
        /** Re-pinned to [tag] (to be confirmed); [rebuilt] = on a new pool slice. */
        data class Pinned(val tag: String, val rebuilt: Boolean) : Failover()
        /** Nothing passed yet but untried members remain: keep walking on the next tick. */
        object Searching : Failover()
        /** Every escalation used up on this network: EXHAUSTED published, back-off running. */
        object Exhausted : Failover()
        /** The session changed (switch / disconnect / kill switch) — stop. */
        object Aborted : Failover()
    }

    /**
     * Auto failover after the current pin failed (already in the tried list): search the
     * untried rest of the pool → pin the winner (else the observatory's untried pick). Nothing
     * untried left → escalate: rebuild with the next pool slice (`getBalancerPool(…, net,
     * tried)`) up to [AutoEscalation.MAX_ESCALATIONS] times, then EXHAUSTED with back-off.
     * Searches run outside opMutex; pins / rebuilds under it after [stillCurrent].
     */
    private suspend fun autoFailover(stillCurrent: () -> Boolean, rebuilt: Boolean = false): Failover {
        val outcome = search("failover")
        if (!stillCurrent()) return Failover.Aborted
        val target = outcome.tag ?: nextAlternativeTag(setOfNotNull(pinnedTag), observatoryOnly = true)
        if (target != null) {
            val ok = opMutex.withLock {
                if (!stillCurrent()) return@withLock null
                if (pinTag(target)) {
                    beginAppPathVerification(checkOnWatchdogStart = false)   // confirmed by the caller
                    true
                } else false
            } ?: return Failover.Aborted
            if (ok) return Failover.Pinned(target, rebuilt)
        }
        if (outcome.candidates > 0) return Failover.Searching
        return when (val d = escalation.onSliceExhausted(System.currentTimeMillis())) {
            is AutoEscalation.Decision.Escalate -> {
                Log.w(TAG, "Auto: no working server in this pool (${escalation.tried.size} tried on this network) — " +
                    "escalation ${d.n}/${AutoEscalation.MAX_ESCALATIONS}: rebuilding with the next slice")
                val r = opMutex.withLock {
                    if (!stillCurrent()) return@withLock null
                    rebuildBalancer(refetch = d.n == 1, tried = escalation.tried).also {
                        if (it == RebuildResult.FAILED) enterBlackhole("balancer rebuild failed")
                    }
                } ?: return Failover.Aborted
                when (r) {
                    RebuildResult.FAILED -> Failover.Aborted
                    RebuildResult.EMPTY -> {
                        Log.w(TAG, "Auto: the next slice is empty (every server tried on this network)")
                        autoFailover(stillCurrent, rebuilt)
                    }
                    RebuildResult.OK -> autoFailover(stillCurrent, rebuilt = true)
                }
            }
            is AutoEscalation.Decision.Exhausted -> {
                val ex = AppPathHealth.EXHAUSTED(d.nextRetryAtMs)
                healthOverlay = ex
                _appPathHealth.value = ex
                Log.w(TAG, "Auto: no working server found on this network after ${AutoEscalation.MAX_ESCALATIONS} " +
                    "escalations (${escalation.tried.size} tried) — EXHAUSTED, next try in " +
                    "${(d.nextRetryAtMs - System.currentTimeMillis()) / 60_000} min (or on retry / network change)")
                Failover.Exhausted
            }
        }
    }

    // ── Balancer recovery ───────────────────────────────────────────────────────

    /**
     * Restart Xray with the session's current config — used when the process dies / DNS changes.
     * Re-runs the chokepoint (current hotspot IP, DNS). start() stops the old process itself, so
     * the port is released only for the spawn time of the new one.
     */
    /**
     * Start Xray with an already-prepared config. If it fails and the config carried hotspot
     * inbounds (their ports on the hotspot IP may be taken by another app), turn sharing off for
     * this session and retry once — the VPN itself must still come up. Last resort: retry
     * without the control API (Unix-socket listener) — Auto mode then runs on the balancer's
     * own leastLoad choice without pinning, and the API stays off for this service instance.
     */
    private suspend fun startXray(prepared: String): Boolean {
        // Remember the network the fresh process (and its sockets) lives on — a later default-
        // network change then knows whether a restart is due (see NetworkHandoverPolicy).
        val network = currentNetworkKey()
        val ok = startXrayWithFallbacks(prepared)
        if (ok) handover.onXrayStarted(network, nowMs())
        return ok
    }

    private suspend fun startXrayWithFallbacks(prepared: String): Boolean {
        if (startXrayInner(prepared)) return true
        val current = lastTriedConfig ?: prepared   // incl. any pruned bad outbounds
        if (apiDisabled || !hasApi(current)) return false
        Log.w(TAG, "Xray failed to start with the control API socket — retrying without it " +
            "(balancer pinning off): ${xrayManager.lastStartError ?: "no error line"}")
        val stripped = stripApi(prepareConfig(current)) ?: return false
        if (!xrayManager.start(stripped)) return false
        apiDisabled = true
        if (lastXrayConfig == current || lastXrayConfig == prepared) lastXrayConfig = stripped
        return true
    }

    /** True if [configJson] has the control-API inbound. */
    private fun hasApi(configJson: String): Boolean = try {
        val ins = JSONObject(configJson).optJSONArray("inbounds") ?: JSONArray()
        (0 until ins.length()).any { ins.optJSONObject(it)?.optString("tag") == "api" }
    } catch (_: Exception) { false }

    /** [configJson] without the control API (section, inbound, routing rule); null on parse error. */
    private fun stripApi(configJson: String): String? = try {
        val root = JSONObject(configJson)
        root.remove("api")
        root.optJSONArray("inbounds")?.let { ins ->
            root.put("inbounds", JSONArray().apply {
                for (i in 0 until ins.length()) {
                    val ib = ins.optJSONObject(i) ?: continue
                    if (ib.optString("tag") != "api") put(ib)
                }
            })
        }
        root.optJSONObject("routing")?.let { routing ->
            val rules = routing.optJSONArray("rules") ?: JSONArray()
            routing.put("rules", JSONArray().apply {
                for (i in 0 until rules.length()) {
                    val r = rules.opt(i)
                    if (r is JSONObject && r.optString("outboundTag") == "api") continue
                    put(r)
                }
            })
        }
        root.toString(2)
    } catch (e: Exception) {
        Log.w(TAG, "stripApi failed: ${e.message}")
        null
    }

    /** Config of the last failed [startXrayInner] attempt chain (after outbound pruning). */
    private var lastTriedConfig: String? = null

    private suspend fun startXrayInner(prepared: String): Boolean {
        var cfg = prepared
        lastTriedConfig = null
        val isPool = XrayPoolPreflight.members(cfg).size >= 2
        var preflightFresh = false
        if (isPool) {
            val (checked, fresh) = preflightBalancer(cfg, useCache = true)
            preflightFresh = fresh
            cfg = adoptConfig(cfg, checked)
        }
        if (xrayManager.start(cfg)) return true
        // Balancer, real start failed anyway (pre-flight inconclusive / timed out, or its cached
        // verdict is stale): Xray may name the outbound it couldn't build ("…outbound config
        // with tag proxy-10 > …") → quarantine it (same-tag blackhole: indices, costs and
        // fallbackTag stay valid) and retry. A panic names nothing → one fresh pre-flight.
        if (isPool) repeat(5) {
            val badTag = XrayPoolPreflight.namedTag(xrayManager.lastStartError)
            val next = if (badTag != null) {
                XrayPoolPreflight.quarantine(cfg, listOf(badTag))?.also {
                    Log.w(TAG, "Xray rejected $badTag — quarantining it and retrying")
                    markBrokenOutbounds(listOf(badTag))
                }
            } else if (xrayManager.lastStartPanicked && !preflightFresh) {
                preflightFresh = true
                Log.w(TAG, "Xray panicked on start: ${xrayManager.lastStartError} — re-running the pre-flight")
                preflightBalancer(cfg, useCache = false).first
            } else null
            if (next == null || next == cfg) return@repeat
            cfg = adoptConfig(cfg, next)
            if (xrayManager.start(cfg)) return true
        }
        lastTriedConfig = cfg
        if (configHotspot == null) return false
        Log.w(TAG, "Xray failed with hotspot inbounds (port busy?) — sharing disabled for this session")
        hotspotSharingEnabled = false
        return xrayManager.start(prepareConfig(cfg))
    }

    /** Switches to [next] (a rewritten [current]); restarts then keep using it. */
    private fun adoptConfig(current: String, next: String): String {
        if (next != current && lastXrayConfig == current) lastXrayConfig = next
        return next
    }

    /**
     * Balancer pre-flight verdicts by outbound-set key → members to quarantine (empty = clean).
     * Watchdog restarts / DNS re-injections of the same pool then skip the `-test` runs.
     */
    private val preflightCache = object : LinkedHashMap<String, Set<String>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Set<String>>?) = size > PREFLIGHT_CACHE_SIZE
    }

    /**
     * Before a balancer config reaches the real start: `xray run -test` it (no sockets, no
     * network, ~150 ms) and, if Xray refuses or panics, find the members to quarantine — named
     * ones directly, unnamed ones (a Go panic) by bisection ([XrayPoolPreflight.findCulprits]) —
     * so one bad server can't take the whole Auto pool down. Culprits are marked failed and kept
     * out of the next pool ([BrokenServerRegistry]). Total time capped at [PREFLIGHT_BUDGET_MS];
     * when it can't fix the config, the original goes on to the existing start path.
     * Runs on starts / rebuilds only — balancer pin changes (`bo`) never start Xray — and a
     * cached verdict skips it for a pool already checked (watchdog restarts).
     * @return the config to start, and whether -test actually ran (false = cached verdict).
     */
    private suspend fun preflightBalancer(cfg: String, useCache: Boolean): Pair<String, Boolean> {
        val key = XrayPoolPreflight.outboundsKey(cfg) ?: return cfg to false
        if (useCache) {
            synchronized(preflightCache) { preflightCache[key] }?.let { cached ->
                val applied = if (cached.isEmpty()) cfg else XrayPoolPreflight.quarantine(cfg, cached) ?: cfg
                return applied to false
            }
        }
        val already = XrayPoolPreflight.quarantinedMembers(cfg)
        val candidates = XrayPoolPreflight.members(cfg).filter { it !in already }
        val job = currentCoroutineContext()[Job]
        val startedAt = nowMs()
        var firstError: String? = null
        val result = withContext(Dispatchers.IO) {
            XrayPoolPreflight.findCulprits(candidates, PREFLIGHT_MAX_RUNS) { quarantined ->
                job?.ensureActive()
                val left = PREFLIGHT_BUDGET_MS - (nowMs() - startedAt)
                if (left <= 0) return@findCulprits null
                val json = if (quarantined.isEmpty()) cfg
                    else XrayPoolPreflight.quarantine(cfg, quarantined, requireHealthy = false) ?: return@findCulprits null
                val run = xrayManager.testConfig(json, minOf(left, PREFLIGHT_RUN_TIMEOUT_MS))
                if (run.timedOut || run.exitCode == null) return@findCulprits null   // can't judge
                val err = XrayPoolPreflight.StartErrorScanner.scan(run.output).error
                if (firstError == null && !run.ok) firstError = err ?: run.output.trim().lines().lastOrNull()
                XrayPoolPreflight.Verdict(run.ok, XrayPoolPreflight.namedTag(err ?: run.output))
            }
        }
        val ms = nowMs() - startedAt
        val culprits = result.culprits
        val allBad = culprits.isNotEmpty() && culprits.size >= candidates.size
        val summary = "pre-flight (xray -test): ${result.outcome} in ${result.runs} run(s), $ms ms" +
            (if (culprits.isNotEmpty()) ", quarantined ${culprits.joinToString(",")} of ${candidates.size}" else "") +
            (firstError?.let { "; first error: $it" } ?: "")
        if (result.outcome == XrayPoolPreflight.Outcome.CLEAN) Log.i(TAG, summary) else Log.w(TAG, summary)
        // Remote testers: the dev report's Xray tail shows what was quarantined and why.
        if (result.outcome != XrayPoolPreflight.Outcome.CLEAN) DiagLogs.xray.add("--- $summary ---")
        if (culprits.isNotEmpty()) markBrokenOutbounds(culprits)
        if (allBad) return cfg to true   // nothing healthy left — the existing start path reports it
        val fixed = if (culprits.isEmpty()) cfg else XrayPoolPreflight.quarantine(cfg, culprits) ?: cfg
        if (result.outcome == XrayPoolPreflight.Outcome.CLEAN || result.outcome == XrayPoolPreflight.Outcome.FIXED) {
            synchronized(preflightCache) {
                preflightCache[key] = culprits.toSet()
                XrayPoolPreflight.outboundsKey(fixed)?.let { preflightCache[it] = emptySet() }
            }
        }   // inconclusive / not the pool: don't remember a verdict
        return fixed to true
    }

    /** Config-broken pool members: mark their servers failed and keep them out of the next pool. */
    private suspend fun markBrokenOutbounds(tags: List<String>) {
        for (tag in tags) {
            val id = tagToServerId(tag) ?: continue
            safeDb("markFailed bad outbound") {
                configRepository.markFailed(id)
                configRepository.incrementConsecutiveFailure(id)
                configRepository.getServerById(id)?.let { BrokenServerRegistry.add(id, it.vlessUri) }
            }
        }
    }

    private suspend fun restartXray(): Boolean {
        if (lastXrayConfig.isEmpty()) return false
        lastXrayConfig = prepareConfig(lastXrayConfig)
        val ok = startXray(lastXrayConfig)
        // prepareConfig re-resolves the hotspot IP — keep the Home banner in sync with it.
        if (ok && _vpnState.value == VpnState.CONNECTED) publishHotspotInfo()
        return ok
    }

    private enum class RebuildResult {
        /** New pool, Xray restarted on it (pin dropped — caller re-pins). */
        OK,
        /** No (parsable) server in the requested slice: nothing touched, old Xray keeps running. */
        EMPTY,
        /** Xray failed to start on the new pool (caller engages the kill switch). */
        FAILED,
    }

    /**
     * Rebuild the balancer pool for the CURRENT network: optional best-effort re-fetch of the
     * subscription ([refetch]), then `getBalancerPool(excluded, limit, net, tried)` — the pool
     * order is per network (recent successes here first, subscription rank, cooldowns skipped)
     * and [tried] (this session's failures) is skipped, so an escalation walks to the NEXT slice
     * instead of rebuilding the same 50. Regenerates the balancer config and restarts Xray.
     */
    private suspend fun rebuildBalancer(refetch: Boolean = true, tried: Set<String> = emptySet()): RebuildResult = try {
        if (refetch) {
            try {
                configRepository.fetchAndSaveServers()   // best-effort refresh
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "rebuildBalancer: re-fetch failed: ${e.message}")
            }
        }
        val excluded = preferences.excludedCountries.first()
        val candidates = configRepository.getBalancerPool(excluded, BALANCER_POOL_LIMIT, netKey(), tried)
        // Keep server↔config pairs so proxy-N still maps to a real server after the rebuild.
        val pairs = candidates.mapNotNull { sp -> VlessUriParser.parse(sp.vlessUri)?.let { sp to it } }
        if (pairs.isEmpty()) {
            Log.w(TAG, "rebuildBalancer: empty pool (${tried.size} servers excluded as tried)")
            RebuildResult.EMPTY
        } else {
            balancerPoolIds = pairs.map { it.first.id }   // refresh proxy-N mapping
            pinnedTag = null                              // restart drops any override
            firstPinAlternates = emptyList()
            val json = prepareConfig(
                XrayConfigBuilder.buildBalancer(
                    pairs.map { it.second }, ports.socks, xrayManager.apiSocketPath,
                    hints = ConfigRepository.balancerHints(pairs.map { it.first }),
                )
            )
            lastXrayConfig = json
            Log.i(TAG, "rebuildBalancer: ${pairs.size} servers (${tried.size} tried excluded, refetch=$refetch)")
            if (startXray(json)) RebuildResult.OK else RebuildResult.FAILED   // stops the old process first
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "rebuildBalancer failed: ${e.message}")
        RebuildResult.FAILED
    }

    // ── Hot-switch (user picks a server / Auto while connected) ──────────────────

    /**
     * Switch the active server to [serverId] WITHOUT tearing down the tunnel: only the Xray
     * outbound is swapped (stop→start) while TUN + tun2socks stay up on the same SOCKS port.
     * Lets the Servers screen change server on tap during an active session (no disconnect dance).
     * Caller holds opMutex and has verified a live TUN (CONNECTED/BLOCKED).
     */
    private suspend fun switchToServerLocked(serverId: String) {
        val server = try {
            configRepository.getServerById(serverId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Hot-switch: lookup failed: ${e.message}")
            null
        }
        val vlessConfig = server?.let { VlessUriParser.parse(it.vlessUri) }
        if (server == null || vlessConfig == null) {
            Log.w(TAG, "Hot-switch: server $serverId missing/unparseable — ignored")
            resumeMonitoringLocked()
            return
        }
        if (!balancerMode && _activeMode.value == ActiveMode.MANUAL &&
            _vpnState.value == VpnState.CONNECTED && _connectedServer.value?.id == serverId
        ) {
            Log.i(TAG, "Hot-switch: already on ${server.name} — no-op")
            resumeMonitoringLocked()
            return
        }
        recoveryJob?.cancel(); recoveryJob = null
        watchdogJob?.cancel(); watchdogJob = null
        backgroundProbeJob?.cancel(); backgroundProbeJob = null
        _switching.value = true
        try {
            balancerMode = false
            pinnedTag = null
            balancerPoolIds = emptyList()
            _activeMode.value = ActiveMode.MANUAL
            _vpnState.value = VpnState.CONNECTING
            updateNotification(server.name, VpnState.CONNECTING)
            clearHealth()

            // The user's own pin — written BEFORE the start so a kill-switch recovery after a
            // failed start retries THIS server (recoverSingle reads the selected server).
            configRepository.selectServer(serverId)
            currentServerName = server.name
            val cfg = prepareConfig(XrayConfigBuilder.build(vlessConfig, ports.socks))
            lastXrayConfig = cfg
            // start() stops the old process itself → the port is free only for the spawn time.
            if (!startXray(cfg)) {
                enterBlackhole("hot-switch xray start failed")
                return
            }
            currentCoroutineContext().ensureActive()   // disconnect may have preempted us
            if (!ensureTun2SocksLocked()) { enterBlackhole("tun2socks restart failed"); return }
            activeSocksPort = currentSocksPort
            _connectedServer.value = server
            _vpnState.value = VpnState.CONNECTED
            updateNotification(server.name, VpnState.CONNECTED)
            publishHotspotInfo()
            if (BuildConfig.DEBUG) Log.i(TAG, "Hot-switched to ${server.name}")
            beginAppPathVerification()
            startWatchdog()
            startWorkingPoolReverify()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "switchToServer failed: ${e.message}")
            enterBlackhole("hot-switch error")
        } finally {
            _switching.value = false
        }
    }

    /**
     * Go back to Auto (balancer) under the live TUN: swap Xray to the balancer [config] (auth is
     * injected here), keep TUN + tun2socks, then warm-up-pin a fast server. Does NOT touch the
     * Room selection. Caller holds opMutex and has verified a live TUN (CONNECTED/BLOCKED).
     */
    private suspend fun switchToAutoLocked(config: String, name: String, poolIds: List<String>) {
        recoveryJob?.cancel(); recoveryJob = null
        watchdogJob?.cancel(); watchdogJob = null
        backgroundProbeJob?.cancel(); backgroundProbeJob = null
        poolReverifyJob?.cancel(); poolReverifyJob = null
        _switching.value = true
        try {
            // Session is Auto from here on — a kill-switch recovery after a failed start rebuilds
            // the balancer rather than reviving the old manual server.
            balancerMode = true
            balancerPoolIds = poolIds
            pinnedTag = null
            resetAutoSearchState()
            currentServerName = name
            _activeMode.value = ActiveMode.AUTO
            _vpnState.value = VpnState.CONNECTING
            updateNotification(name, VpnState.CONNECTING)
            clearHealth()

            // The use case built [config] with placeholder ports — the chokepoint rewrites them.
            val authed = prepareConfig(config)
            lastXrayConfig = authed
            // start() stops the old process itself → the port is free only for the spawn time.
            if (!startXray(authed)) {
                enterBlackhole("switch-to-auto xray start failed")
                return
            }
            currentCoroutineContext().ensureActive()   // disconnect may have preempted us
            if (!ensureTun2SocksLocked()) { enterBlackhole("tun2socks restart failed"); return }
            activeSocksPort = currentSocksPort
            _connectedServer.value = balancerPlaceholder(name)
            _vpnState.value = VpnState.CONNECTED
            updateNotification(name, VpnState.CONNECTED)
            publishHotspotInfo()
            pinFirst("switch to Auto")
            connectedServerForTag(pinnedTag)?.let { _connectedServer.value = it }
            if (BuildConfig.DEBUG) Log.i(TAG, "Hot-switched to Auto (pinned=$pinnedTag)")
            beginAppPathVerification()
            startWatchdog()
            startWorkingPoolReverify()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "switchToAuto failed: ${e.message}")
            enterBlackhole("switch-to-auto error")
        } finally {
            _switching.value = false
        }
    }

    // ── Kill-switch ──────────────────────────────────────────────────────────────

    /**
     * Kill-switch: on unexpected tunnel loss keep the TUN interface UP and swap Xray to a
     * BLACKHOLE config (same loopback inbounds/ports/auth, single blackhole outbound), so app
     * traffic hits the TUN → tun2socks → our Xray and is DROPPED instead of leaking over the
     * operator network — and the session's local ports stay bound by US the whole time (a
     * released port could be grabbed by another app, which would then receive every tunneled
     * connection plus our credentials). If even the blackhole Xray can't start, tun2socks is
     * stopped too: nothing dials the released port, and the unread TUN drops all packets.
     * Then auto-recover. If the kill-switch is disabled or there is no TUN to hold, fall back to
     * the old behavior (tear down → ERROR). Caller holds opMutex.
     */
    private suspend fun enterBlackhole(reason: String) {
        val st = _vpnState.value
        if (st == VpnState.DISCONNECTING || st == VpnState.DISCONNECTED) {
            Log.i(TAG, "enterBlackhole($reason) skipped — session is $st")
            return
        }
        if (!killSwitchEnabled || tunFd == null) {
            failSession()
            return
        }
        watchdogJob?.cancel(); watchdogJob = null
        backgroundProbeJob?.cancel(); backgroundProbeJob = null
        poolReverifyJob?.cancel(); poolReverifyJob = null
        activeSocksPort = 0
        _connectedServer.value = null
        _hotspotInfo.value = null
        _vpnState.value = VpnState.BLOCKED
        clearHealth()
        // NonCancellable: the caller may be the watchdog we just cancelled above — the blackhole
        // must still come up (else the port would be left unbound).
        withContext(NonCancellable) { startBlackholeXray() }
        // OpenFlux: nothing dials the bridge while blackholed — stop its upstream polling;
        // recovery restarts it (same port/creds) together with the chain config.
        if (openFluxMode) openFluxManager.stop()
        updateNotification(currentServerName, VpnState.BLOCKED)
        Log.w(TAG, "Kill-switch active — traffic blocked ($reason)")
        scheduleRecovery()
    }

    /**
     * Swap the running Xray for the blackhole config (session ports + auth, hotspot inbounds if
     * the hotspot is up — so those ports stay ours too). Fallbacks: retry without hotspot
     * inbounds; if that also fails, stop tun2socks so nothing dials the now-free local port.
     * Caller holds opMutex.
     */
    private suspend fun startBlackholeXray() {
        val template = XrayConfigBuilder.buildBlackhole(ports.socks)
        val savedHotspot = configHotspot
        var ok = xrayManager.start(prepareConfig(template, withDns = false))
        if (!ok && configHotspot != null) {
            Log.w(TAG, "Blackhole Xray failed with hotspot inbounds — retrying without")
            val sharing = hotspotSharingEnabled
            hotspotSharingEnabled = false
            try {
                ok = xrayManager.start(prepareConfig(template, withDns = false))
            } finally {
                hotspotSharingEnabled = sharing
            }
        }
        // configHotspot describes the SESSION config for publishHotspotInfo — restore it.
        configHotspot = savedHotspot
        if (!ok) {
            Log.e(TAG, "Blackhole Xray failed to start — stopping tun2socks (unread TUN drops traffic)")
            xrayManager.stop()
            tun2SocksManager.stop()
        }
    }

    /** Make sure tun2socks runs on the current TUN (it is stopped if the blackhole Xray failed). */
    private suspend fun ensureTun2SocksLocked(): Boolean {
        if (tun2SocksManager.isRunning) return true
        val fd = tunFd ?: return false
        Log.i(TAG, "Restarting tun2socks on the existing TUN")
        return tun2SocksManager.start(tunFd = fd.fd, socksPort = currentSocksPort, proxyUser = proxyUser, proxyPass = proxyPass, ownerSocket = ownerUidServer?.name)
    }

    /**
     * While BLOCKED, keep retrying (with backoff) to bring the session back up under the live TUN:
     * Auto → rebuild the balancer; Manual → the user's PINNED server only. Each attempt runs
     * under opMutex; the backoff delay does not hold it.
     */
    private fun scheduleRecovery() {
        recoveryJob?.cancel()
        recoveryJob = serviceScope.launch {
            var backoff = 5_000L
            var seenRetry = autoRetrySeq.value
            while (isActive && _vpnState.value == VpnState.BLOCKED) {
                // A user "retry" (Auto) cuts the wait short.
                withTimeoutOrNull(backoff) { autoRetrySeq.first { it != seenRetry } }
                seenRetry = autoRetrySeq.value
                backoff = (backoff * 2).coerceAtMost(60_000L)
                if (tunFd == null) break
                if (!isUnderlyingNetworkAvailable()) continue
                val recovered: Boolean? = opMutex.withLock {
                    // Someone else (user switch / disconnect) already changed the session.
                    if (!isActive || _vpnState.value != VpnState.BLOCKED || tunFd == null) return@withLock null
                    val ok = try {
                        when {
                            openFluxMode -> recoverOpenFluxLocked()
                            balancerMode -> {
                                // A fresh start on this network: tried list cleared, fresh slice.
                                escalation.beginRetry()
                                healthOverlay = null
                                rebuildBalancer(refetch = true, tried = emptySet()) == RebuildResult.OK
                            }
                            else -> recoverSingle()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Recovery attempt failed: ${e.message}")
                        false
                    }
                    if (!ok) {
                        // The attempt replaced/stopped the blackhole Xray — put it back so the
                        // session ports stay bound while we wait for the next attempt.
                        if (!xrayManager.isRunning) withContext(NonCancellable) { startBlackholeXray() }
                        if (openFluxMode) openFluxManager.stop()   // restarted on the next attempt
                        return@withLock false
                    }
                    currentCoroutineContext().ensureActive()
                    if (!ensureTun2SocksLocked()) {
                        Log.w(TAG, "Recovery: tun2socks restart failed")
                        withContext(NonCancellable) { startBlackholeXray() }
                        if (openFluxMode) openFluxManager.stop()
                        return@withLock false
                    }
                    activeSocksPort = currentSocksPort
                    _connectedServer.value = when {
                        openFluxMode -> openFluxProfile()
                        balancerMode -> connectedServerForTag(pinnedTag) ?: balancerPlaceholder(currentServerName)
                        else -> safeDb("selected server") { configRepository.getSelectedServer() }
                    }
                    _vpnState.value = VpnState.CONNECTED
                    updateNotification(currentServerName, VpnState.CONNECTED)
                    publishHotspotInfo()
                    if (balancerMode) {
                        pinFirst("recovery")   // the rebuilt pool re-numbers proxy-N
                        connectedServerForTag(pinnedTag)?.let { _connectedServer.value = it }
                    }
                    beginAppPathVerification()
                    startWatchdog()
                    startWorkingPoolReverify()
                    true
                }
                if (recovered == null) break
                if (recovered) {
                    Log.i(TAG, "Kill-switch recovered — tunnel restored")
                    break
                }
            }
        }
    }

    /**
     * Manual recovery: bring the user's PINNED server (Room selection) back up under the existing
     * TUN. Never picks another server and never writes the selection. Caller holds opMutex.
     */
    private suspend fun recoverSingle(): Boolean {
        val server = configRepository.getSelectedServer() ?: return false
        val vless = VlessUriParser.parse(server.vlessUri) ?: return false
        val cfg = prepareConfig(XrayConfigBuilder.build(vless, ports.socks))
        if (!startXray(cfg)) return false   // start() replaces the blackhole process
        lastXrayConfig = cfg
        currentServerName = server.name
        return true
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────────

    /**
     * [inFlightConnect] = the connect coroutine running when Disconnect was requested — cancelled
     * and awaited first so it can't bring processes back up behind our teardown.
     * The final stop uses stopSelf(lastStartId) on the main thread (serialized with
     * onStartCommand) and is skipped if a newer Connect is already queued, so a quick
     * Disconnect→Connect doesn't kill the freshly started service.
     */
    private suspend fun disconnect(inFlightConnect: Job? = null, refusal: String? = null) {
        _vpnState.value = VpnState.DISCONNECTING
        // Preempt everything that may hold (or queue for) opMutex BEFORE taking it: cancellation
        // makes a holder release the lock at its next suspension point.
        pendingSwitch.set(null)
        // An always-on start still resolving the mode would otherwise send ACTION_CONNECT after
        // this disconnect and bring the VPN back against the user's wish.
        alwaysOnJob?.cancel()
        switchParent.cancelChildren()
        watchdogJob?.cancel()
        synchronized(handoverLock) { handoverJob?.cancel() }
        recoveryJob?.cancel()
        splitTunnelObserverJob?.cancel()
        dnsObserverJob?.cancel()
        inFlightConnect?.cancelAndJoin()
        opMutex.withLock {
            teardownSessionLocked()
            // OpenFlux refusal: the reason outlives the session so the UI can explain it.
            if (refusal != null) _openFluxStatus.value = refusal
            // Publish DISCONNECTED only after teardown is complete.
            _vpnState.value = VpnState.DISCONNECTED
        }
        Log.i(TAG, "VPN disconnected")
        withContext(Dispatchers.Main) {
            val newerConnect = connectJob?.let { it !== inFlightConnect && it.isActive } == true
            if (!newerConnect) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                // No-op if AMS already has a newer start request; that one handles itself.
                stopSelf(lastStartId)
            }
        }
    }

    /** Full teardown of a session (processes + per-session state). Caller holds opMutex. */
    private fun teardownSessionLocked() {
        cleanupProcesses()
        LocalProxyAuth.clearSession()
        proxyUser = ""
        proxyPass = ""
        hotspotCreds = null
        hotspotPorts = null
        balancerMode = false
        lastXrayConfig = ""
        balancerPoolIds = emptyList()
        pinnedTag = null
    }

    private fun cleanupProcesses() {
        watchdogJob?.cancel(); watchdogJob = null
        splitTunnelObserverJob?.cancel(); splitTunnelObserverJob = null
        dnsObserverJob?.cancel(); dnsObserverJob = null
        backgroundProbeJob?.cancel(); backgroundProbeJob = null
        poolReverifyJob?.cancel(); poolReverifyJob = null
        recoveryJob?.cancel(); recoveryJob = null
        activeSocksPort = 0   // stop routing app requests through a dead tunnel
        sessionStartedAt = 0L
        unregisterNetworkCallback()
        trafficMonitor.stop()
        tun2SocksManager.stop()
        stopOwnerUidServer()          // after tun2socks: nothing queries it any more
        xrayManager.stop()
        xrayManager.deleteConfigs()   // no session credentials / server secrets left on disk
        openFluxManager.stop()        // after Xray: nothing dials the bridge any more
        openFluxMode = false
        _openFluxCarrier.value = null
        _openFluxCaptcha.value = null
        // _openFluxStatus is NOT cleared here: a refusal reason must outlive the teardown (the
        // next connect clears it).
        _openFluxDemoLeftSec.value = null
        _openFluxDemoLeftMb.value = null
        openFlux = null               // drop the token from memory
        bridgeUser = ""
        bridgePass = ""
        tunFd?.close(); tunFd = null
        configHotspot = null
        _hotspotInfo.value = null
        _connectedServer.value = null
        // Session is gone (teardown / ERROR): no mode, no switch in progress.
        _activeMode.value = null
        clearHealth()
        verifyAppPathOnWatchdogStart = false
        connectAppPathFailedTags = emptySet()
        _switching.value = false
    }

    override fun onRevoke() {
        super.onRevoke()
        val inFlightConnect = connectJob
        disconnectJob = serviceScope.launch { disconnect(inFlightConnect) }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        // cleanupProcesses() blocks (tun2socks reap up to ~1s, xray stop up to ~3s) — run it off
        // the main thread, waiting only a bounded time so onDestroy can't ANR. Usually a no-op
        // here because disconnect() already tore everything down.
        val cleanup = Thread({
            try { cleanupProcesses() } catch (e: Exception) { Log.w(TAG, "onDestroy cleanup: ${e.message}") }
        }, "vpn-destroy-cleanup")
        cleanup.start()
        try { cleanup.join(1_500L) } catch (_: InterruptedException) {}
        _connectedServer.value = null
        _activeMode.value = null
        clearHealth()
        verifyAppPathOnWatchdogStart = false
        connectAppPathFailedTags = emptySet()
        _switching.value = false
        // _openFluxStatus is kept: a refusal stop ends in stopSelf → onDestroy, and the UI still
        // has to explain why. The next connect clears it.
        _openFluxDemoLeftSec.value = null
        _openFluxDemoLeftMb.value = null
        _openFluxCarrier.value = null
        _openFluxCaptcha.value = null
        cancelCaptchaNotification()
        if (liveOpenFluxManager === openFluxManager) liveOpenFluxManager = null
        _vpnState.value = VpnState.DISCONNECTED
    }

    // ── Notifications ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Connection Service", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Secure connection status"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(serverName: String, state: VpnState): Notification {
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val disconnectIntent = PendingIntent.getService(
            this, 0,
            Intent(this, MyVpnService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE
        )
        // Generic status text — no server names or VPN keywords to prevent detection
        val statusText = when (state) {
            VpnState.CONNECTING -> "Establishing..."
            VpnState.CONNECTED -> "Active"
            VpnState.DISCONNECTING -> "Closing..."
            VpnState.BLOCKED -> "Reconnecting — traffic blocked"
            else -> "Idle"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Secure Connection")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(R.drawable.ic_close, "Stop", disconnectIntent)
            .build()
    }

    private fun updateNotification(serverName: String, state: VpnState) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(serverName, state))
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)
}

enum class VpnState {
    DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING, ERROR,
    // Kill-switch active: tunnel lost, all traffic BLOCKED (not leaked) while recovering.
    BLOCKED
}
