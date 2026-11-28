package com.myappvpn.util

import com.myappvpn.data.model.VlessConfig
import org.json.JSONArray
import org.json.JSONObject

object XrayConfigBuilder {

    /**
     * Observatory probe target. Xray 26.11.9 counts ANY HTTP answer as success (burst/ping.go
     * MeasureDelay checks no status code) and HEAD reads no body, so this only proves "the server
     * forwards HTTPS to a well-known host": a tiny, unthrottled Google endpoint (Xray's own default
     * is the same generate_204, healthping.go:64; sing-box / mihomo urltest use it too). t.me was
     * dropped: heavy and throttled in RU, it failed every probe even on good servers.
     */
    const val PROBE_URL = "https://www.gstatic.com/generate_204"

    /** Loopback + TUN subnet destinations that proxy clients must never reach through Xray. */
    val LOCAL_BLOCK_IPS = listOf("127.0.0.0/8", "::1/128", "172.19.0.0/30", "fdfe:dcba:9876::/126")
    const val RULE_TAG_LOCAL_BLOCK = "local-block"
    const val RULE_TAG_LOCAL_BLOCK_DOMAIN = "local-block-domain"
    const val RULE_TAG_HOTSPOT_PRIVATE_BLOCK = "hotspot-private-block"
    const val RULE_TAG_HOTSPOT_SELF_BLOCK = "hotspot-self-block"
    const val RULE_TAG_HOTSPOT_OFFNET_BLOCK = "hotspot-offnet-block"

    /** OpenFlux only: push-notification (FCM) traffic → direct, never through the bridge. */
    const val RULE_TAG_OPENFLUX_PUSH_DOMAIN = "openflux-push-domain"
    const val RULE_TAG_OPENFLUX_PUSH_PORT = "openflux-push-port"
    internal val PUSH_DIRECT_DOMAINS = listOf(
        "domain:mtalk.google.com",
        "regexp:^alt[0-9]+-mtalk\\.google\\.com$",
        "domain:mtalk4.google.com",
    )
    internal const val PUSH_DIRECT_PORTS = "5228-5230"

    /**
     * Placeholder listen path of the API inbound in config TEMPLATES. The VPN service always
     * rewrites it to the real socket in the app's private files dir (MyVpnService.prepareConfig).
     */
    const val API_SOCKET_PLACEHOLDER = "/xray-api.sock"

    /**
     * Local control API inbound (dokodemo-door → the "api" handler), listening on a Unix domain
     * socket at [socketPath] instead of a loopback TCP port: a socket file inside the app's
     * private data dir can't be opened by other apps (Linux DAC + per-app SELinux), while any
     * app could connect to a 127.0.0.1 port and drive RoutingService (AddRule / balancer
     * override — e.g. route the tunnel to "direct"). `network: unix` makes Xray create the UDS
     * worker; a fixed `port` keeps dokodemo-door from parsing a port out of the socket address.
     */
    fun apiInbound(socketPath: String): JSONObject = JSONObject().apply {
        put("tag", "api")
        put("listen", socketPath)
        put("protocol", "dokodemo-door")
        put("settings", JSONObject().apply {
            put("address", "127.0.0.1")
            put("port", 1)
            put("network", "unix")
        })
    }

    /**
     * Sniffing for the proxy inbounds (tun2socks socks + hotspot socks/http). Names checked
     * against Xray v26.11.9 infra/conf/xray.go SniffingConfig.
     *
     * `routeOnly: false` — the destination is REPLACED by the sniffed domain (HTTP Host / TLS SNI /
     * QUIC SNI), so the exit resolves it (v2rayNG / sing-box clients do the same). Apps then work
     * even when the IP they got from the in-tunnel resolver is stale, wrong for the exit's region
     * or came from their own DNS — the "connected but no internet" case on RU mobile whitelists.
     *
     * `ipsExcluded`: private / loopback / TUN-subnet destinations are never overridden — the
     * IP-based rules (geoip:private → direct, local-block, hotspot-private-block) must keep seeing
     * the real IP (a LAN host with a public SNI would otherwise go to the exit).
     * `domainsExcluded` (substring match): endpoints that break when re-resolved by name — Apple
     * push (certificate/SNI mismatch) and Xiaomi "Mijia Cloud" (bogus SNI), as in the Xray docs.
     */
    fun sniffing(): JSONObject = JSONObject().apply {
        put("enabled", true)
        put("destOverride", JSONArray().apply {
            put("http")
            put("tls")
            put("quic")
        })
        put("routeOnly", false)
        put("ipsExcluded", JSONArray().apply {
            put("geoip:private")
            LOCAL_BLOCK_IPS.forEach { put(it) }
        })
        put("domainsExcluded", JSONArray().apply {
            SNIFF_DOMAINS_EXCLUDED.forEach { put(it) }
        })
    }

    val SNIFF_DOMAINS_EXCLUDED = listOf("courier.push.apple.com", "Mijia Cloud")

    /**
     * Builds a minimal but complete xray JSON config for VLESS with various transport types.
     * Inbound: SOCKS5 on 127.0.0.1:socksPort (ALWAYS loopback — hotspot sharing adds its own
     * dedicated inbounds bound to the hotspot IP, see MyVpnService.prepareConfig).
     * Outbound: VLESS to remote server
     * No loopback HTTP inbound: nothing in the app uses it (tun2socks, in-tunnel refresh and
     * micro-tests all go through SOCKS), and every extra local listener is one more probe target.
     * [socksAccount] — optional user/password for the SOCKS inbound (micro-tests); the VPN
     * service injects its session credentials itself.
     */
    fun build(
        config: VlessConfig,
        socksPort: Int = 10808,
        socksAccount: Pair<String, String>? = null,
    ): String {
        val listenAddr = "127.0.0.1"
        val root = JSONObject()

        // Log — access log disabled: it would record every destination the user visits.
        root.put("log", JSONObject().apply {
            put("loglevel", "warning")
            put("access", "none")
        })

        // DNS — DoH resolver (encrypted; IP-based URLs avoid the bootstrap problem), added at the
        // end by DnsConfigInjector.applyDefaults (parallel DoH + plain-UDP fallback, all through
        // the proxy). App DNS on :53 is hijacked to this resolver via the dns-out outbound + the
        // port-53 routing rule below, so the ISP never sees plaintext DNS.

        // Inbounds
        root.put("inbounds", JSONArray().apply {
            // SOCKS5 inbound
            put(JSONObject().apply {
                put("tag", "socks")
                put("port", socksPort)
                put("listen", listenAddr)
                put("protocol", "socks")
                put("sniffing", sniffing())
                put("settings", JSONObject().apply {
                    if (socksAccount != null) {
                        put("auth", "password")
                        put("accounts", JSONArray().apply {
                            put(JSONObject().apply {
                                put("user", socksAccount.first)
                                put("pass", socksAccount.second)
                            })
                        })
                    } else {
                        put("auth", "noauth")
                    }
                    put("udp", true)
                    put("ip", listenAddr)
                })
            })
        })

        // Outbounds
        root.put("outbounds", JSONArray().apply {
            // VLESS outbound
            put(buildProxyOutbound(config))
            // DNS outbound — answers hijacked :53 queries via the DoH resolver (dns{} above)
            put(JSONObject().apply {
                put("tag", "dns-out")
                put("protocol", "dns")
            })
            // Direct outbound (for bypassed traffic)
            put(JSONObject().apply {
                put("tag", "direct")
                put("protocol", "freedom")
                put("settings", JSONObject())
            })
            // Block outbound
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
                put("settings", JSONObject().apply {
                    put("response", JSONObject().apply { put("type", "none") })
                })
            })
        })

        // Routing
        root.put("routing", JSONObject().apply {
            put("domainStrategy", "IPIfNonMatch")
            put("rules", JSONArray().apply {
                // Hijack ALL DNS (:53, udp+tcp) to the DoH resolver — the untrusted exit
                // must never see or be able to spoof plaintext DNS. MUST precede catch-alls.
                put(JSONObject().apply {
                    put("type", "field")
                    put("port", 53)
                    put("network", "tcp,udp")
                    put("outboundTag", "dns-out")
                })
                // Block private IPs from going through proxy
                put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "direct")
                    put("ip", JSONArray().apply {
                        put("geoip:private")
                    })
                })
            })
        })

        applyLocalBlockRules(root)
        DnsConfigInjector.applyDefaults(root)   // last, like prepareConfig: dns-internal rule first
        return root.toString(2)
    }

    /**
     * Per-pool knowledge the app has and Xray doesn't, for [buildBalancer]. Indices are proxy-N.
     *
     * @param fallbackIndex balancer `fallbackTag` target — the best recently verified pool server
     *   (ConfigRepository.balancerHints). Null / out of range / a quarantine blackhole → the first
     *   real member.
     * @param verifiedIndices pool servers with a fresh "verified working" stamp; the others get
     *   [COST_UNVERIFIED]. Null = unknown → no unverified penalty at all.
     */
    data class BalancerHints(
        val fallbackIndex: Int? = null,
        val verifiedIndices: Set<Int>? = null,
        /**
         * Observe (probe) only the first N pool members — the pool is ordered best-first — so
         * Xray's initial all-at-once Check fires N handshakes instead of the whole pool. Members
         * ≥ N get "spare-N" tags ([memberTag]): still pinnable via `bo`, never probed, never
         * picked by leastLoad. Null (default) = observe every member, all tagged "proxy-N".
         * Enable only once every tag consumer (service pins / tag parsing, log classifier,
         * XrayPoolPreflight members) goes through [memberTag] / [memberIndex].
         */
        val probeGroupSize: Int? = null,
    )

    // ── Auto balancer tuning (checked against Xray v26.11.9 app/observatory/burst + app/router) ──
    // burstObservatory (healthping.go): a round lasts INTERVAL×SAMPLING (:95) and probes every
    // observed outbound SAMPLING times at random moments inside it (:184) — on average one probe
    // per outbound per INTERVAL, no fixed cadence for DPI to spot. The first round starts right at
    // launch (:109-126) next to the one-shot initial Check (:100-107), which probes ALL subjects
    // at once (no concurrency limit). The ring keeps SAMPLING results (:247), valid for 2 rounds
    // (:246). Every probe is a fresh connection (keep-alive off, ping.go newHTTPClient).
    // 2m×3: one probe per server per 2 min — half the old 1m×4 traffic and radio wake-ups; a
    // 3-slot ring forgets a failure after 3 newer probes. After a failed initial Check a good
    // server gets its next probe ~1.5 min later on average (first of 3 uniform picks in 6 min).
    const val BURST_INTERVAL = "2m"
    const val BURST_SAMPLING = 3
    // One probe = fresh TCP + server handshake (REALITY/TLS) + TLS to gstatic + HEAD; 4s was too
    // tight on weak 4G, above all during the all-at-once initial Check. Same budget is used for the
    // direct connectivity check below (healthping.go:278-281).
    const val BURST_TIMEOUT = "8s"
    /**
     * Fetched DIRECTLY by the Xray process (outside the TUN) only after a failed probe: if this
     * fails too, the local network is down and the failure is NOT counted against the server
     * (healthping.go:196-203; the 0 result is dropped at :220).
     * ya.ru: reachable on RU mobile whitelists (where gstatic / Cloudflare may not be).
     */
    const val CONNECTIVITY_CHECK_URL = "https://ya.ru/"
    // leastLoad (strategy_leastload.go shouldSelectNode :327-342): one node (stable exit IP). A node
    // qualifies when alive (≥1 success in the window, burstobserver.go:44), its AVERAGE probe time
    // < MAX_RTT (:332) and failed/all ≤ TOLERANCE (:338 drops only on "> tolerance"; untested and
    // expired slots don't count, healthping_result.go:89-107). 0.5 over a 3-slot ring: one failed
    // probe (e.g. the start-up stampede) plus ONE later success re-qualifies a node (1/2); the old
    // 0.25 over 4 slots needed three successes. Two failures of the last three still drop it.
    // Costs scale the sort key (RTT deviation) by √cost.
    const val LEAST_LOAD_EXPECTED = 1
    const val LEAST_LOAD_MAX_RTT = "4s"
    const val LEAST_LOAD_TOLERANCE = 0.5
    const val COST_HYSTERIA2 = 1.5
    const val COST_UNVERIFIED = 2.0

    /** Tag prefix of observed balancer members ("proxy-N"); also the observatory subjectSelector. */
    const val MEMBER_PREFIX = "proxy-"
    /**
     * Tag prefix of pool members outside the probe group ([BalancerHints.probeGroupSize]). Must
     * not start with [MEMBER_PREFIX]: Xray selectors are plain prefixes (outbound.go Manager.Select).
     */
    const val SPARE_PREFIX = "spare-"

    /** Outbound tag of pool member [index]: "proxy-N", or "spare-N" outside a probe group. */
    fun memberTag(index: Int, probeGroupSize: Int? = null): String =
        if (probeGroupSize != null && index >= probeGroupSize) "$SPARE_PREFIX$index" else "$MEMBER_PREFIX$index"

    /** Pool index of a member tag ("proxy-7" → 7, "spare-17" → 17); null for any other tag. */
    fun memberIndex(tag: String?): Int? = when {
        tag == null -> null
        tag.startsWith(MEMBER_PREFIX) -> tag.removePrefix(MEMBER_PREFIX).toIntOrNull()
        tag.startsWith(SPARE_PREFIX) -> tag.removePrefix(SPARE_PREFIX).toIntOrNull()
        else -> null
    }?.takeIf { it >= 0 }

    /**
     * Pool members of a built balancer config ([buildBalancer], also after
     * XrayPoolPreflight.quarantine) that are blackholes — servers that couldn't be emitted and
     * would swallow all traffic. Never pin / re-pin / fall back to these. Empty on a parse error.
     */
    fun blackholeMemberTags(configJson: String): Set<String> = try {
        val outs = JSONObject(configJson).optJSONArray("outbounds") ?: JSONArray()
        (0 until outs.length()).mapNotNull { outs.optJSONObject(it) }
            .filter { memberIndex(it.optString("tag")) != null && it.optString("protocol") == "blackhole" }
            .mapTo(LinkedHashSet()) { it.optString("tag") }
    } catch (_: Exception) {
        emptySet()
    }

    /**
     * Builds a balancer config: one outbound per server (tags [memberTag]: "proxy-0"…"proxy-N"), a
     * burstObservatory that probes the "proxy-" members via real HTTPS requests, and routing through
     * a balancer with the `leastLoad` strategy (see [balancerJson]). The app normally PINS the
     * balancer (`xray api bo`) and only reads its pick (`bi` "Selects") to choose a re-pin target;
     * the strategy alone routes while nothing is pinned (start-up, API disabled).
     */
    fun buildBalancer(
        configs: List<VlessConfig>,
        socksPort: Int = 10808,
        apiSocketPath: String = API_SOCKET_PLACEHOLDER,
        hints: BalancerHints = BalancerHints(),
    ): String {
        val listenAddr = "127.0.0.1"   // always loopback (hotspot inbounds are added separately)
        val root = JSONObject()

        root.put("log", JSONObject().apply {
            put("loglevel", "warning")
            put("access", "none")
        })

        // DNS: DnsConfigInjector.applyDefaults at the end (needs outbounds + balancer).

        // Local control API — RoutingService only (balancer override `bo` / info `bi`: the app
        // pins the balancer to a chosen proxy without restarting Xray). ObservatoryService is not
        // exposed: the bundled `xray api` CLI has no command for it (reading GetOutboundStatus
        // would need an in-app gRPC client — future work). Reachable only via the Unix socket at
        // [apiSocketPath] in the app's private dir (see [apiInbound]), never a TCP port.
        root.put("api", JSONObject().apply {
            put("tag", "api")
            put("services", JSONArray().apply {
                put("RoutingService")
            })
        })

        root.put("inbounds", JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "socks")
                put("port", socksPort)
                put("listen", listenAddr)
                put("protocol", "socks")
                put("sniffing", sniffing())
                put("settings", JSONObject().apply {
                    put("auth", "noauth")
                    put("udp", true)
                    put("ip", listenAddr)
                })
            })
            // API inbound (dokodemo-door on a private Unix socket); carries `xray api` gRPC calls.
            put(apiInbound(apiSocketPath))
        })

        // One outbound per server, tagged proxy-0 … proxy-N ([memberTag]). One server that can't be
        // built or fails the last-line value check must not take the whole pool down (Xray refuses —
        // or panics on — the entire config): it becomes a same-tag blackhole instead.
        val group = probeGroup(configs, hints)
        val members = configs.mapIndexed { index, cfg -> guardedProxyOutbound(cfg, memberTag(index, group)) }
        val blackholes = members.indices.filterTo(HashSet()) { members[it].optString("protocol") == "blackhole" }
        // Xray's default handler is the FIRST outbound (proxyman/outbound: the first added handler);
        // it carries traffic routed to a missing tag. Keep it a real server, never a quarantine
        // blackhole: the first healthy member goes first (tags, hence indices, are unchanged).
        val firstHealthy = members.indices.firstOrNull { it !in blackholes } ?: 0
        root.put("outbounds", JSONArray().apply {
            if (members.isNotEmpty()) put(members[firstHealthy])
            members.forEachIndexed { index, o -> if (index != firstHealthy) put(o) }
            // DNS outbound — answers hijacked :53 queries via the DoH resolver (dns{} above)
            put(JSONObject().apply {
                put("tag", "dns-out")
                put("protocol", "dns")
            })
            put(JSONObject().apply {
                put("tag", "direct")
                put("protocol", "freedom")
                put("settings", JSONObject())
            })
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
                put("settings", JSONObject().apply {
                    put("response", JSONObject().apply { put("type", "none") })
                })
            })
        })

        // burstObservatory (replaces `observatory`: Xray registers both as THE observatory
        // feature, so only one may exist). See [PROBE_URL] / [burstObservatoryJson].
        root.put("burstObservatory", burstObservatoryJson())

        // Routing: private → direct; everything else → balancer (leastLoad)
        root.put("routing", JSONObject().apply {
            put("domainStrategy", "IPIfNonMatch")
            put("balancers", JSONArray().apply { put(balancerJson(configs, hints, blackholes)) })
            put("rules", JSONArray().apply {
                // API calls (loopback dokodemo-door) → api handler. MUST be first.
                put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", JSONArray().apply { put("api") })
                    put("outboundTag", "api")
                })
                // Hijack ALL DNS (:53, udp+tcp) → DoH resolver. Before private/balancer catch-alls.
                put(JSONObject().apply {
                    put("type", "field")
                    put("port", 53)
                    put("network", "tcp,udp")
                    put("outboundTag", "dns-out")
                })
                put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "direct")
                    put("ip", JSONArray().apply { put("geoip:private") })
                })
                put(JSONObject().apply {
                    put("type", "field")
                    put("network", "tcp,udp")
                    put("balancerTag", "balancer")
                })
            })
        })

        applyLocalBlockRules(root)
        DnsConfigInjector.applyDefaults(root)   // last, like prepareConfig: dns-internal rule first
        return root.toString(2)
    }

    /** [BalancerHints.probeGroupSize] when it actually splits the pool, else null (all observed). */
    private fun probeGroup(configs: List<VlessConfig>, hints: BalancerHints): Int? =
        hints.probeGroupSize?.takeIf { it in 1 until configs.size }

    /**
     * `burstObservatory` for [buildBalancer]: randomized generate_204 HEAD probes of every
     * "proxy-" member ("spare-" members of a probe group are not observed).
     *
     * Start-up stampede trade-off: Xray's initial Check probes every subject at once. Without a
     * probe group that is the whole pool (up to 50 parallel handshakes on weak 4G → correlated
     * false failures); the 8s timeout, the connectivity check (a choked link fails it too → not
     * counted) and tolerance 0.5 (one later success re-qualifies) absorb most of it. A probe group
     * caps it at N, at the price that only those N can ever be leastLoad's pick — the rest are
     * reachable only by an app pin (`bo`).
     */
    fun burstObservatoryJson(): JSONObject = JSONObject().apply {
        put("subjectSelector", JSONArray().apply { put(MEMBER_PREFIX) })
        put("pingConfig", JSONObject().apply {
            put("destination", PROBE_URL)
            put("connectivity", CONNECTIVITY_CHECK_URL)
            put("interval", BURST_INTERVAL)
            put("sampling", BURST_SAMPLING)
            put("timeout", BURST_TIMEOUT)
            put("httpMethod", "HEAD")
        })
    }

    /**
     * The Auto balancer (Xray v26.11.9 semantics):
     *  - `leastLoad` sorts qualified nodes by RTT deviation × √cost (then average RTT) and, with
     *    `expected: 1` and no `baselines`, always returns the single best one — no per-connection
     *    dice roll, so banks / captchas see one exit IP. Baselines would make it pick randomly
     *    among every node under the baseline, so they are deliberately not set.
     *  - qualified = alive (≥1 successful probe in the window), average probe time < `maxRTT`,
     *    failed/all ≤ `tolerance`.
     *  - `fallbackTag` is used only when there is no override AND nothing qualifies (all dead,
     *    or no probe finished yet right after start). Without it Xray falls through to the
     *    default handler = the first outbound. Never "direct", never a [blackholes] member:
     *    hints.fallbackIndex if it is a real server, else the first real one (index 0 only when
     *    every member is a blackhole).
     *  - An override set via `xray api bo` wins over all of this (Balancer.PickOutbound), and
     *    `bi` "Selects" lists the strategy's pick (GetPrincipleTarget) — same shape as leastPing.
     *  - With a probe group, "spare-N" members are in the selector (`bi` lists them, `bo` may pin
     *    them) but never observed, so leastLoad never picks them (getNodes ranks observed tags only).
     *
     * @param blackholes pool indices emitted as quarantine blackholes.
     */
    fun balancerJson(
        configs: List<VlessConfig>,
        hints: BalancerHints = BalancerHints(),
        blackholes: Set<Int> = emptySet(),
    ): JSONObject {
        val group = probeGroup(configs, hints)
        val fallback = hints.fallbackIndex?.takeIf { it in configs.indices && it !in blackholes }
            ?: configs.indices.firstOrNull { it !in blackholes }
            ?: 0
        return JSONObject().apply {
            put("tag", "balancer")
            put("selector", JSONArray().apply {
                put(MEMBER_PREFIX)
                if (group != null) put(SPARE_PREFIX)
            })
            put("fallbackTag", memberTag(fallback, group))
            put("strategy", JSONObject().apply {
                put("type", "leastLoad")
                put("settings", JSONObject().apply {
                    put("expected", LEAST_LOAD_EXPECTED)
                    put("maxRTT", LEAST_LOAD_MAX_RTT)
                    put("tolerance", LEAST_LOAD_TOLERANCE)
                    val costs = leastLoadCosts(configs, hints)
                    if (costs.length() > 0) put("costs", costs)
                })
            })
        }
    }

    /**
     * leastLoad `costs`, one regexp entry per distinct cost. Exact anchored tags: a plain `match`
     * is a substring test in Xray (WeightManager), so "proxy-1" would also hit proxy-10…19.
     */
    private fun leastLoadCosts(configs: List<VlessConfig>, hints: BalancerHints): JSONArray {
        val byCost = sortedMapOf<Double, MutableList<Int>>()
        val observed = probeGroup(configs, hints) ?: configs.size   // spares are never ranked
        configs.forEachIndexed { i, cfg ->
            if (i >= observed) return@forEachIndexed
            var cost = 1.0
            if (cfg.isHysteria2) cost *= COST_HYSTERIA2
            if (hints.verifiedIndices != null && i !in hints.verifiedIndices) cost *= COST_UNVERIFIED
            if (cost != 1.0) byCost.getOrPut(cost) { mutableListOf() }.add(i)
        }
        return JSONArray().apply {
            byCost.forEach { (cost, idx) ->
                put(JSONObject().apply {
                    put("regexp", true)
                    put("match", "^proxy-(${idx.joinToString("|")})$")
                    put("value", cost)
                })
            }
        }
    }

    /**
     * OpenFlux (Beta) chain: the same loopback inbound as [build] (socks; the service
     * injects auth / rewrites ports), but the "proxy" outbound is a SOCKS5 client to the local
     * OpenFlux bridge (127.0.0.1:[bridgePort], user/pass auth), which tunnels TCP through the
     * user's PHP exit.
     *
     * The bridge carries TCP CONNECT only, so UDP (QUIC, plain DNS to non-53 ports…) is blocked
     * right away → apps fall back to TCP fast instead of timing out. App DNS on :53 is still
     * hijacked to the DoH resolver (dns-out), whose HTTPS requests egress via "proxy" (the tag
     * [DnsConfigInjector] routes the dns-internal resolver to). The outbound tag MUST stay "proxy".
     */
    fun buildSocksChain(
        socksPort: Int,
        bridgePort: Int,
        bridgeUser: String,
        bridgePass: String,
    ): String {
        val listenAddr = "127.0.0.1"
        val root = JSONObject()

        root.put("log", JSONObject().apply {
            put("loglevel", "warning")
            put("access", "none")
        })

        // DNS: DoH only (TCP 443 → through the bridge) — DnsConfigInjector.applyDefaults at the
        // end sees the socks "proxy" outbound and skips the plain-UDP fallback (dead here).

        root.put("inbounds", JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "socks")
                put("port", socksPort)
                put("listen", listenAddr)
                put("protocol", "socks")
                // Sniffed domain → SOCKS5 CONNECT by name (the bridge supports ATYP domain), so the
                // OpenFlux exit resolves it. UDP (incl. QUIC) is still blocked by the rule below.
                put("sniffing", sniffing())
                put("settings", JSONObject().apply {
                    put("auth", "noauth")   // the service injects the session credentials
                    put("udp", true)        // tun2socks needs UDP ASSOCIATE (DNS :53 → dns-out)
                    put("ip", listenAddr)
                })
            })
        })

        root.put("outbounds", JSONArray().apply {
            // First outbound = default route.
            put(JSONObject().apply {
                put("tag", "proxy")
                put("protocol", "socks")
                put("settings", JSONObject().apply {
                    put("servers", JSONArray().apply {
                        put(JSONObject().apply {
                            put("address", "127.0.0.1")
                            put("port", bridgePort)
                            put("users", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("user", bridgeUser)
                                    put("pass", bridgePass)
                                })
                            })
                        })
                    })
                })
            })
            put(JSONObject().apply {
                put("tag", "dns-out")
                put("protocol", "dns")
            })
            put(JSONObject().apply {
                put("tag", "direct")
                put("protocol", "freedom")
                put("settings", JSONObject())
            })
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
                put("settings", JSONObject().apply {
                    put("response", JSONObject().apply { put("type", "none") })
                })
            })
        })

        root.put("routing", JSONObject().apply {
            put("domainStrategy", "IPIfNonMatch")
            put("rules", JSONArray().apply {
                // Hijack ALL DNS (:53) → DoH resolver. MUST precede the UDP block below.
                put(JSONObject().apply {
                    put("type", "field")
                    put("port", 53)
                    put("network", "tcp,udp")
                    put("outboundTag", "dns-out")
                })
                put(JSONObject().apply {
                    put("type", "field")
                    put("outboundTag", "direct")
                    put("ip", JSONArray().apply { put("geoip:private") })
                })
                // Push notifications (Google FCM) → direct, bypassing the bridge: the exit only
                // dials 80/443, FCM lives on mtalk.google.com:5228-5230 (443 only as a rare
                // fallback), so under the chain no app ever got a push. Two rules (Xray ANDs the
                // fields of one rule): sniffed FCM host names on any port, and any TCP to
                // 5228-5230 (IP-only FCM sockets, OEM push on the same ports). Our own package is
                // outside the TUN, so these freedom sockets can't loop back into it.
                put(JSONObject().apply {
                    put("type", "field")
                    put("ruleTag", RULE_TAG_OPENFLUX_PUSH_DOMAIN)
                    put("network", "tcp")
                    put("domain", JSONArray().apply { PUSH_DIRECT_DOMAINS.forEach { put(it) } })
                    put("outboundTag", "direct")
                })
                put(JSONObject().apply {
                    put("type", "field")
                    put("ruleTag", RULE_TAG_OPENFLUX_PUSH_PORT)
                    put("network", "tcp")
                    put("port", PUSH_DIRECT_PORTS)
                    put("outboundTag", "direct")
                })
                // The bridge is TCP-only: drop UDP immediately (QUIC → TCP fallback).
                put(JSONObject().apply {
                    put("type", "field")
                    put("network", "udp")
                    put("outboundTag", "block")
                })
            })
        })

        applyLocalBlockRules(root)
        DnsConfigInjector.applyDefaults(root)   // last, like prepareConfig: dns-internal rule first
        return root.toString(2)
    }

    /**
     * Kill-switch config: the SAME loopback SOCKS inbound (session port — the service injects
     * auth) but a single blackhole outbound. Keeps our local port bound while the session is
     * BLOCKED, so no other local app can grab it and receive tun2socks traffic (with our
     * credentials); every connection is simply dropped. No control API here: nothing pins a
     * balancer while BLOCKED, and RoutingService would only be an extra attack surface.
     */
    fun buildBlackhole(socksPort: Int): String {
        val root = JSONObject()
        root.put("log", JSONObject().apply {
            put("loglevel", "warning")
            put("access", "none")
        })
        root.put("inbounds", JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "socks")
                put("port", socksPort)
                put("listen", "127.0.0.1")
                put("protocol", "socks")
                put("settings", JSONObject().apply {
                    put("auth", "noauth")
                    put("udp", true)
                    put("ip", "127.0.0.1")
                })
            })
        })
        root.put("outbounds", JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
                put("settings", JSONObject().apply {
                    put("response", JSONObject().apply { put("type", "none") })
                })
            })
        })
        root.put("routing", JSONObject().apply {
            put("rules", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "field")
                    put("network", "tcp,udp")
                    put("outboundTag", "block")
                })
            })
        })
        return root.toString(2)
    }

    /**
     * Idempotently inserts the "never reach the phone's loopback / TUN subnet" block rules,
     * right AFTER the api inboundTag rule (if any) and therefore before DNS hijack and the
     * geoip:private→direct rule. With [hotspotInboundTags] non-empty, also blocks every private
     * destination (phone LAN/loopback) for those inbounds. Ensures a "block" outbound exists.
     *
     * With [hotspotIp] set (and hotspot tags), the FIRST of our rules blackholes every hotspot
     * connection that doesn't come from a hotspot client: sources = the phone's own hotspot
     * address, loopback, and everything outside the hotspot subnet ([hotspotIp]/[hotspotPrefix]
     * — this covers the phone's other addresses: mobile data, Wi-Fi client, TUN). The hotspot
     * HTTP inbound has no auth (Android's Wi-Fi proxy can't do it), so without this any app on
     * the phone outside the tunnel (split-tunnel INCLUDE mode) could CONNECT through it and learn
     * the VPN exit IP. Real hotspot clients connect from other subnet addresses and keep working.
     */
    fun applyLocalBlockRules(
        root: JSONObject,
        hotspotInboundTags: List<String> = emptyList(),
        hotspotIp: String? = null,
        hotspotPrefix: Int = 24,
    ) {
        val ourTags = setOf(
            RULE_TAG_LOCAL_BLOCK, RULE_TAG_LOCAL_BLOCK_DOMAIN, RULE_TAG_HOTSPOT_PRIVATE_BLOCK,
            RULE_TAG_HOTSPOT_SELF_BLOCK, RULE_TAG_HOTSPOT_OFFNET_BLOCK,
        )
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val old = routing.optJSONArray("rules") ?: JSONArray()
        val kept = ArrayList<Any>()
        for (i in 0 until old.length()) {
            val r = old.opt(i)
            if (r is JSONObject && r.optString("ruleTag") in ourTags) continue
            kept.add(r)
        }
        // Insert after the last rule routing the api inbound (keeps the API working).
        var insertAt = 0
        kept.forEachIndexed { idx, r ->
            if (r is JSONObject && r.optString("outboundTag") == "api") insertAt = idx + 1
        }
        val ours = ArrayList<JSONObject>()
        if (hotspotInboundTags.isNotEmpty() && hotspotIp != null) {
            val tags = JSONArray().apply { hotspotInboundTags.forEach { put(it) } }
            // 1) The phone itself: its hotspot address + loopback.
            ours.add(JSONObject().apply {
                put("type", "field")
                put("ruleTag", RULE_TAG_HOTSPOT_SELF_BLOCK)
                put("inboundTag", tags)
                put("sourceIP", JSONArray().apply {
                    put("$hotspotIp/32")
                    put("127.0.0.0/8")
                    put("::1/128")
                })
                put("outboundTag", "block")
            })
            // 2) Anything outside the hotspot subnet (the phone's other interfaces, IPv6).
            val offNet = ipv4SubnetComplement(hotspotIp, hotspotPrefix)
            if (offNet != null) {
                ours.add(JSONObject().apply {
                    put("type", "field")
                    put("ruleTag", RULE_TAG_HOTSPOT_OFFNET_BLOCK)
                    put("inboundTag", JSONArray().apply { hotspotInboundTags.forEach { put(it) } })
                    put("sourceIP", JSONArray().apply {
                        offNet.forEach { put(it) }
                        put("::/0")
                    })
                    put("outboundTag", "block")
                })
            }
        }
        ours.add(JSONObject().apply {
            put("type", "field")
            put("ruleTag", RULE_TAG_LOCAL_BLOCK)
            put("ip", JSONArray().apply { LOCAL_BLOCK_IPS.forEach { put(it) } })
            // Except :53 — the TUN's placeholder resolver (172.19.0.2 / fdfe:dcba:9876::2) lives in
            // the blocked subnet; DNS to it must fall through to the port-53 → dns-out hijack.
            put("port", "0-52,54-65535")
            put("outboundTag", "block")
        })
        ours.add(JSONObject().apply {
            put("type", "field")
            put("ruleTag", RULE_TAG_LOCAL_BLOCK_DOMAIN)
            put("domain", JSONArray().apply { put("full:localhost") })
            put("outboundTag", "block")
        })
        if (hotspotInboundTags.isNotEmpty()) {
            ours.add(JSONObject().apply {
                put("type", "field")
                put("ruleTag", RULE_TAG_HOTSPOT_PRIVATE_BLOCK)
                put("inboundTag", JSONArray().apply { hotspotInboundTags.forEach { put(it) } })
                put("ip", JSONArray().apply { put("geoip:private") })
                put("outboundTag", "block")
            })
        }
        kept.addAll(insertAt, ours)
        routing.put("rules", JSONArray().apply { kept.forEach { put(it) } })

        val outs = root.optJSONArray("outbounds") ?: JSONArray().also { root.put("outbounds", it) }
        val hasBlock = (0 until outs.length()).any { outs.optJSONObject(it)?.optString("tag") == "block" }
        if (!hasBlock) {
            outs.put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
                put("settings", JSONObject().apply {
                    put("response", JSONObject().apply { put("type", "none") })
                })
            })
        }
    }

    // ── "Российские приложения без VPN": Russian SITES go direct too ──────────────────────────

    const val RULE_TAG_RU_BLOCKED_PROXY = "ru-blocked-proxy"
    const val RULE_TAG_RU_DIRECT_DOMAIN = "ru-direct-domain"
    const val RULE_TAG_RU_DIRECT_IP = "ru-direct-ip"

    /**
     * Russian-audience sites that are BLOCKED inside Russia — always through the proxy, even
     * though many sit on .ru (caught by category-ru below). The bundled geosite.dat is v2fly
     * domain-list-community (Xray release): it has no "ru-blocked" list, but category-media-ru is
     * exactly the independent / foreign-agent media (meduza, tvrain.ru, theins.ru,
     * novayagazeta.ru, svoboda…), and rutracker is the best-known blocked RU-audience tracker.
     * Only tags present in both v2fly and runetfreedom dats (a missing tag = Xray won't start).
     */
    val RU_PROXY_SITES = listOf("geosite:category-media-ru", "geosite:rutracker")

    /**
     * Russian services → direct. category-ru = the .ru/.su/.рф/.moscow/.tatar TLDs plus the big
     * services on foreign TLDs (Yandex, VK, X5, Dodo, T-Bank CDN, Ozon/WB CDNs…); the others add
     * what it misses (mail.ru group's dzen/ok/mycdn.me, Avito, Okko/Wink/Rutube CDNs, Lenta /
     * Fix Price) or name it explicitly (gov sites).
     */
    val RU_DIRECT_SITES = listOf(
        "geosite:category-ru",
        "geosite:category-gov-ru",
        "geosite:yandex",
        "geosite:vk",
        "geosite:mailru-group",
        "geosite:category-ecommerce-ru",
        "geosite:category-retail-ru",
        "geosite:category-entertainment-ru",
        "geosite:avito",
    )

    /**
     * Russian IPs → direct. With sniffing (routeOnly:false) every TLS/HTTP/QUIC connection is
     * routed by its DOMAIN, so this mostly catches connections without a sniffable name (raw-IP
     * UDP, call media, apps pinning IPs). With domainStrategy IPIfNonMatch it also catches a
     * domain that matched no rule but resolves (via our in-tunnel DoH) to a Russian IP — in
     * single-server configs only: there the balancer catch-all never exists to match first.
     */
    val RU_DIRECT_IPS = listOf("geoip:ru")

    /**
     * Idempotently adds (or, with [enabled] = false, removes) the "Russian sites → direct" rules:
     *  1. [RU_PROXY_SITES] → the proxy (balancer if the config has one, else the first server
     *     outbound) — must win over the broad .ru match below;
     *  2. [RU_DIRECT_SITES] → direct;
     *  3. [RU_DIRECT_IPS] → direct.
     * Inserted right AFTER the infrastructure rules (api, dns-internal, local/hotspot blocks, :53
     * hijack, geoip:private → direct) — i.e. before the balancer catch-all, or appended in
     * single-server configs whose default outbound is the proxy. Direct = freedom in the Xray
     * process, which is outside the TUN (our package is never routed into it), so no loop.
     * Not for OpenFlux / blackhole configs — the caller decides.
     */
    fun applyRuSitesDirect(root: JSONObject, enabled: Boolean) {
        val ourTags = setOf(RULE_TAG_RU_BLOCKED_PROXY, RULE_TAG_RU_DIRECT_DOMAIN, RULE_TAG_RU_DIRECT_IP)
        val routing = root.optJSONObject("routing")
            ?: if (enabled) JSONObject().also { root.put("routing", it) } else return
        val old = routing.optJSONArray("rules") ?: JSONArray()
        val kept = ArrayList<Any>()
        for (i in 0 until old.length()) {
            val r = old.opt(i)
            if (r is JSONObject && r.optString("ruleTag") in ourTags) continue
            kept.add(r)
        }
        if (enabled) {
            val outs = root.optJSONArray("outbounds") ?: JSONArray().also { root.put("outbounds", it) }
            val outTags = (0 until outs.length()).mapNotNull { outs.optJSONObject(it)?.optString("tag") }
            if ("direct" !in outTags) {
                outs.put(JSONObject().apply {
                    put("tag", "direct")
                    put("protocol", "freedom")
                    put("settings", JSONObject())
                })
            }
            val balancerTag = routing.optJSONArray("balancers")?.let { arr ->
                (0 until arr.length()).firstNotNullOfOrNull { i ->
                    arr.optJSONObject(i)?.optString("tag")?.takeIf { it.isNotEmpty() }
                }
            }
            val proxyTag = (0 until outs.length()).firstNotNullOfOrNull { i ->
                outs.optJSONObject(i)?.takeIf { it.optString("protocol") !in NON_PROXY_PROTOCOLS }
                    ?.optString("tag")?.takeIf { it.isNotEmpty() }
            } ?: "proxy"
            var insertAt = 0
            kept.forEachIndexed { idx, r -> if (r is JSONObject && isInfrastructureRule(r)) insertAt = idx + 1 }
            val ours = listOf(
                JSONObject().apply {
                    put("type", "field")
                    put("ruleTag", RULE_TAG_RU_BLOCKED_PROXY)
                    put("domain", JSONArray().apply { RU_PROXY_SITES.forEach { put(it) } })
                    if (balancerTag != null) put("balancerTag", balancerTag) else put("outboundTag", proxyTag)
                },
                JSONObject().apply {
                    put("type", "field")
                    put("ruleTag", RULE_TAG_RU_DIRECT_DOMAIN)
                    put("domain", JSONArray().apply { RU_DIRECT_SITES.forEach { put(it) } })
                    put("outboundTag", "direct")
                },
                JSONObject().apply {
                    put("type", "field")
                    put("ruleTag", RULE_TAG_RU_DIRECT_IP)
                    put("ip", JSONArray().apply { RU_DIRECT_IPS.forEach { put(it) } })
                    put("outboundTag", "direct")
                },
            )
            kept.addAll(insertAt, ours)
        }
        routing.put("rules", JSONArray().apply { kept.forEach { put(it) } })
    }

    private val NON_PROXY_PROTOCOLS = setOf("freedom", "blackhole", "dns", "loopback")
    private val INFRA_OUTBOUND_TAGS = setOf("api", "dns-out", "direct", "block")

    /** api / :53 hijack / private→direct / block rules, and the resolver's own (dns-internal) rule. */
    private fun isInfrastructureRule(r: JSONObject): Boolean {
        if (r.optString("outboundTag") in INFRA_OUTBOUND_TAGS) return true
        val tags = r.optJSONArray("inboundTag") ?: return r.optString("inboundTag") == DnsConfigInjector.DNS_TAG
        return (0 until tags.length()).any { tags.optString(it) == DnsConfigInjector.DNS_TAG }
    }

    /**
     * CIDR list covering all of IPv4 EXCEPT the subnet [ip]/[prefix] (prefix outside 8..30 → 24).
     * [prefix] CIDRs: for every bit position i < prefix, the block that shares the first i bits
     * with the subnet but differs at bit i. null if [ip] isn't a dotted IPv4 address.
     */
    internal fun ipv4SubnetComplement(ip: String, prefix: Int): List<String>? {
        val parts = ip.split('.').map { it.toIntOrNull() ?: return null }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return null
        val p = if (prefix in 8..30) prefix else 24
        val addr = parts.fold(0L) { acc, b -> (acc shl 8) or b.toLong() }
        return (0 until p).map { i ->
            val bit = 1L shl (31 - i)
            val keepMask = if (i == 0) 0L else (0xFFFFFFFFL shl (32 - i)) and 0xFFFFFFFFL
            val net = ((addr and keepMask) or ((addr and bit) xor bit)) and 0xFFFFFFFFL
            val dotted = (3 downTo 0).joinToString(".") { ((net shr (it * 8)) and 0xFF).toString() }
            "$dotted/${i + 1}"
        }
    }

    /**
     * Tag of the helper freedom outbound that builds for Xray 26.2.6 chained proxies through for
     * "Обход DPI". Freedom `fragment` is deprecated in 26.11.9 (→ finalmask.tcp), so
     * [applyTlsFragment] only strips it (and every dialerProxy pointing at it) from old configs.
     */
    private const val LEGACY_TLS_FRAGMENT_TAG = "tls-fragment"
    // finalmask "fragment": split the ClientHello into 100–200-byte TCP writes with a 10–20 ms
    // pause between them — enough to hide the SNI from simple per-packet DPI while adding only
    // ~50–150 ms to the handshake (a ~500-byte chrome hello → 3–5 pieces).
    // Keys per Xray 26.11.9 FragmentMask: packets / length / delay (freedom's old `interval`).
    // Spelled DESCENDING on purpose ("max-min"): Xray's Int32Range orders the ends itself (same
    // 100–200 / 10–20 ms), while every server-provided fragment mask passes
    // XrayJsonSanitizer.fragment, which always writes ranges ascending. So a descending range marks
    // OUR mask unambiguously — a server mask with the same values is never stripped as ours.
    const val TLS_FRAGMENT_LENGTH = "200-100"
    const val TLS_FRAGMENT_DELAY = "20-10"
    private const val FRAGMENT_MASK_TYPE = "fragment"
    private val FRAGMENT_PROTOCOLS = setOf(
        VlessConfig.PROTOCOL_VLESS, VlessConfig.PROTOCOL_VMESS, VlessConfig.PROTOCOL_TROJAN, VlessConfig.PROTOCOL_SHADOWSOCKS,
    )
    // UDP-based transports: a TCP mask has nothing to split there.
    private val FRAGMENT_SKIP_NETWORKS = setOf("kcp", "mkcp", "quic", "hysteria")

    /**
     * "Обход DPI": fragment the TLS ClientHello sent to the VPN server. Every outbound that dials
     * a VPN server with security "tls" (vless/vmess/trojan/ss, TCP-based transport) gets
     *
     *     "streamSettings":{"finalmask":{"tcp":[{"type":"fragment",
     *         "settings":{"packets":"tlshello","length":"200-100","delay":"20-10"}}]}}
     *
     * Xray wraps that outbound's raw TCP connection, so the first TLS record (the ClientHello
     * carrying the SNI) leaves in small pieces. No helper outbound / dialerProxy is needed, so it
     * works per balancer member and with ws / grpc / xhttp alike. direct / block / dns-out /
     * Hysteria2 / the OpenFlux socks chain are never touched; other finalmask entries (Hysteria2
     * salamander / quicParams) are preserved. Fragment masks the server link brought itself (`fm`)
     * are never removed; when one of them already splits the ClientHello ("tlshello") ours isn't
     * added on top (the outbound still counts as fragmented). REALITY outbounds are left alone
     * (see [wantsTlsFragment]); our masks on them from older builds are stripped.
     *
     * Idempotent in both directions: [enabled] = false removes our fragment masks — and the
     * legacy `tls-fragment` freedom outbound + dialerProxy of configs built by older versions —
     * so re-preparing a config after the user turned the option off yields a clean config.
     * Returns the number of outbounds that got the fragment mask.
     */
    fun applyTlsFragment(root: JSONObject, enabled: Boolean): Int {
        val outs = root.optJSONArray("outbounds") ?: return 0
        val kept = JSONArray()
        var routed = 0
        for (i in 0 until outs.length()) {
            val o = outs.optJSONObject(i) ?: continue
            if (o.optString("tag") == LEGACY_TLS_FRAGMENT_TAG) continue
            val stream = o.optJSONObject("streamSettings")
            if (stream != null) {
                stripLegacyDialerProxy(stream)
                stripFragmentMask(stream)
                if (enabled && wantsTlsFragment(o, stream)) {
                    // A server link's own `fm` may already split the ClientHello — don't stack ours on it.
                    if (!hasHelloFragment(stream)) {
                        val fm = stream.optJSONObject("finalmask") ?: JSONObject().also { stream.put("finalmask", it) }
                        val tcp = fm.optJSONArray("tcp") ?: JSONArray().also { fm.put("tcp", it) }
                        tcp.put(fragmentMask())
                    }
                    routed++
                }
            }
            kept.put(o)
        }
        root.put("outbounds", kept)
        return routed
    }

    /** Convenience for string configs (micro-tests). */
    fun applyTlsFragment(configJson: String, enabled: Boolean): String {
        val root = JSONObject(configJson)
        applyTlsFragment(root, enabled)
        return root.toString(2)
    }

    private fun fragmentMask(): JSONObject = JSONObject().apply {
        put("type", FRAGMENT_MASK_TYPE)
        put("settings", JSONObject().apply {
            put("packets", "tlshello")
            put("length", TLS_FRAGMENT_LENGTH)
            put("delay", TLS_FRAGMENT_DELAY)
        })
    }

    private fun stripLegacyDialerProxy(stream: JSONObject) {
        val sockopt = stream.optJSONObject("sockopt") ?: return
        if (sockopt.optString("dialerProxy") == LEGACY_TLS_FRAGMENT_TAG) {
            sockopt.remove("dialerProxy")
            if (sockopt.length() == 0) stream.remove("sockopt")
        }
    }

    /**
     * True if one of our own "Обход DPI" masks (exactly [fragmentMask]). Unambiguous: our ranges
     * are descending, which no sanitized server mask can be (see [TLS_FRAGMENT_LENGTH]).
     */
    private fun isOurFragmentMask(m: Any?): Boolean {
        if (m !is JSONObject || !m.optString("type").equals(FRAGMENT_MASK_TYPE, ignoreCase = true)) return false
        val s = m.optJSONObject("settings") ?: return false
        return s.length() == 3 && s.optString("packets") == "tlshello" &&
            s.optString("length") == TLS_FRAGMENT_LENGTH && s.optString("delay") == TLS_FRAGMENT_DELAY
    }

    /** finalmask.tcp already holds a fragment mask covering the TLS ClientHello (packets "tlshello"). */
    private fun hasHelloFragment(stream: JSONObject): Boolean {
        val tcp = stream.optJSONObject("finalmask")?.optJSONArray("tcp") ?: return false
        return (0 until tcp.length()).any { j ->
            val m = tcp.optJSONObject(j)
            m != null && m.optString("type").equals(FRAGMENT_MASK_TYPE, ignoreCase = true) &&
                m.optJSONObject("settings")?.optString("packets").equals("tlshello", ignoreCase = true)
        }
    }

    /**
     * Drops OUR fragment entries ([isOurFragmentMask]) from finalmask.tcp, then the emptied `tcp`
     * array / `finalmask`. Fragment masks that came with the server link (`fm`) stay.
     */
    private fun stripFragmentMask(stream: JSONObject) {
        val fm = stream.optJSONObject("finalmask") ?: return
        fm.optJSONArray("tcp")?.let { tcp ->
            val rest = JSONArray()
            for (j in 0 until tcp.length()) {
                val m = tcp.opt(j)
                if (isOurFragmentMask(m)) continue
                rest.put(m)
            }
            if (rest.length() == 0) fm.remove("tcp") else fm.put("tcp", rest)
        }
        if (fm.length() == 0) stream.remove("finalmask")
    }

    private fun wantsTlsFragment(o: JSONObject, stream: JSONObject): Boolean {
        if (o.optString("protocol") !in FRAGMENT_PROTOCOLS) return false
        // TLS only. Plain: no ClientHello. REALITY: its SNI is a camouflage (some allowed foreign
        // site) DPI is meant to see, so splitting it hides nothing and only adds an unusual wire
        // shape that stands out next to real browser traffic to that site.
        if (stream.optString("security") != "tls") return false

        return stream.optString("network").lowercase() !in FRAGMENT_SKIP_NETWORKS
    }

    /**
     * The server outbound for [config] — VLESS, Hysteria2, Trojan or Shadowsocks — tagged [tag]. A server imported from
     * an Xray-JSON subscription carries its sanitized outbound in [VlessConfig.rawOutbound]: that is
     * emitted as is, only retagged (the per-outbound features — "Обход DPI" fragment, local block
     * rules, DNS — are applied to the whole config afterwards, exactly like for link-based servers).
     */
    internal fun buildProxyOutbound(config: VlessConfig, tag: String = "proxy"): JSONObject = when {
        config.rawOutbound.isNotEmpty() -> buildRawOutbound(config, tag)
        config.isHysteria2 -> buildHysteria2Outbound(config, tag)
        config.isTrojan -> buildTrojanOutbound(config, tag)
        config.isShadowsocks -> buildShadowsocksOutbound(config, tag)
        else -> buildVlessOutbound(config, tag)
    }

    /**
     * [buildProxyOutbound] for a balancer member: if building throws (e.g. the plaintext guard) or
     * [XrayOutboundGuard] finds a value Xray would refuse / panic on, a same-tag blackhole
     * ([XrayOutboundGuard.quarantined]) is emitted instead, so the rest of the pool still starts.
     */
    internal fun guardedProxyOutbound(config: VlessConfig, tag: String): JSONObject =
        runCatching { buildProxyOutbound(config, tag) }.getOrNull()
            ?.takeIf { XrayOutboundGuard.problem(it) == null }
            ?: XrayOutboundGuard.quarantined(tag)

    private fun buildRawOutbound(config: VlessConfig, tag: String): JSONObject {
        // Same last guard as for links (the importer already rejects these).
        require(!isRejectedPlaintextVless(config)) { "${plaintextError(config)}: ${config.address}" }
        return JSONObject(config.rawOutbound).apply { put("tag", tag) }
    }

    /**
     * streamSettings exactly as a link-based server gets them (transport / TLS / REALITY / fm) —
     * used by XrayJsonImporter to REGENERATE the stream of an imported outbound from its validated
     * fields instead of trusting the provider's JSON.
     */
    internal fun streamSettingsFor(config: VlessConfig): JSONObject =
        buildStreamSettings(config).also { TransportSettings.apply(it, config) }

    /**
     * Trojan outbound for Xray v26.11.9 (infra/conf/trojan.go TrojanClientConfig):
     *
     *     {"tag":T,"protocol":"trojan","settings":{"servers":[{"address":H,"port":P,"password":PW}]},
     *      "streamSettings":{…exactly what a VLESS link with the same params gets…}}
     *
     * No `flow` (Xray refuses any trojan flow). Plaintext to a public address is refused by Xray
     * ("trojan without TLS is prohibited") — the parser drops those, [isRejectedPlaintextVless] guards.
     * Gets the "Обход DPI" fragment mask like VLESS (applyTlsFragment covers protocol "trojan").
     */
    private fun buildTrojanOutbound(config: VlessConfig, tag: String): JSONObject {
        require(!isRejectedPlaintextVless(config)) { "${plaintextError(config)}: ${config.address}" }
        return JSONObject().apply {
            put("tag", tag)
            put("protocol", "trojan")
            put("settings", JSONObject().apply {
                put("servers", JSONArray().put(JSONObject().apply {
                    put("address", config.address)
                    put("port", config.port)
                    put("password", config.password)
                }))
            })
            put("streamSettings", buildStreamSettings(config).also { TransportSettings.apply(it, config) })
        }
    }

    /**
     * Shadowsocks outbound for Xray v26.11.9 (infra/conf/shadowsocks.go ShadowsocksClientConfig;
     * 2022-blake3-* methods go to proxy/shadowsocks_2022):
     *
     *     {"tag":T,"protocol":"shadowsocks",
     *      "settings":{"servers":[{"address":H,"port":P,"method":M,"password":PW}]}}
     *
     * Method / password were validated by the parser (ShadowsocksMethods) — an unknown cipher or a
     * bad 2022 key makes Xray refuse the whole config. No streamSettings: plain TCP (+UDP), no TLS,
     * so no fragment mask either. Xray logs a non-removal deprecation warning for Shadowsocks.
     */
    private fun buildShadowsocksOutbound(config: VlessConfig, tag: String): JSONObject = JSONObject().apply {
        put("tag", tag)
        put("protocol", "shadowsocks")
        put("settings", JSONObject().apply {
            put("servers", JSONArray().put(JSONObject().apply {
                put("address", config.address)
                put("port", config.port)
                put("method", config.ssMethod)
                put("password", config.password)
            }))
        })
    }

    /**
     * Hysteria2 outbound for Xray v26.11.9 (infra/conf: HysteriaClientConfig, HysteriaConfig,
     * TLSConfig, FinalMask/Salamander/QuicParamsConfig):
     *
     *     {"tag":T,"protocol":"hysteria","settings":{"version":2,"address":H,"port":P},
     *      "streamSettings":{"network":"hysteria","security":"tls",
     *        "tlsSettings":{"serverName":SNI,"alpn":["h3"],"pinnedPeerCertSha256":"hex"?},
     *        "hysteriaSettings":{"version":2,"auth":A},
     *        "finalmask":{"udp":[{"type":"salamander","settings":{"password":PW,"packetSize"?}}]?,
     *                     "quicParams":{"congestion"?,"maxIdleTimeout"?,"keepAlivePeriod"?}?}?}}
     *
     * Since Xray PR #5772 HysteriaConfig only reads version / auth / udpIdleTimeout / masquerade:
     * congestion / maxIdleTimeout / keepAlivePeriod left in hysteriaSettings are SILENTLY ignored,
     * so they go to finalmask.quicParams (finalmask is created even without salamander).
     * Deliberately absent: flow / reality / mux / tcpSettings / sockopt (VLESS/TCP-only), the
     * TLS-fragment tcp mask (applyTlsFragment skips network "hysteria" and protocol "hysteria"),
     * `allowInsecure` (removed: Xray refuses the whole config with it), up/down bandwidth and
     * udphop (port hopping) — not in the share links we support.
     */
    private fun buildHysteria2Outbound(config: VlessConfig, tag: String): JSONObject = JSONObject().apply {
        put("tag", tag)
        put("protocol", "hysteria")
        put("settings", JSONObject().apply {
            put("version", 2)
            put("address", config.address)
            put("port", config.port)
        })
        put("streamSettings", JSONObject().apply {
            put("network", "hysteria")
            put("security", "tls")
            put("tlsSettings", JSONObject().apply {
                put("serverName", config.sni.ifEmpty { config.address })
                put("alpn", JSONArray().apply { XrayParamValidators.alpn(config.alpn).ifEmpty { listOf("h3") }.forEach { put(it) } })
                if (config.hyPinSha256.isNotEmpty()) put("pinnedPeerCertSha256", config.hyPinSha256)
            })
            put("hysteriaSettings", JSONObject().apply {
                put("version", 2)
                put("auth", config.hyAuth)
            })
            val quicParams = JSONObject().apply {
                // Ranges (4–120 / 2–60) are enforced by the parser — Xray refuses the config otherwise.
                if (config.hyCongestion.isNotEmpty()) put("congestion", config.hyCongestion)
                if (config.hyMaxIdleTimeout > 0) put("maxIdleTimeout", config.hyMaxIdleTimeout)
                if (config.hyKeepAlivePeriod > 0) put("keepAlivePeriod", config.hyKeepAlivePeriod)
            }
            val finalmask = JSONObject().apply {
                if (config.hyObfsPassword.isNotEmpty()) {
                    put("udp", JSONArray().put(JSONObject().apply {
                        put("type", "salamander")
                        put("settings", JSONObject().apply {
                            put("password", config.hyObfsPassword)
                            // Gecko salamander (Xray Salamander.Build: packetSize 1..2048, validated
                            // by the parser) — the server pads to these sizes, so it must be kept.
                            if (config.hyObfsPacketSize.isNotEmpty()) {
                                put("packetSize", config.hyObfsPacketSize.toLongOrNull() ?: config.hyObfsPacketSize)
                            }
                        })
                    }))
                }
                if (quicParams.length() > 0) put("quicParams", quicParams)
            }
            if (finalmask.length() > 0) put("finalmask", finalmask)
        })
    }

    /**
     * Xray 26.11.9 (PR #6303, infra/conf/xray.go validateOutboundTransportSecurity) refuses the
     * WHOLE config if a VLESS outbound has no TLS/REALITY and `encryption` "none" while its address
     * is public. So a VLESS server without TLS/REALITY is only usable with VLESS Encryption
     * (`encryption=mlkem768x25519plus…`) or on an address Xray treats as local. True = Xray would
     * reject [config] → never build it.
     * Trojan: the same rule ("trojan without TLS is prohibited…"; trojan has no encryption, so
     * [VlessConfig.encryption] stays "none"). VMess / Shadowsocks carry their own encryption and
     * Hysteria2 is always TLS — never rejected. One rule for link-based AND Xray-JSON servers (the
     * importer sets [VlessConfig.protocol] to the outbound's protocol). The parser / JSON importer
     * already drop such servers; this is the last guard.
     */
    fun isRejectedPlaintextVless(config: VlessConfig): Boolean =
        config.protocol.lowercase() in TLS_REQUIRED_PROTOCOLS &&
            config.security.lowercase() !in setOf("tls", "reality") &&
            // VLESS Encryption (mlkem768x25519plus) is Xray's own sanctioned "no TLS" mode.
            config.encryption.ifEmpty { "none" } == "none" &&
            !isLocalIpLiteral(config.address)

    /** Protocols Xray 26.11.9 validateOutboundTransportSecurity checks (VLESS, Trojan). */
    private val TLS_REQUIRED_PROTOCOLS = setOf(VlessConfig.PROTOCOL_VLESS, VlessConfig.PROTOCOL_TROJAN)

    /** [PLAINTEXT_TROJAN_ERROR] or [PLAINTEXT_VLESS_ERROR] for a server [isRejectedPlaintextVless] rejects. */
    private fun plaintextError(config: VlessConfig): String =
        if (config.protocol.equals(VlessConfig.PROTOCOL_TROJAN, ignoreCase = true)) PLAINTEXT_TROJAN_ERROR
        else PLAINTEXT_VLESS_ERROR

    /** User-facing reason for [isRejectedPlaintextVless] servers. */
    const val PLAINTEXT_VLESS_ERROR =
        "Сервер без шифрования (VLESS security=none) — ядро Xray такие подключения запрещает"

    /** User-facing reason for a Trojan server [isRejectedPlaintextVless] rejects. */
    const val PLAINTEXT_TROJAN_ERROR =
        "Сервер без шифрования (Trojan security=none) — ядро Xray такие подключения запрещает"

    /**
     * IP literals Xray exempts from the TLS requirement: Go's net.IP IsPrivate / IsLoopback /
     * IsLinkLocalUnicast (10/8, 172.16/12, 192.168/16, 127/8, 169.254/16, fc00::/7, ::1, fe80::/10).
     * Private DOMAINS (".lan", "localhost", dotless…) are also exempt in Xray but deliberately not
     * here: being narrower than Xray only drops a server, being broader would break the config.
     */
    internal fun isLocalIpLiteral(address: String): Boolean {
        val host = address.trim().removePrefix("[").removeSuffix("]")
        IpLiteral.parseIpv4(host)?.let { b ->
            val a0 = b[0].toInt() and 0xff
            val a1 = b[1].toInt() and 0xff
            return a0 == 10 || a0 == 127 ||
                (a0 == 172 && a1 in 16..31) ||
                (a0 == 192 && a1 == 168) ||
                (a0 == 169 && a1 == 254)
        }
        if (!host.contains(':')) return false
        val b = IpLiteral.parseIpv6(host) ?: return false
        val b0 = b[0].toInt() and 0xff
        val b1 = b[1].toInt() and 0xff
        if ((b0 and 0xfe) == 0xfc) return true                       // fc00::/7
        if (b0 == 0xfe && (b1 and 0xc0) == 0x80) return true         // fe80::/10
        return (0 until 15).all { b[it].toInt() == 0 } && b[15].toInt() == 1   // ::1
    }

    private fun buildVlessOutbound(config: VlessConfig, tag: String = "proxy"): JSONObject {
        // One such outbound makes Xray refuse the whole config (in Auto: all 50 servers).
        require(!isRejectedPlaintextVless(config)) { "$PLAINTEXT_VLESS_ERROR: ${config.address}" }
        return JSONObject().apply {
            put("tag", tag)
            put("protocol", "vless")
            put("settings", JSONObject().apply {
                put("vnext", JSONArray().apply {
                    put(JSONObject().apply {
                        put("address", config.address)
                        put("port", config.port)
                        put("users", JSONArray().apply {
                            put(JSONObject().apply {
                                put("id", config.uuid)
                                // "none" or a parser-validated mlkem768x25519plus.… (VLESS Encryption)
                                put("encryption", config.encryption.ifEmpty { "none" })
                                if (config.flow.isNotEmpty()) {
                                    put("flow", config.flow)
                                }
                            })
                        })
                    })
                })
            })
            // TransportSettings adds per-transport details the URI carries (ws/httpupgrade host,
            // xhttp path/mode/extra, alpn, reality spiderX, tcp http header).
            put("streamSettings", buildStreamSettings(config).also { TransportSettings.apply(it, config) })
        }
    }

    private fun buildStreamSettings(config: VlessConfig): JSONObject {
        return JSONObject().apply {
            put("network", config.transport)

            when (config.security) {
                "reality" -> {
                    put("security", "reality")
                    put("realitySettings", JSONObject().apply {
                        put("serverName", config.sni)
                        put("fingerprint", config.fingerprint.ifEmpty { "chrome" })
                        put("publicKey", config.publicKey)
                        put("shortId", config.shortId)
                        put("spiderX", "/")
                    })
                }
                "tls" -> {
                    put("security", "tls")
                    put("tlsSettings", JSONObject().apply {
                        put("serverName", config.sni)
                        if (config.fingerprint.isNotEmpty()) {
                            put("fingerprint", config.fingerprint)
                        }
                    })
                }
                // Only reachable for local IP literals (see isRejectedPlaintextVless).
                else -> put("security", "none")
            }

            // Transport-specific settings
            when (config.transport) {
                "ws" -> {
                    put("wsSettings", JSONObject().apply {
                        put("path", config.wsPath.ifEmpty { "/" })
                        put("headers", JSONObject().apply {
                            if (config.sni.isNotEmpty()) put("Host", config.sni)
                        })
                    })
                }
                "grpc" -> {
                    put("grpcSettings", JSONObject().apply {
                        put("serviceName", config.grpcServiceName)
                        put("multiMode", false)
                    })
                }
                "tcp" -> {
                    put("tcpSettings", JSONObject())
                }
            }
        }
    }
}
