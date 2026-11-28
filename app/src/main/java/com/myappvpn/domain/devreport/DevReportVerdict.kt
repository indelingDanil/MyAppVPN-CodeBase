package com.myappvpn.domain.devreport

/**
 * Verdict rules of the developer report (pure, unit-tested). [verdicts] returns every finding
 * that applies, most important first: the first one is the headline, the rest go to "Также:".
 */
object DevReportVerdict {

    enum class Finding {
        VPN_OFF_NO_INTERNET,
        VPN_OFF,
        TUNNEL_DEAD,
        TUNNEL_DNS_DEAD,
        OWNER_CHECK_DROPS,
        OWNER_CHECK_DEGRADED,
        APP_PATH_NO_INTERNET,
        PRIVATE_DNS_STRICT,
        EXIT_DNS_BROKEN,
        SPLIT_INCLUDE,
        PARTIAL,
        ALL_OK,
    }

    /** Successful / total counts per probe group; total 0 = not run. */
    data class Input(
        /** CONNECTED with a live SOCKS port. */
        val vpnConnected: Boolean,
        val tcpByIpOk: Int = 0,
        val tcpByIpTotal: Int = 0,
        val tcpByDomainOk: Int = 0,
        val tcpByDomainTotal: Int = 0,
        /** null = not run. */
        val httpsTraceOk: Boolean? = null,
        /** DNS queries via the tunnel (UDP ASSOCIATE → :53) that returned NOERROR with addresses. */
        val tunnelDnsOk: Int = 0,
        val tunnelDnsTotal: Int = 0,
        val ownerQueries: Long? = null,
        val ownerDenied: Long? = null,
        /**
         * The owner check switched itself to "allow" for this session (the UID lookup looked broken,
         * OwnerUidServer.ownerCheckDegraded): it no longer drops anything; null = unknown.
         */
        val ownerDegraded: Boolean? = null,
        /** Android Private DNS in strict ("hostname") mode. */
        val privateDnsStrict: Boolean = false,
        /** Split tunnelling in "only selected apps" mode with ≥ 1 app. */
        val splitIncludeApps: Int = 0,
        /** Direct (non-VPN) checks: resolver lookups / TLS connects; total 0 = not run. */
        val directDnsOk: Int = 0,
        val directDnsTotal: Int = 0,
        val directTcpOk: Int = 0,
        val directTcpTotal: Int = 0,
        /** The service's own app-path check (watchdog) currently says "no internet" for apps. */
        val appPathNoInternet: Boolean = false,
    )

    const val OWNER_MIN_DENIED = 5L

    /** Notes: findings that never replace the headline (ALL_OK / PARTIAL stays first). */
    private val NOTES = setOf(Finding.SPLIT_INCLUDE, Finding.OWNER_CHECK_DEGRADED, Finding.APP_PATH_NO_INTERNET)

    /**
     * A large share of owner-check lookups was denied. A degraded check (switched to "allow" after
     * the lookup proved broken) drops nothing any more, whatever its early counters say.
     */
    fun ownerCheckDropsTraffic(queries: Long?, denied: Long?, degraded: Boolean?): Boolean {
        if (degraded == true) return false
        val q = queries ?: return false
        val d = denied ?: return false
        return d >= OWNER_MIN_DENIED && d * 2 >= q
    }

    private val OWNER_DEGRADED = Regex("""\bownerCheckDegraded=(true|false)\b""")

    /**
     * `ownerCheckDegraded=true|false` from MyVpnService.ownerCheckStats(); null = not in the text
     * (check off / no TUN). NB: a plain contains("degraded") would match "ownerCheckDegraded=false".
     */
    fun parseOwnerDegraded(stats: String?): Boolean? =
        stats?.let { OWNER_DEGRADED.find(it)?.groupValues?.get(1)?.toBooleanStrict() }

    fun verdicts(i: Input): List<Finding> {
        val out = ArrayList<Finding>()
        if (!i.vpnConnected) {
            val directRan = i.directDnsTotal + i.directTcpTotal > 0
            val directDead = directRan && i.directDnsOk == 0 && i.directTcpOk == 0
            out += if (directDead) Finding.VPN_OFF_NO_INTERNET else Finding.VPN_OFF
            if (i.privateDnsStrict) out += Finding.PRIVATE_DNS_STRICT
            return out
        }
        val tcpOk = i.tcpByIpOk + i.tcpByDomainOk
        val tcpRan = i.tcpByIpTotal + i.tcpByDomainTotal > 0
        if (tcpRan && tcpOk == 0 && i.httpsTraceOk != true) {
            out += Finding.TUNNEL_DEAD
        } else {
            if (i.tunnelDnsTotal > 0 && i.tunnelDnsOk == 0) out += Finding.TUNNEL_DNS_DEAD
        }
        if (ownerCheckDropsTraffic(i.ownerQueries, i.ownerDenied, i.ownerDegraded)) out += Finding.OWNER_CHECK_DROPS
        if (i.privateDnsStrict) out += Finding.PRIVATE_DNS_STRICT
        if (Finding.TUNNEL_DEAD !in out && i.tcpByIpOk > 0 && i.tcpByDomainTotal > 0 && i.tcpByDomainOk == 0) {
            out += Finding.EXIT_DNS_BROKEN
        }
        if (i.splitIncludeApps > 0) out += Finding.SPLIT_INCLUDE
        if (i.ownerDegraded == true) out += Finding.OWNER_CHECK_DEGRADED
        if (i.appPathNoInternet) out += Finding.APP_PATH_NO_INTERNET
        val hardProblem = out.any { it !in NOTES }
        if (!hardProblem) {
            // By IP: one reachable resolver is enough (a single IP may be filtered by the exit).
            val allOk = (i.tcpByIpTotal == 0 || i.tcpByIpOk > 0) && i.tcpByDomainOk == i.tcpByDomainTotal &&
                i.tunnelDnsOk == i.tunnelDnsTotal && i.httpsTraceOk != false
            // Headline first; notes stay secondary.
            out.add(0, if (allOk) Finding.ALL_OK else Finding.PARTIAL)
        }
        return out
    }

    fun text(f: Finding, ru: Boolean): String {
        fun L(r: String, e: String) = if (ru) r else e
        return when (f) {
            Finding.VPN_OFF_NO_INTERNET -> L(
                "VPN выключен, и интернета нет даже напрямую — проблема в сети или у оператора, не в VPN.",
                "The VPN is off and there is no internet even directly — the network/carrier is the problem, not the VPN."
            )
            Finding.VPN_OFF -> L(
                "VPN выключен: проверены только устройство и сеть. Подключитесь и запустите отчёт ещё раз, чтобы проверить туннель.",
                "The VPN is off: only the device and network were checked. Connect and run the report again to test the tunnel."
            )
            Finding.TUNNEL_DEAD -> L(
                "Туннель не пропускает трафик: сервер не отвечает (ни по IP, ни по домену). Смените сервер.",
                "The tunnel passes no traffic: the server doesn't respond (neither by IP nor by domain). Switch servers."
            )
            Finding.TUNNEL_DNS_DEAD -> L(
                "DNS через туннель не отвечает: соединения по IP работают, а запросы на :53 (путь приложений) — нет. Приложения не могут узнать адреса сайтов.",
                "DNS through the tunnel doesn't answer: connections by IP work, but :53 queries (the apps' path) don't. Apps can't resolve site addresses."
            )
            Finding.OWNER_CHECK_DROPS -> L(
                "TCP-соединения режутся проверкой владельца сокета: большая доля запросов отклонена (см. «Проверка владельца»).",
                "TCP connections are dropped by the socket-owner check: a large share of queries was denied (see \"Owner check\")."
            )
            Finding.PRIVATE_DNS_STRICT -> L(
                "Private DNS в строгом режиме обходит VPN: Android шлёт DNS напрямую на свой сервер. Выключите: Настройки → Сеть → Частный DNS → Выкл/Автоматически.",
                "Private DNS in strict mode bypasses the VPN: Android sends DNS straight to its own server. Turn it off: Settings → Network → Private DNS → Off/Automatic."
            )
            Finding.EXIT_DNS_BROKEN -> L(
                "Сервер не открывает сайты по имени (соединения по IP работают) — у сервера не работает DNS. Смените сервер.",
                "The server can't open sites by name (connections by IP work) — DNS on the server side is broken. Switch servers."
            )
            Finding.OWNER_CHECK_DEGRADED -> L(
                "Проверка владельца сокета на этом устройстве не работает (Android не отдаёт владельца соединения) и переключена в режим «пропускать»: соединения не режутся, но защита от чужих приложений, привязанных к VPN, ослаблена.",
                "The socket-owner check doesn't work on this device (Android doesn't report the connection owner) and switched to \"allow\": nothing is dropped, but protection against other apps bound to the VPN is weaker."
            )
            Finding.APP_PATH_NO_INTERNET -> L(
                "Фоновая проверка пути приложений (DNS через 172.19.0.2 + TLS) говорит «нет интернета» — см. «Проверка пути приложений». Если остальные проверки прошли, сбой был временным.",
                "The background app-path check (DNS via 172.19.0.2 + TLS) says \"no internet\" — see \"App-path check\". If the other checks passed, the failure was temporary."
            )
            Finding.SPLIT_INCLUDE -> L(
                "Включён режим «только выбранные приложения»: остальные приложения идут мимо VPN. Проверьте, что нужное приложение (браузер) в списке.",
                "\"Only selected apps\" mode is on: other apps bypass the VPN. Make sure the app you need (browser) is in the list."
            )
            Finding.PARTIAL -> L(
                "Туннель работает частично: часть проверок не прошла (см. «Проверки через туннель»).",
                "The tunnel works partially: some checks failed (see \"Checks through the tunnel\")."
            )
            Finding.ALL_OK -> L(
                "Всё работает: через туннель открываются сайты по IP и по имени, DNS отвечает.",
                "Everything works: sites open through the tunnel by IP and by name, DNS answers."
            )
        }
    }
}
