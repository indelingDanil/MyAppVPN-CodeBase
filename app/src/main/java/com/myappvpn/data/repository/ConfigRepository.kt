package com.myappvpn.data.repository

import com.myappvpn.data.datastore.AppPreferences
import com.myappvpn.data.db.ServerDao
import com.myappvpn.data.model.FetchTarget
import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.model.SubscriptionStatus
import com.myappvpn.data.parser.SubscriptionDiagnosis
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.data.remote.SubscriptionFetcher
import com.myappvpn.data.remote.SubscriptionUrls
import com.myappvpn.data.remote.UserAgentFallback
import com.myappvpn.data.remote.UserAgents
import com.myappvpn.service.MyVpnService
import com.myappvpn.util.XrayConfigBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import java.net.URI
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConfigRepository @Inject constructor(
    private val fetcher: SubscriptionFetcher,
    private val serverDao: ServerDao,
    private val preferences: AppPreferences,
    private val subscriptionRepository: SubscriptionRepository,
    private val healthLedger: ServerHealthLedger,
) {
    companion object {
        private val BLOCKED_COUNTRIES = setOf("Ukraine")
        /** Ledger successes younger than this put a server at the front of the Auto pool. */
        private const val RECENT_SUCCESS_WINDOW_MS = 24 * 60 * 60_000L
        /** Per-process seed for the pool's exploration sampling (stable within a session). */
        private val sessionSeed: Long = kotlin.random.Random.nextLong()
        /** Always-current mirror host; preferred over CDN mirrors that may serve stale copies. */
        private const val FRESH_HOST = "raw.githubusercontent.com"
        private const val FRESH_GRACE_MS = 5_000L
        /** "Verified working" stamps younger than this count for the balancer hints (24h pool). */
        private const val VERIFIED_WINDOW_MS = 24 * 60 * 60_000L

        /**
         * Balancer hints for an ordered pool (index == proxy-N): which members carry a fresh
         * "verified working" stamp (the rest get a leastLoad cost), and the `fallbackTag` target
         * used when no member qualifies — the best (lowest [ServerProfile.score]) verified one;
         * with none verified, the best non-Hysteria2 one (UDP is the likelier casualty of a bad
         * network); last resort index 0. Deterministic for a given pool, so the fallback exit is
         * stable for the whole session.
         */
        fun balancerHints(pool: List<ServerProfile>, now: Long = System.currentTimeMillis()): XrayConfigBuilder.BalancerHints {
            val verified = pool.indices.filterTo(LinkedHashSet()) {
                val s = pool[it]
                s.validationState == "VERIFIED" && s.verifiedAt > 0 && now - s.verifiedAt < VERIFIED_WINDOW_MS
            }
            val fallback = verified.minByOrNull { pool[it].score() }
                ?: pool.indices.filter { !pool[it].isHysteria2 }.minByOrNull { pool[it].score() }
                ?: 0
            return XrayConfigBuilder.BalancerHints(fallbackIndex = fallback, verifiedIndices = verified)
        }

        /**
         * Merge per-source server lists into one de-duplicated list with [ServerProfile.subRank]
         * = position: built-in sources first (in source order, each in its file order), then
         * user-added subscriptions (in their order). A server listed by several sources keeps its
         * first (best) position. Null entries (failed sources) are skipped.
         */
        fun rankBySubscription(perSource: List<List<ServerProfile>?>, isCustom: (Int) -> Boolean): List<ServerProfile> {
            val builtin = perSource.indices.filter { !isCustom(it) }
            val custom = perSource.indices.filter { isCustom(it) }
            val seen = HashSet<String>()
            val out = ArrayList<ServerProfile>()
            for (i in builtin + custom) {
                for (p in perSource[i] ?: continue) {
                    if (seen.add(p.id)) out += p.copy(subRank = out.size)
                }
            }
            return out
        }
    }

    /** Serializes refreshes (worker / pull-to-refresh / in-tunnel refresh) — one at a time. */
    private val refreshMutex = Mutex()

    /**
     * Last refresh result per user-added subscription (id → servers / why none), in memory. Only
     * sources fetched in the last refresh are kept (disabled / deleted ones drop out).
     */
    private val _subscriptionStatus = MutableStateFlow<Map<String, SubscriptionStatus>>(emptyMap())
    val subscriptionStatus: StateFlow<Map<String, SubscriptionStatus>> = _subscriptionStatus.asStateFlow()

    val servers: Flow<List<ServerProfile>> = serverDao.getAllServers()

    /** The pinned (manual-mode) server. Single source of truth for the pin: Room `isSelected`. */
    val pinnedServer: Flow<ServerProfile?> = serverDao.observeSelectedServer().distinctUntilChanged()

    suspend fun fetchAndSaveServers(): Result<Int> = refreshMutex.withLock { fetchAndSaveServersLocked() }

    private suspend fun fetchAndSaveServersLocked(): Result<Int> = runCatching {
        // Only enabled sources (built-in + custom) are fetched. Each source is a fallback chain
        // (identical mirrors) — take the first that works. Chains are fetched in parallel & merged.
        val targets = subscriptionRepository.getEnabledTargets()
        // No enabled sources → do NOT prune the existing pool (don't brick the app when the user
        // toggles everything off). Just report 0; the current servers stay usable.
        if (targets.isEmpty()) return@runCatching 0

        val emptyStatus = java.util.concurrent.ConcurrentHashMap<String, SubscriptionStatus>()
        val fetched: List<String?> = coroutineScope {
            targets.map { target ->
                async {
                    when (target) {
                        is FetchTarget.Builtin -> fetchFirstWorking(target.chain)
                        is FetchTarget.Custom -> fetchCustom(target) { emptyStatus[target.id] = it }
                    }
                }
            }.map { it.await() }
        }
        // Per custom subscription: servers it gave (counted below) or why none.
        val customIds = targets.mapNotNull { (it as? FetchTarget.Custom)?.id }
        _subscriptionStatus.value = customIds.mapNotNull { id -> emptyStatus[id]?.let { id to it } }.toMap()
        // Silent fallback: MyAppVPN enabled but none of its mirrors answered (whitelist-only
        // mobile networks block jsDelivr/githack/GitHub) → take the zieng2 list instead, whose RU
        // mirrors usually stay reachable. Never used while the MyAppVPN list itself works.
        val myAppVpnFailed = targets.indices.any {
            (targets[it] as? FetchTarget.Builtin)?.chain == SubscriptionUrls.MYAPPVPN_CHAIN && fetched[it] == null
        }
        val texts = if (myAppVpnFailed) fetched + fetchFirstWorking(SubscriptionUrls.FALLBACK_CHAIN) else fetched
        // If ALL sources failed → no network → throw so Worker retries with backoff
        // instead of silently reporting "0 servers updated" and waiting a full hour.
        if (texts.all { it == null }) throw IOException("All subscription sources unreachable")

        // CPU-heavy parse + profile building off the caller's (often Main) thread.
        val deduplicated = withContext(Dispatchers.Default) {
            val perText = texts.map { text ->
                text?.let {
                    VlessUriParser.parseSubscription(it)
                        .map { (config, uri) -> VlessUriParser.toServerProfile(config, uri) }
                }
            }
            // Counted after the country filter + de-duplication: what the subscription really added.
            val counts = SubscriptionContribution.statuses(
                perSource = perText,
                customIds = targets.map { (it as? FetchTarget.Custom)?.id },
                keep = { it.country !in BLOCKED_COUNTRIES },
            )
            if (counts.isNotEmpty()) _subscriptionStatus.value = _subscriptionStatus.value + counts
            // De-duplicate by ID (same server may appear in multiple sources/mirrors) and persist
            // the subscription order as subRank (the bot ranks its list best-first). Index ==
            // targets index; the zieng2 fallback text (appended after) counts as built-in.
            rankBySubscription(perText, isCustom = { i -> targets.getOrNull(i) is FetchTarget.Custom })
                .filter { it.country !in BLOCKED_COUNTRIES }
        }
        if (deduplicated.isNotEmpty()) {
            // One transaction: existing rows get ONLY their static columns updated (learned
            // stats / pin / validation are never rewritten, so concurrent markVerified /
            // markFailed / updateLatency / selectServer writes can't be rolled back), new rows
            // are inserted (carrying stats over from a legacy-id row of the same server), and
            // rows no longer in any enabled source are deleted in chunks.
            serverDao.applyRefresh(deduplicated)
        }
        deduplicated.size
    }.onFailure { if (it is CancellationException) throw it }   // never swallow cancellation

    /**
     * RACE all mirrors of a chain in parallel (≤10s each); return the FIRST that responds with
     * vless:// links. Critical for RU mobile: blocked mirrors (github/codeberg/gitlab) just time
     * out in the background while a working experimental mirror (Mos.Hub / GitVerse) wins fast —
     * instead of sequentially waiting ~30s on each blocked one before reaching the good mirror.
     */
    private suspend fun fetchFirstWorking(chain: List<String>): String? = coroutineScope {
        val attempts = chain.map { url ->
            async {
                val text = withTimeoutOrNull(12_000) {
                    runCatching { fetchRaw(url) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()
                }
                // Accept only if it yields ≥1 server (validated after decoding).
                text?.takeIf { hasSupportedServers(it) }
            }
        }
        // CDN mirrors (jsDelivr, githack) can keep serving a stale copy for hours even after a
        // purge — the server count "jumped" 301 ↔ 460 depending on which mirror answered first.
        // raw.githubusercontent.com is always current, so if the chain has it and it answers
        // within a short grace period, it wins; otherwise the race goes on as before.
        val freshIdx = chain.indexOfFirst { runCatching { URI(it).host }.getOrNull() == FRESH_HOST }
        val fresh = if (freshIdx >= 0) withTimeoutOrNull(FRESH_GRACE_MS) { attempts[freshIdx].await() } else null
        val result = fresh ?: run {
            val winner = CompletableDeferred<String?>()
            attempts.forEach { d -> launch { d.await()?.let { winner.complete(it) } } }
            launch { attempts.awaitAll(); winner.complete(null) }   // all failed → null
            winner.await()
        }
        attempts.forEach { it.cancel() }                            // stop the losers
        result
    }

    /**
     * A body is usable if it yields ≥1 supported server. Validates AFTER decoding (base64 bodies
     * have no literal links); CPU work → Default dispatcher. Xray-JSON bodies (what `Happ/…` /
     * `v2rayNG/…` UAs get from Remnawave / Marzban) count too — VlessUriParser.parseSubscription
     * hands them to XrayJsonImporter — so the UA fallback stops at the UA that yields servers.
     */
    private suspend fun hasSupportedServers(text: String): Boolean =
        withContext(Dispatchers.Default) { VlessUriParser.parseSubscription(text).isNotEmpty() }

    /**
     * User-added subscription: one URL, fetched through the User-Agent fallback chain (custom UA,
     * or remembered → MyAppVPN → v2rayNG → Happ). The UA that worked is remembered per subscription.
     */
    private val uaFallback = UserAgentFallback(
        fetch = { url, ua -> fetcher.fetch(url, MyVpnService.activeSocksPort, ua) },
        hasServers = ::hasSupportedServers,
    )

    /** [onEmpty] gets the explanation when the subscription yields no servers. */
    private suspend fun fetchCustom(target: FetchTarget.Custom, onEmpty: (SubscriptionStatus) -> Unit): String? {
        val result = when (val o = uaFallback.fetchOutcome(target.url, target.userAgent, target.workingUserAgent)) {
            is UserAgentFallback.Success -> o
            is UserAgentFallback.Failed -> {
                val why = withContext(Dispatchers.Default) { SubscriptionDiagnosis.forFailure(o.bodies, o.lastHttpCode) }
                onEmpty(SubscriptionStatus(servers = 0, empty = why))
                return null
            }
        }
        if (UserAgents.sanitize(target.userAgent) == null) {
            val remember = result.userAgent.takeUnless { UserAgents.isDefault(it) }
            if (remember != target.workingUserAgent) {
                runCatching { subscriptionRepository.rememberWorkingUserAgent(target.id, result.userAgent) }
                    .onFailure { if (it is CancellationException) throw it }
            }
        }
        return result.text
    }

    /**
     * Fetch a raw subscription file. When the VPN is up, route the request THROUGH the tunnel
     * (SOCKS 127.0.0.1:port) so blocked mirrors (github/gitlab/codeberg) become reachable via the
     * working proxy — the app is excluded from its own TUN, so a direct fetch would otherwise go
     * over the restricted operator network and only reach a couple of experimental mirrors.
     */
    private suspend fun fetchRaw(url: String): String {
        // OkHttp (cancellable, 8 MB cap, SSRF-checked redirects); SOCKS via 127.0.0.1 when the
        // tunnel is up — the service's global java.net.Authenticator supplies the SOCKS creds.
        return fetcher.fetch(url, MyVpnService.activeSocksPort)
    }

    /**
     * Servers eligible for the balancer pool / manual list: drops blocked countries
     * and any user-excluded countries (e.g. "Russia" by default). Ordered by latency
     * (DB already sorts by latencyMs) so callers can take the top N.
     */
    suspend fun getServersExcludingCountries(excluded: Set<String>): List<ServerProfile> =
        serverDao.getAllServers().first()
            .filter { it.country !in BLOCKED_COUNTRIES && it.country !in excluded }

    /**
     * Auto-balancer pool for network [net] — see [BalancerPoolPolicy] for the exact order, caps,
     * exploration and relaxation. Inputs: country-filtered servers minus [BrokenServerRegistry]
     * (unless that leaves nothing), the per-network [ServerHealthLedger] (recent successes first,
     * cooling-down ones skipped, failed-before ones demoted) and [tried] (ids already used this
     * session → skipped, so a rebuild walks on to the next slice). The global
     * `consecutiveFailures` / `markFailed` marks are NOT used here (they are network-agnostic and
     * only feed the UI). Exploration sampling is seeded per process ([sessionSeed]).
     */
    suspend fun getBalancerPool(
        excludedCountries: Set<String>,
        limit: Int,
        net: NetworkKey,
        tried: Set<String> = emptySet(),
    ): List<ServerProfile> {
        val all = getServersExcludingCountries(excludedCountries).let { list ->
            if (BrokenServerRegistry.size == 0) list
            else list.filterNot { BrokenServerRegistry.isBroken(it.id, it.vlessUri) }.ifEmpty { list }
        }
        if (all.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val (recent, snap) = try {
            healthLedger.recentSuccesses(net, RECENT_SUCCESS_WINDOW_MS) to healthLedger.snapshot(net, now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {   // the ledger is an optimisation — never block a connect on it
            emptyList<String>() to ServerHealthLedger.Snapshot(emptySet(), emptySet())
        }
        return withContext(Dispatchers.Default) {
            BalancerPoolPolicy.select(
                BalancerPoolPolicy.Inputs(
                    candidates = all,
                    recentSuccesses = recent,
                    coolingDown = snap.coolingDown,
                    failedBefore = snap.failedBefore,
                    tried = tried,
                    seed = sessionSeed,
                ),
                limit,
            )
        }
    }

    /** Legacy signature (no network known): same algorithm with [NetworkKey.UNKNOWN]. */
    suspend fun getBalancerPool(excluded: Set<String>, limit: Int): List<ServerProfile> =
        getBalancerPool(excluded, limit, NetworkKey.UNKNOWN)

    suspend fun getSelectedServer(): ServerProfile? = serverDao.getSelectedServer()

    suspend fun getServerById(id: String): ServerProfile? = serverDao.getServerById(id)

    /** Atomic: one UPDATE statement, so observers never see a half-applied pin. */
    suspend fun selectServer(serverId: String) {
        serverDao.selectOnly(serverId)
    }

    suspend fun updateLatency(serverId: String, latencyMs: Int) {
        serverDao.updateLatency(serverId, latencyMs)
    }

    suspend fun recordSuccess(serverId: String) {
        serverDao.incrementSuccess(serverId)
    }

    suspend fun recordFailure(serverId: String) {
        serverDao.incrementFail(serverId)
    }

    suspend fun updateSpeed(serverId: String, speedMbps: Float) {
        serverDao.updateSpeed(serverId, speedMbps)
    }

    /**
     * Selects the best server using composite score (see ServerProfile.score()).
     * Prefers VERIFIED servers, then falls back to any tested server.
     */
    suspend fun selectBestServer(
        excludeIds: Set<String> = emptySet(),
        excludePorts: Set<Int> = emptySet(),
    ): ServerProfile? {
        val all = serverDao.getAllServers().first()
            .filter { it.id !in excludeIds }

        val eligible = all.filter { it.port !in excludePorts }.ifEmpty { all }

        // First: recently verified servers (last hour)
        val verified = eligible.filter {
            it.validationState == "VERIFIED" &&
            (System.currentTimeMillis() - it.verifiedAt) < 60 * 60_000L
        }
        if (verified.isNotEmpty()) return verified.minByOrNull { it.score() }

        // Fallback: any server with latency data
        return eligible.filter { it.latencyMs > 0 || it.medianLatencyMs > 0 }
            .minByOrNull { it.score() }
            ?: eligible.minByOrNull { it.score() }
    }

    /** Best verified server — for pre-connect validation fallback. */
    suspend fun selectBestVerifiedServer(excludeIds: Set<String> = emptySet()): ServerProfile? {
        val verified = serverDao.getRecentlyVerifiedServers(
            since = System.currentTimeMillis() - 60 * 60_000L
        )
        return verified.filter { it.id !in excludeIds }.minByOrNull { it.score() }
    }

    suspend fun markVerified(serverId: String) {
        serverDao.markVerified(serverId, System.currentTimeMillis())
    }

    /**
     * Clears a server's verified-working stamp so it leaves the 24h working pool. GLOBAL (not per
     * network): shown in the UI and used by manual best-server pick / balancer hints, but Auto-pool
     * selection ([getBalancerPool]) uses the per-network [ServerHealthLedger] instead — callers
     * that want a failure to affect the pool must also call [ServerHealthLedger.recordFailure].
     */
    suspend fun markFailed(serverId: String) {
        serverDao.markFailed(serverId)
    }

    /** GLOBAL failure streak (UI / manual pick only) — see [markFailed]; the pool uses the ledger. */
    suspend fun incrementConsecutiveFailure(serverId: String) {
        serverDao.incrementConsecutiveFailure(serverId)
    }

    suspend fun resetConsecutiveFailures(serverId: String) {
        serverDao.resetConsecutiveFailures(serverId)
    }
}
