package com.myappvpn.domain.devreport

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.myappvpn.BuildConfig
import com.myappvpn.data.datastore.AppPreferences
import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.repository.ConfigRepository
import com.myappvpn.data.repository.DnsRepository
import com.myappvpn.data.geo.GeoDataStore
import com.myappvpn.domain.OpenFluxEndpoint
import com.myappvpn.domain.validation.AppPathProbe
import com.myappvpn.service.ActiveMode
import com.myappvpn.service.AppPathHealth
import com.myappvpn.service.DiagLogs
import com.myappvpn.service.LocalProxyAuth
import com.myappvpn.service.MyVpnService
import com.myappvpn.service.VpnState
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * "Отчёт для разработчика": a ~10–30 s self-test aimed at "connected but no internet".
 * Device + network facts, session summary, probes through the tunnel's SOCKS (TCP by domain/IP,
 * HTTPS to 1.1.1.1, and DNS on :53 via UDP ASSOCIATE = the apps' DNS path), direct (non-VPN)
 * checks, owner-check counters and the Xray / tun2socks output tails — with secrets stripped.
 * Works with the VPN off (device/network + direct checks only).
 */
object DevReportCollector {

    private const val TCP_TIMEOUT_MS = 8_000
    private const val TRACE_TIMEOUT_MS = 10_000
    private const val DIRECT_TIMEOUT_MS = 6_000L
    private const val TOTAL_PROBES_MS = 35_000L

    private val TCP_DOMAINS = listOf("google.com", "ya.ru")
    private val TCP_IPS = listOf("1.1.1.1", "8.8.8.8", "77.88.8.8")
    private val DNS_NAMES = listOf("ya.ru", "google.com")

    // "Российские сайты без VPN" on: ya.ru / 77.88.8.8 match the RU → direct rules, so through the
    // SOCKS they would test the phone's own network, not the tunnel. Tunnel probes then use only
    // non-RU targets; the RU ones run as a separate, labelled group ("direct via Xray").
    private val TCP_DOMAINS_NON_RU = AppPathProbe.NON_RU_DOMAINS
    private val TCP_IPS_NON_RU = listOf("1.1.1.1", "8.8.8.8")
    private val DNS_NAMES_NON_RU = AppPathProbe.NON_RU_DOMAINS
    private val RU_DIRECT_DOMAINS = listOf("ya.ru")
    private val RU_DIRECT_IPS = listOf("77.88.8.8")
    private val DIRECT_NAMES = listOf("ya.ru", "google.com")

    private class NetInfo(
        val network: Network,
        val transport: String,
        val validated: Boolean,
        val lp: LinkProperties?,
    )

    suspend fun run(
        context: Context,
        prefs: AppPreferences,
        dnsRepository: DnsRepository,
        configRepository: ConfigRepository,
    ): String = withContext(Dispatchers.IO) {
        val ru = isRussian(context)
        fun L(r: String, e: String) = if (ru) r else e
        fun yn(b: Boolean?) = when (b) { true -> L("да", "yes"); false -> L("нет", "no"); null -> "—" }

        // ── Session snapshot ──
        val state = MyVpnService.vpnState.value
        val socksPort = MyVpnService.activeSocksPort
        val creds = LocalProxyAuth.sessionCredentials()
        val vpnConnected = state == VpnState.CONNECTED && socksPort > 0
        val mode = MyVpnService.activeMode.value
        val server = MyVpnService.connectedServer.value
        val startedAt = MyVpnService.sessionStartedAt

        // ── Secrets to strip (every known server + OpenFlux endpoint + session creds) ──
        val knownHosts = LinkedHashSet<String>()
        val knownSecrets = LinkedHashSet<String>()
        val allServers: List<ServerProfile> = runCatching { configRepository.servers.first() }.getOrDefault(emptyList())
        (allServers + listOfNotNull(server)).forEach { s ->
            if (s.address.isNotBlank()) knownHosts += s.address
            val ex = ShareLinkSecrets.extract(s.vlessUri)
            knownHosts += ex.hosts
            knownSecrets += ex.secrets
            if (s.vlessUri.length >= 8) knownSecrets += s.vlessUri
        }
        runCatching { OpenFluxEndpoint.resolve(prefs) }.getOrNull()?.let { ep ->
            listOf(ep.token, ep.link, ep.secret, ep.url).filter { it.isNotBlank() }.forEach { knownSecrets += it }
            runCatching { URI(ep.url).host }.getOrNull()?.takeIf { it.isNotBlank() }?.let { knownHosts += it }
        }
        creds?.let { knownSecrets += it.first; knownSecrets += it.second }
        fun clean(s: String) = ReportSanitizer.sanitize(s, knownHosts, knownSecrets)

        // ── Networks ──
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val nets: List<NetInfo> = runCatching { cm?.allNetworks?.toList() }.getOrNull().orEmpty().mapNotNull { n ->
            val caps = runCatching { cm!!.getNetworkCapabilities(n) }.getOrNull() ?: return@mapNotNull null
            NetInfo(
                network = n,
                transport = transportOf(caps),
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                lp = runCatching { cm!!.getLinkProperties(n) }.getOrNull(),
            )
        }
        val vpnNet = nets.firstOrNull { it.transport.contains("VPN") }
        val underlying = nets.filter { !it.transport.contains("VPN") && it.transport != "?" }
            .sortedByDescending { it.validated }.firstOrNull()

        // Private DNS: Settings.Global (may be unreadable for targetSdk ≥ 31) + LinkProperties.
        val pdMode = runCatching { Settings.Global.getString(context.contentResolver, "private_dns_mode") }.getOrNull()
        val pdSpec = runCatching { Settings.Global.getString(context.contentResolver, "private_dns_specifier") }.getOrNull()
        val lpPdActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) underlying?.lp?.isPrivateDnsActive else null
        val lpPdName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) underlying?.lp?.privateDnsServerName?.takeIf { it.isNotBlank() } else null
        val vpnPdName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) vpnNet?.lp?.privateDnsServerName?.takeIf { it.isNotBlank() } else null
        val privateDnsStrict = pdMode == "hostname" || lpPdName != null || vpnPdName != null

        // "Российские сайты без VPN" (RU → direct routing) — decides the tunnel probe targets.
        val ruDirect = runCatching { prefs.ruBypassEnabled.first() }.getOrDefault(false)

        // ── Probes (parallel) ──
        // Own scope: a blocking probe (e.g. a stuck resolver) must not hold the report back —
        // after the deadline it's reported as timeout and left to finish on its own.
        val probeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val results: List<Row> = try {
            val list = ArrayList<Triple<String, String, Deferred<TunnelProbes.Result>>>()
            fun add(label: String, group: String, block: () -> TunnelProbes.Result) {
                list += Triple(label, group, probeScope.async { block() })
            }
            if (vpnConnected) {
                val tcpDomains = if (ruDirect) TCP_DOMAINS_NON_RU else TCP_DOMAINS
                val tcpIps = if (ruDirect) TCP_IPS_NON_RU else TCP_IPS
                val dnsNames = if (ruDirect) DNS_NAMES_NON_RU else DNS_NAMES
                tcpDomains.forEach { h -> add("$h:443", G_TCP_DOMAIN) { TunnelProbes.tcpTls(socksPort, creds, h, 443, TCP_TIMEOUT_MS) } }
                tcpIps.forEach { h -> add("$h:443", G_TCP_IP) { TunnelProbes.tcpTls(socksPort, creds, h, 443, TCP_TIMEOUT_MS) } }
                add("https://1.1.1.1/cdn-cgi/trace", G_TRACE) { TunnelProbes.cloudflareTrace(socksPort, creds, TRACE_TIMEOUT_MS) }
                dnsNames.forEach { n -> add("$n → 172.19.0.2:53", G_DNS) { TunnelProbes.dnsViaUdpAssociate(socksPort, creds, n) } }
                // A never-asked name: only the live resolver can answer it (Xray serves cached names
                // for 24 h even with a dead DoH). Counted with the DNS group: cached-only answers = PARTIAL.
                add(L("случайное имя (без кэша) → 172.19.0.2:53", "random name (uncached) → 172.19.0.2:53"), G_DNS_FRESH) {
                    TunnelProbes.dnsViaUdpAssociate(socksPort, creds, null)
                }
                if (ruDirect) {
                    (RU_DIRECT_DOMAINS + RU_DIRECT_IPS).forEach { h ->
                        add("$h:443", G_RU_DIRECT) { TunnelProbes.tcpTls(socksPort, creds, h, 443, TCP_TIMEOUT_MS) }
                    }
                }
            }
            DIRECT_NAMES.forEach { n -> add(n, G_DIRECT_DNS) { directLookup(underlying?.network, n) } }
            DIRECT_NAMES.forEach { n -> add("$n:443", G_DIRECT_TCP) { directTls(underlying?.network, n) } }
            val deadline = SystemClock.elapsedRealtime() + TOTAL_PROBES_MS
            list.map { (label, group, d) ->
                val left = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                Row(label, group, withTimeoutOrNull(left) { d.await() }
                    ?: TunnelProbes.Result(false, "timeout", TOTAL_PROBES_MS))
            }
        } finally {
            probeScope.cancel()
        }
        fun group(g: String) = results.filter { it.group == g }
        fun okCount(g: String) = group(g).count { it.result.ok }

        // ── Owner check ──
        val owner = MyVpnService.ownerCheckSnapshot()
        val ownerRaw = MyVpnService.ownerCheckStats()
        val ownerDegraded = owner?.degraded ?: DevReportVerdict.parseOwnerDegraded(ownerRaw)

        // ── App-path check of the service (watchdog) ──
        val appPathHealth = MyVpnService.appPathHealth.value
        val appPathLast = MyVpnService.lastAppPathReport

        // ── Split tunnelling ──
        val splitOn = runCatching { prefs.splitTunnelEnabled.first() }.getOrDefault(false)
        val splitMode = runCatching { prefs.splitTunnelMode.first() }.getOrDefault(AppPreferences.SPLIT_MODE_EXCLUDE)
        val splitApps = runCatching { prefs.excludedApps.first() }.getOrDefault(emptySet()).count { it != context.packageName }
        val splitInclude = splitOn && splitMode == AppPreferences.SPLIT_MODE_INCLUDE && splitApps > 0

        // ── Verdict ──
        val findings = DevReportVerdict.verdicts(
            DevReportVerdict.Input(
                vpnConnected = vpnConnected,
                tcpByIpOk = okCount(G_TCP_IP), tcpByIpTotal = group(G_TCP_IP).size,
                tcpByDomainOk = okCount(G_TCP_DOMAIN), tcpByDomainTotal = group(G_TCP_DOMAIN).size,
                httpsTraceOk = group(G_TRACE).firstOrNull()?.result?.ok,
                tunnelDnsOk = okCount(G_DNS) + okCount(G_DNS_FRESH), tunnelDnsTotal = group(G_DNS).size + group(G_DNS_FRESH).size,
                ownerQueries = owner?.queries, ownerDenied = owner?.denied, ownerDegraded = ownerDegraded,
                privateDnsStrict = privateDnsStrict,
                splitIncludeApps = if (vpnConnected && splitInclude) splitApps else 0,
                directDnsOk = okCount(G_DIRECT_DNS), directDnsTotal = group(G_DIRECT_DNS).size,
                directTcpOk = okCount(G_DIRECT_TCP), directTcpTotal = group(G_DIRECT_TCP).size,
                appPathNoInternet = vpnConnected && appPathHealth == AppPathHealth.NO_INTERNET,
            )
        )

        // ── Report ──
        val sb = StringBuilder()
        sb.appendLine(L("Отчёт для разработчика — MyAppVPN", "Developer report — MyAppVPN"))
        sb.appendLine(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date()))
        sb.appendLine()
        sb.appendLine(L("ИТОГ: ", "RESULT: ") + DevReportVerdict.text(findings.first(), ru))
        findings.drop(1).forEach { sb.appendLine(L("Также: ", "Also: ") + DevReportVerdict.text(it, ru)) }
        sb.appendLine()

        sb.appendLine(L("— Устройство —", "— Device —"))
        val installedCode = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        }.getOrNull() ?: BuildConfig.VERSION_CODE.toLong()
        val bits = if (android.os.Process.is64Bit()) "64-bit" else "32-bit"
        sb.appendLine("MyAppVPN ${BuildConfig.VERSION_NAME} ($installedCode, $bits${if (BuildConfig.DEBUG) ", debug" else ""})")
        sb.appendLine("ABI: " + Build.SUPPORTED_ABIS.joinToString())
        sb.appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine(L("Прошивка: ", "Build: ") + Build.DISPLAY)
        sb.appendLine()

        sb.appendLine(L("— Сеть —", "— Network —"))
        sb.appendLine(
            L("Private DNS: ", "Private DNS: ") +
                (pdMode ?: L("режим не читается", "mode unreadable")) +
                (pdSpec?.takeIf { it.isNotBlank() }?.let { " (" + ReportSanitizer.describeDnsHostname(it) + ")" } ?: "") +
                "; " + L("активен: ", "active: ") + yn(lpPdActive) + (lpPdName?.let { ", " + L("строгий: ", "strict: ") + ReportSanitizer.describeDnsHostname(it) } ?: "")
        )
        if (underlying != null) {
            sb.appendLine(L("Сеть под VPN: ", "Underlying network: ") + underlying.transport +
                ", " + L("проверена: ", "validated: ") + yn(underlying.validated))
            sb.appendLine("  DNS: " + dnsList(underlying.lp))
            sb.appendLine("  IPv6: " + yn(hasIpv6(underlying.lp)))
        } else {
            sb.appendLine(L("Сеть под VPN: нет", "Underlying network: none"))
        }
        if (vpnNet != null) {
            sb.appendLine(L("Сеть VPN: ", "VPN network: ") + L("проверена: ", "validated: ") + yn(vpnNet.validated))
            sb.appendLine("  DNS: " + dnsList(vpnNet.lp) + (vpnPdName?.let { "; Private DNS: " + ReportSanitizer.describeDnsHostname(it) } ?: ""))
            sb.appendLine("  IPv6: " + yn(hasIpv6(vpnNet.lp)))
        } else {
            sb.appendLine(L("Сеть VPN: нет", "VPN network: none"))
        }
        sb.appendLine()

        sb.appendLine(L("— Сессия —", "— Session —"))
        sb.appendLine(L("Состояние: ", "State: ") + state.name + (if (socksPort > 0) "" else L(" (SOCKS нет)", " (no SOCKS)")))
        if (state != VpnState.DISCONNECTED) {
            sb.appendLine(L("Режим: ", "Mode: ") + when (mode) {
                ActiveMode.AUTO -> L("Авто (балансер)", "Auto (balancer)")
                ActiveMode.MANUAL -> L("ручной", "manual")
                ActiveMode.OPENFLUX -> "OpenFlux"
                null -> "—"
            })
            sb.appendLine(L("Сервер: ", "Server: ") + (server?.let { serverSummary(it) } ?: "—"))
            if (startedAt > 0) sb.appendLine(L("Время работы: ", "Uptime: ") + formatDuration(SystemClock.elapsedRealtime() - startedAt))
        }
        sb.appendLine(L("Обход DPI: ", "DPI bypass: ") + yn(runCatching { prefs.tlsFragmentEnabled.first() }.getOrNull()))
        sb.appendLine(
            L("Раздельное туннелирование: ", "Split tunnelling: ") + when {
                !splitOn -> L("выкл", "off")
                splitMode == AppPreferences.SPLIT_MODE_INCLUDE ->
                    if (splitApps > 0) L("только выбранные, приложений: $splitApps", "only selected, apps: $splitApps")
                    else L("только выбранные, список пуст → все приложения", "only selected, list empty → all apps")
                else -> L("исключить выбранные, приложений: $splitApps", "exclude selected, apps: $splitApps")
            }
        )
        sb.appendLine(L("Российские сайты без VPN: ", "Russian sites without VPN: ") + yn(ruDirect))
        // Per-app RU choice (counts only — package names would identify the user's apps).
        runCatching { prefs.ruBypassUserChoice.first() }.getOrNull()?.let { (userExcluded, userIncluded) ->
            sb.appendLine(
                L("Выбор по приложениям (RU): оставлены в VPN: ${userExcluded.size}, добавлены без VPN: ${userIncluded.size}",
                    "Per-app RU choice: kept in VPN: ${userExcluded.size}, added without VPN: ${userIncluded.size}") +
                    " (ru_bypass_user_excluded/included)"
            )
        }
        sb.appendLine(L("Гео-базы: ", "Geo databases: ") + geoStatus(context, ru))
        runCatching { dnsRepository.effectiveConfig() }.getOrNull()?.let { eff ->
            sb.appendLine("DNS (Xray): " + eff.servers.joinToString { describeDnsEntry(it.address, it.port) } +
                "; queryStrategy=" + eff.queryStrategy +
                (if (eff.hosts.isNotEmpty()) "; hosts: ${eff.hosts.size}" else ""))
        }
        sb.appendLine()

        if (vpnConnected) {
            sb.appendLine(L("— Проверки через туннель (SOCKS Xray) —", "— Checks through the tunnel (Xray SOCKS) —"))
            appendGroup(sb, results, G_TCP_DOMAIN, L("TCP+TLS по домену:", "TCP+TLS by domain:"))
            appendGroup(sb, results, G_TCP_IP, L("TCP+TLS по IP:", "TCP+TLS by IP:"))
            appendGroup(sb, results, G_TRACE, "HTTPS:")
            appendGroup(sb, results, G_DNS, L("DNS через туннель (UDP :53 → dns-out, как у приложений):", "DNS through the tunnel (UDP :53 → dns-out, the apps' path):"))
            appendGroup(sb, results, G_DNS_FRESH, L("Живой ли резолвер (имя не из кэша):", "Is the resolver alive (name not in cache):"))
            appendGroup(sb, results, G_RU_DIRECT, L(
                "Российские адреса (через Xray → direct, мимо сервера; в итог не входят):",
                "Russian targets (via Xray → direct, bypassing the server; not in the verdict):"))
        } else {
            sb.appendLine(L("— Проверки через туннель: не выполнялись (VPN не подключён) —", "— Checks through the tunnel: skipped (VPN not connected) —"))
        }
        sb.appendLine()
        sb.appendLine(L("— Напрямую (мимо VPN, сеть: ", "— Direct (bypassing the VPN, network: ") + (underlying?.transport ?: L("по умолчанию", "default")) + ") —")
        appendGroup(sb, results, G_DIRECT_DNS, L("Системный резолвер:", "System resolver:"))
        appendGroup(sb, results, G_DIRECT_TCP, "TCP+TLS:")
        sb.appendLine()

        sb.appendLine(L("— Проверка пути приложений (фоновая) —", "— App-path check (background) —"))
        sb.appendLine(L("Состояние: ", "State: ") + appPathHealth.name)
        sb.appendLine(L("Последняя: ", "Last: ") + (appPathLast?.let { clean(it) } ?: "—"))
        sb.appendLine()

        sb.appendLine(L("— Проверка владельца сокета —", "— Owner check —"))
        if (owner == null) {
            sb.appendLine(L("нет (TUN не поднят или проверка не запущена)", "none (no TUN or the check isn't running)"))
        } else {
            val share = if (owner.queries > 0) " (${owner.denied * 100 / owner.queries}%)" else ""
            sb.appendLine("queries=${owner.queries} denied=${owner.denied}$share errors=${owner.errors}" +
                (ownerDegraded?.let { " degraded=" + yn(it) } ?: ""))
            owner.lastDenied?.let { sb.appendLine("last denied: " + clean(it)) }
            ownerRaw?.let { sb.appendLine(L("сводка: ", "summary: ") + clean(it)) }
        }
        sb.appendLine()

        appendLog(sb, L("— Xray (последние строки) —", "— Xray (last lines) —"), DiagLogs.xray.snapshot(), ::clean, ru)
        appendLog(sb, L("— tun2socks (последние строки) —", "— tun2socks (last lines) —"), DiagLogs.tun2socks.snapshot(), ::clean, ru)
        sb.toString().trimEnd()
    }

    private const val G_TCP_DOMAIN = "tcp_domain"
    private const val G_TCP_IP = "tcp_ip"
    private const val G_TRACE = "trace"
    private const val G_DNS = "dns"
    private const val G_DIRECT_DNS = "direct_dns"
    private const val G_DIRECT_TCP = "direct_tcp"
    private const val G_DNS_FRESH = "dns_fresh"
    private const val G_RU_DIRECT = "ru_direct"

    /** "built-in (APK)" / "updated 2026-11-20 14:03 (raw.githubusercontent.com)". */
    private fun geoStatus(context: Context, ru: Boolean): String {
        val meta = runCatching { GeoDataStore.forContext(context).meta() }.getOrNull()
            ?: return if (ru) "нет данных" else "unknown"
        return if (meta.source == GeoDataStore.SOURCE_DOWNLOAD && meta.updatedAt > 0) {
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(meta.updatedAt))
            (if (ru) "обновлены $date" else "updated $date") +
                meta.mirrorHost.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        } else {
            if (ru) "встроенные (из APK)" else "built-in (APK)"
        }
    }

    private class Row(val label: String, val group: String, val result: TunnelProbes.Result)

    /**
     * Probe rows are built only from our own fixed labels/statuses (public test targets and
     * their DNS answers — never server data), so they're printed as-is: masking the answers'
     * IPs would hide block-page / 0.0.0.0 answers.
     */
    private fun appendGroup(sb: StringBuilder, results: List<Row>, group: String, title: String) {
        val rows = results.filter { it.group == group }
        if (rows.isEmpty()) return
        sb.appendLine(title)
        val width = rows.maxOf { it.label.length } + 2
        rows.forEach { row ->
            val r = row.result
            sb.appendLine("  " + row.label.padEnd(width) + r.status + "  ${r.ms} ms" + (r.detail?.let { "  $it" } ?: ""))
        }
    }

    private fun appendLog(sb: StringBuilder, title: String, lines: List<String>, clean: (String) -> String, ru: Boolean) {
        sb.appendLine(title)
        if (lines.isEmpty()) sb.appendLine(if (ru) "(пусто)" else "(empty)")
        else lines.forEach { sb.appendLine(clean(it)) }
        sb.appendLine()
    }

    private fun serverSummary(s: ServerProfile): String {
        val params = ShareLinkSecrets.extract(s.vlessUri).params
        val parts = mutableListOf(s.protocol, "transport=${s.transport}", "security=${s.security}")
        params["flow"]?.takeIf { it.isNotBlank() }?.let { parts += "flow=$it" }
        params["fp"]?.takeIf { it.isNotBlank() }?.let { parts += "fp=$it" }
        params["alpn"]?.takeIf { it.isNotBlank() }?.let { parts += "alpn=$it" }
        params["obfs"]?.takeIf { it.isNotBlank() }?.let { parts += "obfs=$it" }
        parts += ReportSanitizer.describeHost(s.address) + ":" + s.port
        if (s.country.isNotBlank()) parts += s.country
        return parts.joinToString(", ")
    }

    /**
     * "https://1.1.1.1/dns-query", "8.8.8.8:53". A custom DoH path → "/…" (may hold an ID); a
     * personal resolver host / IP is masked ([ReportSanitizer.describeDnsHostname]).
     */
    fun describeDnsEntry(address: String, port: Int?): String {
        val a = address.trim()
        val shown = if (a.contains("://")) {
            val scheme = a.substringBefore("://")
            val rest = a.substringAfter("://")
            val hostPort = rest.substringBefore('/')
            val path = rest.substring(hostPort.length)
            "$scheme://" + describeHostPort(hostPort) + when (path) { "", "/" -> ""; "/dns-query" -> path; else -> "/…" }
        } else describeHostPort(a)
        return if (port != null) "$shown:$port" else shown
    }

    /** "host", "host:853", "[v6]:853", bare "v6" → host part through describeDnsHostname. */
    private fun describeHostPort(hp: String): String {
        val (host, suffix) = when {
            hp.startsWith("[") -> hp.substringAfter('[').substringBefore(']') to hp.substringAfter(']', "")
            hp.count { it == ':' } == 1 -> hp.substringBefore(':') to ":" + hp.substringAfter(':')
            else -> hp to ""
        }
        // In a URL a bare tag reads better than "domain a1b2…".
        val shown = ReportSanitizer.describeDnsHostname(host).let { if (it.startsWith("domain ")) "<" + it.removePrefix("domain ") + ">" else it }
        return (if (hp.startsWith("[") && !shown.startsWith("<")) "[$shown]" else shown) + suffix
    }

    private fun dnsList(lp: LinkProperties?): String {
        val dns = lp?.dnsServers.orEmpty()
        if (dns.isEmpty()) return "—"
        return dns.joinToString { ReportSanitizer.maskIp(it.hostAddress ?: "?") }
    }

    private fun hasIpv6(lp: LinkProperties?): Boolean? {
        lp ?: return null
        val addr = lp.linkAddresses.any { it.address is Inet6Address && !it.address.isLinkLocalAddress }
        val route = lp.routes.any { it.destination.address is Inet6Address && it.destination.prefixLength == 0 }
        return addr || route
    }

    private fun transportOf(caps: NetworkCapabilities): String = buildList {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("mobile")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
    }.joinToString("+").ifEmpty { "?" }

    /** System resolver on the underlying network (our app is outside the VPN anyway). */
    private fun directLookup(net: Network?, name: String): TunnelProbes.Result {
        val t0 = System.nanoTime()
        return try {
            val addrs: Array<InetAddress> = net?.getAllByName(name) ?: InetAddress.getAllByName(name)
            val ms = (System.nanoTime() - t0) / 1_000_000
            val v4 = addrs.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
            val v6 = addrs.count { it is Inet6Address }
            TunnelProbes.Result(v4.isNotEmpty() || v6 > 0, "OK", ms, "${v4.size} A${if (v4.isNotEmpty()) ": " + v4.take(2).joinToString() else ""}, $v6 AAAA")
        } catch (e: Exception) {
            TunnelProbes.Result(false, if (e is java.net.UnknownHostException) "dns-fail" else TunnelProbes.classify(e), (System.nanoTime() - t0) / 1_000_000)
        }
    }

    /** TCP + TLS handshake to [host]:443 directly on the underlying network. */
    private fun directTls(net: Network?, host: String): TunnelProbes.Result {
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        return try {
            val addr = (net?.getAllByName(host) ?: InetAddress.getAllByName(host)).first { it is Inet4Address }
            val raw = (net?.socketFactory ?: javax.net.SocketFactory.getDefault()).createSocket()
            raw.connect(InetSocketAddress(addr, 443), DIRECT_TIMEOUT_MS.toInt())
            raw.soTimeout = DIRECT_TIMEOUT_MS.toInt()
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
            ssl.soTimeout = DIRECT_TIMEOUT_MS.toInt()
            ssl.startHandshake()
            runCatching { ssl.close() }
            TunnelProbes.Result(true, "OK", ms())
        } catch (e: NoSuchElementException) {
            TunnelProbes.Result(false, "no IPv4", ms())
        } catch (e: Exception) {
            TunnelProbes.Result(false, if (e is java.net.UnknownHostException) "dns-fail" else TunnelProbes.classify(e), ms())
        }
    }

    private fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun isRussian(context: Context): Boolean {
        val loc = context.resources.configuration.locales.get(0)
        return loc == null || loc.language != "en"
    }
}
