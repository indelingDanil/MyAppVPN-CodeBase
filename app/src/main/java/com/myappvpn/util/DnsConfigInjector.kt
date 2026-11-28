package com.myappvpn.util

import com.myappvpn.data.model.DnsPresets
import com.myappvpn.data.model.EffectiveDns
import com.myappvpn.data.model.VlessConfig
import com.myappvpn.data.model.XrayDnsEntry
import org.json.JSONArray
import org.json.JSONObject

/**
 * Rewrites the DNS part of an Xray config produced by [XrayConfigBuilder] (single, balancer or
 * OpenFlux chain) to use the user's DNS servers. Pure function — only depends on org.json.
 * [XrayConfigBuilder] also runs it with the defaults on every template ([applyDefaults]), so a
 * config used without the user's DNS (micro-test, DNS settings not loaded yet) behaves the same.
 *
 * What it does:
 *  1. Replaces root `dns` with
 *     `{servers, hosts?, queryStrategy, enableParallelQuery, serveStale, serveExpiredTTL, tag:"dns-internal"}`
 *     (option names checked against Xray v26.11.9 infra/conf/dns.go):
 *     - every server becomes an object with `timeoutMs` [SERVER_TIMEOUT_MS] ([MERGED_TIMEOUT_MS]
 *       in the merged default group, see 2; Xray's default is 4000 ms per server, and serial mode
 *       waited for each dead DoH in turn);
 *     - `enableParallelQuery`: ALL servers are queried at once (app/dns/dns.go asyncQueryAll);
 *       adjacent servers with the same policy (clientIp/skipFallback/queryStrategy/tag/domains/
 *       expected/unexpected IPs — none of which the user list sets) form one group; the first
 *       valid answer of the earliest group wins, a later group is used only when every server
 *       of the earlier groups failed;
 *     - `serveStale` + `serveExpiredTTL` [SERVE_EXPIRED_TTL]: a record expired less than 24 h ago
 *       is answered at once while a background refresh runs — pages keep opening while the
 *       resolver path hiccups (server switch, DoH stall);
 *     - `disableFallback` / `disableFallbackIfMatch` stay false (omitted): there are no `domains`
 *       rules, so true would leave only the first server for every query.
 *  2. Plain-DNS fallback: if every server is DoH and the exit carries UDP,
 *     [PLAIN_FALLBACK_SERVERS] are appended. Xray groups adjacent servers by a policy key of
 *     clientIp|skipFallback|queryStrategy|tag|domains|expectedIPs|expectIPs|unexpectedIPs
 *     (infra/conf/dns.go buildPolicyID; timeoutMs is not part of it). Two shapes:
 *     - built-in default list (every entry is one of [DnsPresets.DEFAULT_SERVERS]): DoH and plain
 *       servers share ONE policy (no per-server tag, the same [BOGUS_ANSWER_IPS] `unexpectedIPs`)
 *       → one parallel group, the first valid answer wins. On free exits DoH often stalls while
 *       plain UDP answers in one RTT; the former separate fallback group made every new lookup
 *       wait for the DoH timeout (~2 s). Per-server timeout [MERGED_TIMEOUT_MS]: it no longer
 *       gates the fallback, it only bounds a slow DoH (cold TLS via a slow exit) and the all-dead
 *       case. `unexpectedIPs` drops sinkhole/loopback answers (0.0.0.0/8, 127/8, ::, ::1): such a
 *       server counts as "empty" and the race goes on. Private ranges are NOT filtered
 *       (plex.direct, nip.io etc. legitimately resolve to them).
 *     - the user's own DoH-only list: the fallback keeps an explicit `tag:"dns-internal"` (same
 *       effective tag) only to get a different policy id → its own LAST group, used only when
 *       every DoH failed. The user picked those resolvers (maybe filtering ones like AdGuard);
 *       a racing 8.8.8.8 would silently bypass that choice.
 *     Privacy (T6): like DoH, the plain queries go through the proxy (dns-internal rule below),
 *     so the ISP / RU DPI sees nothing; the exit sees the query names in clear, but it already
 *     sees every destination (and SNI). Racing them with DoH changes how often they are used,
 *     not who can see them. NOT added when the user list already contains plain UDP/TCP servers
 *     (the user chose their resolvers) or in the OpenFlux chain (TCP CONNECT only).
 *  3. Inserts as the FIRST routing rule `{type:field, inboundTag:["dns-internal"], outboundTag:<vless>}`
 *     (single mode) or `{…, balancerTag:<balancer>}` (balancer mode — detected by a non-empty
 *     `routing.balancers`). Without it, the resolver's own plain UDP/TCP queries to :53 would match
 *     the port-53 hijack rule and loop back into `dns-out`. It also makes hostname-DoH work without
 *     local resolution: the request goes to the proxy with the domain, the exit resolves it.
 *  4. Sets `rules` on the `dns-out` outbound: A/AAAA are hijacked to the resolver, every other
 *     query type gets a fast REFUSED instead of a timeout (the former `nonIPQuery: "reject"`).
 * Idempotent: a previous dns-internal rule is removed before inserting.
 */
object DnsConfigInjector {

    const val DNS_TAG = "dns-internal"
    const val DNS_OUT_TAG = "dns-out"
    const val STRATEGY_IPV4 = "UseIPv4"
    const val STRATEGY_IP = "UseIP"

    /** Per-server query timeout, ms (Xray default 4000). */
    const val SERVER_TIMEOUT_MS = 2000

    /**
     * Per-server timeout in the merged default group (DoH + plain race together, so it no longer
     * delays the fallback; a cold DoH through a slow exit gets a bit more room).
     */
    const val MERGED_TIMEOUT_MS = 3000

    /**
     * `unexpectedIPs` of the merged default group: sinkhole / loopback answers are never a real
     * destination. Identical on every server of the group (it is part of Xray's policy key).
     */
    val BOGUS_ANSWER_IPS: List<String> = listOf("0.0.0.0/8", "127.0.0.0/8", "::/128", "::1/128")

    /** How long (s) after expiry a cached record may still be served (with a background refresh). */
    const val SERVE_EXPIRED_TTL = 86400

    /**
     * Plain UDP resolvers (queried through the exit) racing the DoH ones: Google + Cloudflare.
     * Not Yandex: since they share one group with DoH, a Russian resolver could win the race and
     * hand out RKN stub IPs for blocked sites.
     */
    val PLAIN_FALLBACK_SERVERS: List<String> = listOf("8.8.8.8", "1.0.0.1")

    fun inject(configJson: String, dns: EffectiveDns): String =
        inject(configJson, dns.servers, dns.hosts, dns.queryStrategy)

    /**
     * @param servers entries of `dns.servers`: [XrayDnsEntry], String, or JSONObject (in order).
     *                Empty → the built-in default ([DnsPresets.DEFAULT_SERVERS]).
     * @param hosts   `dns.hosts` (hostname → IPs); omitted when empty.
     * @param queryStrategy "UseIPv4" or "UseIP" (anything else → "UseIPv4").
     */
    fun inject(
        configJson: String,
        servers: List<Any>,
        hosts: Map<String, List<String>>,
        queryStrategy: String,
    ): String {
        val root = JSONObject(configJson)
        injectInto(root, servers, hosts, queryStrategy)
        return root.toString(2)
    }

    /** The built-in default DNS, applied in place (used by the [XrayConfigBuilder] templates). */
    fun applyDefaults(root: JSONObject) = injectInto(root, emptyList(), emptyMap(), STRATEGY_IPV4)

    /** In-place variant of [inject]; needs the config's outbounds/balancers to be present already. */
    fun injectInto(
        root: JSONObject,
        servers: List<Any>,
        hosts: Map<String, List<String>>,
        queryStrategy: String,
    ) {
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val balancerTag = routing.optJSONArray("balancers")
            ?.let { arr -> (0 until arr.length()).firstNotNullOfOrNull { i ->
                arr.optJSONObject(i)?.optString("tag")?.takeIf { it.isNotEmpty() }
            } }
        val proxyTag = findProxyOutboundTag(root)

        // 1. dns block
        val entries = servers.mapNotNull { serverObject(it) }
            .ifEmpty { DnsPresets.DEFAULT_SERVERS.mapNotNull { serverObject(it) } }
        // 2. plain-DNS fallback: one group with the built-in DoH, own last group after a user DoH list
        val udpCapable = balancerTag != null || !isTcpOnlyChain(root, proxyTag)
        val withFallback = udpCapable && entries.all { isDoh(it) }
        val merged = withFallback && entries.all { isBuiltInDefault(it) }
        val serverArr = JSONArray()
        entries.forEach { o ->
            if (merged) mergedPolicy(o)
            else if (!o.has("timeoutMs")) o.put("timeoutMs", SERVER_TIMEOUT_MS)
            serverArr.put(o)
        }
        if (withFallback) {
            PLAIN_FALLBACK_SERVERS.forEach { ip ->
                val o = JSONObject().put("address", ip)
                if (merged) mergedPolicy(o)
                else o.put("timeoutMs", SERVER_TIMEOUT_MS).put("tag", DNS_TAG)
                serverArr.put(o)
            }
        }

        root.put("dns", JSONObject().apply {
            put("servers", serverArr)
            if (hosts.isNotEmpty()) {
                put("hosts", JSONObject().apply {
                    hosts.forEach { (name, ips) ->
                        if (ips.isEmpty()) return@forEach
                        if (ips.size == 1) put(name, ips[0])
                        else put(name, JSONArray().apply { ips.forEach { put(it) } })
                    }
                })
            }
            put(
                "queryStrategy",
                if (queryStrategy == STRATEGY_IP) STRATEGY_IP else STRATEGY_IPV4
            )
            put("enableParallelQuery", true)
            put("serveStale", true)
            put("serveExpiredTTL", SERVE_EXPIRED_TTL)
            put("tag", DNS_TAG)
        })

        // 3. routing: resolver's own traffic → proxy / balancer, FIRST rule
        val oldRules = routing.optJSONArray("rules") ?: JSONArray()
        val dnsRule = JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().apply { put(DNS_TAG) })
            if (balancerTag != null) put("balancerTag", balancerTag)
            else put("outboundTag", proxyTag)
        }
        val newRules = JSONArray().apply { put(dnsRule) }
        for (i in 0 until oldRules.length()) {
            val r = oldRules.opt(i)
            if (r is JSONObject && isDnsInternalRule(r)) continue
            newRules.put(r)
        }
        routing.put("rules", newRules)

        // 4. dns-out: answer A/AAAA via the resolver, REFUSED (rcode 5) for everything else.
        //    Exact equivalent of the legacy `nonIPQuery:"reject"` (Xray infra/conf/dns_proxy.go
        //    buildLegacyDNSPolicy), which 26.11.9 deprecates — and refuses to mix with `rules`.
        root.optJSONArray("outbounds")?.let { outs ->
            for (i in 0 until outs.length()) {
                val o = outs.optJSONObject(i) ?: continue
                if (o.optString("tag") == DNS_OUT_TAG) {
                    val settings = o.optJSONObject("settings") ?: JSONObject().also { o.put("settings", it) }
                    settings.remove("nonIPQuery")
                    settings.remove("blockTypes")
                    settings.put("rules", dnsOutRules())
                }
            }
        }
    }

    /**
     * Restrict [dns] to resolvers reachable through an exit that only does TCP CONNECT to
     * 80/443 (OpenFlux bridge): keeps DoH (`https://…`) entries on port 443 (no explicit port
     * or `:443`); drops plain UDP/TCP and DoH on other ports. Empty result → the built-in
     * default ([DnsPresets.DEFAULT_SERVERS], IP-based DoH). hosts / queryStrategy kept.
     */
    fun restrictToDoh443(dns: EffectiveDns): EffectiveDns {
        val kept = dns.servers.filter { isDoh443(it) }
        if (kept.size == dns.servers.size) return dns
        val servers = kept.ifEmpty { DnsPresets.DEFAULT_SERVERS.map { XrayDnsEntry(it) } }
        return dns.copy(servers = servers)
    }

    private fun isDoh443(e: XrayDnsEntry): Boolean {
        if (e.port != null) return false   // object form = plain UDP on a custom port
        val a = e.address.trim()
        if (!a.lowercase().startsWith("https://")) return false
        val port = try { java.net.URI(a).port } catch (_: Exception) { return false }
        return port == -1 || port == 443
    }

    /** One `dns.servers` entry as an object (`{"address":…, "port"?:…}`); null if blank/unknown. */
    private fun serverObject(s: Any): JSONObject? = when (s) {
        is XrayDnsEntry -> if (s.address.isBlank()) null else JSONObject().apply {
            put("address", s.address.trim())
            s.port?.let { put("port", it) }
        }
        is JSONObject -> JSONObject(s.toString())
        is String -> if (s.isBlank()) null else JSONObject().put("address", s.trim())
        else -> null
    }

    private fun isBuiltInDefault(o: JSONObject): Boolean =
        !o.has("port") && o.optString("address").trim() in DnsPresets.DEFAULT_SERVERS

    /** Same policy on every server of the merged group: no `tag`, same `unexpectedIPs`; timeout set. */
    private fun mergedPolicy(o: JSONObject) {
        o.remove("tag")
        o.put("timeoutMs", MERGED_TIMEOUT_MS)
        o.put("unexpectedIPs", JSONArray(BOGUS_ANSWER_IPS))
    }

    private fun isDoh(o: JSONObject): Boolean =
        !o.has("port") && o.optString("address").trim().lowercase().startsWith("https://")

    /**
     * OpenFlux chain: the resolver's route is a SOCKS client to the local bridge, which only does
     * TCP CONNECT to 80/443 — plain UDP resolvers would just time out there.
     */
    private fun isTcpOnlyChain(root: JSONObject, proxyTag: String): Boolean {
        val outs = root.optJSONArray("outbounds") ?: return false
        return (0 until outs.length()).any { i ->
            val o = outs.optJSONObject(i)
            o != null && o.optString("tag") == proxyTag && o.optString("protocol") == "socks"
        }
    }

    /** `[{"action":"hijack","qType":"1,28"},{"action":"return","rCode":5}]` (A/AAAA → resolver, rest REFUSED). */
    internal fun dnsOutRules(): JSONArray = JSONArray().apply {
        put(JSONObject().apply {
            put("action", "hijack")
            put("qType", "1,28")
        })
        put(JSONObject().apply {
            put("action", "return")
            put("rCode", 5)
        })
    }

    // "hysteria" = the Xray outbound protocol of Hysteria2; vmess only comes from Xray-JSON subscriptions.
    private val PROXY_PROTOCOLS = setOf(
        VlessConfig.PROTOCOL_VLESS, "hysteria", VlessConfig.PROTOCOL_TROJAN, VlessConfig.PROTOCOL_SHADOWSOCKS,
        VlessConfig.PROTOCOL_VMESS,
    )

    /** Tag of the first server (VLESS / Hysteria2 / Trojan / SS / VMess) outbound ("proxy" in XrayConfigBuilder.build); fallback "proxy". */
    private fun findProxyOutboundTag(root: JSONObject): String {
        val outs = root.optJSONArray("outbounds") ?: return "proxy"
        for (i in 0 until outs.length()) {
            val o = outs.optJSONObject(i) ?: continue
            if (o.optString("protocol") in PROXY_PROTOCOLS) return o.optString("tag").ifEmpty { "proxy" }
        }
        return "proxy"
    }

    private fun isDnsInternalRule(r: JSONObject): Boolean {
        val tags = r.optJSONArray("inboundTag") ?: return r.optString("inboundTag") == DNS_TAG
        return (0 until tags.length()).any { tags.optString(it) == DNS_TAG }
    }
}
