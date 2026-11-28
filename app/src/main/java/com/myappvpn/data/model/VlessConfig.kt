package com.myappvpn.data.model

/**
 * One parsed share link. Historically VLESS-only (hence the name); [protocol] = "hysteria2" reuses
 * the common fields (address / port / sni / alpn / name; security is always "tls", transport
 * "hysteria") plus the `hy*` fields below. VLESS-only fields (uuid, flow, reality, transport
 * extras) stay at their defaults for Hysteria2 and XrayConfigBuilder never emits them for it.
 *
 * [protocol] = "trojan": [password] + every VLESS transport/security field (same streamSettings
 * builder); uuid / flow / encryption stay at their defaults. [protocol] = "shadowsocks":
 * [ssMethod] + [password] over plain TCP (security "none", transport "tcp"; no plugins).
 */
data class VlessConfig(
    val uuid: String,
    val address: String,
    val port: Int,
    val security: String = "none",       // "reality", "tls", "none"
    val sni: String = "",
    val publicKey: String = "",           // pbk — for Reality
    val shortId: String = "",             // sid — for Reality
    val flow: String = "",                // "xtls-rprx-vision" or ""
    val transport: String = "tcp",        // "tcp", "ws", "grpc", "xhttp"
    val fingerprint: String = "chrome",   // TLS fingerprint
    val wsPath: String = "/",
    val grpcServiceName: String = "",
    val name: String = "",
    // Transport extras (all optional; empty = not set in the URI)
    val host: String = "",                // `host` — ws/httpupgrade/xhttp Host header, tcp-http host
    val alpn: List<String> = emptyList(), // `alpn` — comma list, e.g. ["h2", "http/1.1"] (TLS only)
    val spiderX: String = "",             // `spx` — Reality spiderX
    val headerType: String = "",          // `headerType` — tcp: "http" obfuscation / "none"; mKCP: srtp/utp/wechat-video/dtls/wireguard/dns
    val xhttpMode: String = "",           // `mode` — xhttp: "auto" / "packet-up" / "stream-up" / "stream-one";
                                          //          gRPC: "gun" (default) / "multi" (→ grpcSettings.multiMode)
    val xhttpExtra: String = "",          // `extra` — xhttp raw JSON object (whitelist-sanitized when built)
    // ── Share-link standard (XTLS/Xray-core discussion #716) extras; all validated by the parser
    //    so that a bad value can never make Xray refuse the whole (balancer) config ──
    val encryption: String = "none",      // `encryption` — users[].encryption: "none" | "mlkem768x25519plus.…"
    val pinnedPeerCertSha256: String = "",// `pcs` — TLS: comma list of lowercase hex SHA-256 (colons stripped)
    val verifyPeerCertByName: String = "",// `vcn` — TLS: comma list of names the cert is verified against
    val echConfigList: String = "",       // `ech` — TLS: base64 ECHConfigList or "[name+]scheme://dns-server"
    val mldsa65Verify: String = "",       // `pqv` — REALITY: base64url ML-DSA-65 public key (1952 bytes)
    val grpcAuthority: String = "",       // `authority` — gRPC :authority
    val kcpMtu: Int = 0,                  // `mtu` — mKCP (0 = Xray default)
    val kcpTti: Int = 0,                  // `tti` — mKCP (0 = Xray default)
    val kcpSeed: String = "",             // `seed` — mKCP legacy obfuscation password (→ finalmask mkcp-legacy)
    val finalMask: String = "",           // `fm` — sanitized finalmask JSON object ("" = none)
    // ── Protocol + Hysteria2-only fields ──
    val protocol: String = PROTOCOL_VLESS, // "vless" | "hysteria2" | "trojan" | "shadowsocks"
    val hyAuth: String = "",              // userinfo of hysteria2://AUTH@… (URL-decoded; "user:pass" kept whole)
    val hyPinSha256: String = "",         // `pinSHA256` — lowercase hex, colons stripped (comma list allowed)
    val hyObfsPassword: String = "",      // `obfs=salamander` + `obfs-password` → finalmask udp salamander
    val hyObfsPacketSize: String = "",    // `fm` salamander packetSize ("min-max" / "n", 1..2048) → gecko ("" = plain salamander)
    val hyCongestion: String = "",        // `fm` quicParams.congestion: "bbr" / "reno" / "brutal" ("" = Xray default)
    val hyMaxIdleTimeout: Int = 0,        // `fm` quicParams.maxIdleTimeout, s (0 = Xray default 30)
    val hyKeepAlivePeriod: Int = 0,       // `fm` quicParams.keepAlivePeriod, s (0 = Xray default)
    // ── Xray-JSON subscriptions (data/parser/XrayJsonImporter) ──
    val rawOutbound: String = "",         // sanitized canonical outbound JSON, no tag ("" = link-based).
                                          // Set → XrayConfigBuilder emits it as is, retagged (takes
                                          // precedence over the per-protocol builders).
    // ── Trojan / Shadowsocks ──
    val password: String = "",            // trojan: userinfo (decoded); ss: password / 2022 PSK list "k1:k2"
    val ssMethod: String = "",            // ss: lowercase cipher, validated against Xray 26.11.9's list
) {
    val isHysteria2: Boolean get() = protocol == PROTOCOL_HYSTERIA2
    val isTrojan: Boolean get() = protocol == PROTOCOL_TROJAN
    val isShadowsocks: Boolean get() = protocol == PROTOCOL_SHADOWSOCKS

    companion object {
        const val PROTOCOL_VLESS = "vless"
        const val PROTOCOL_HYSTERIA2 = "hysteria2"
        const val PROTOCOL_TROJAN = "trojan"
        const val PROTOCOL_SHADOWSOCKS = "shadowsocks"
        /** Only from Xray-JSON subscriptions (no vmess:// link support); always [rawOutbound]. */
        const val PROTOCOL_VMESS = "vmess"

        /**
         * Short user-facing protocol name ("VLESS", "Trojan", "SS", "Hysteria2", "VMess"). For an
         * Xray-JSON server [protocol] is its raw outbound's protocol, so the label matches it too.
         */
        fun protocolLabel(protocol: String): String = when (protocol.lowercase()) {
            PROTOCOL_HYSTERIA2, "hysteria" -> "Hysteria2"
            PROTOCOL_TROJAN -> "Trojan"
            PROTOCOL_SHADOWSOCKS -> "SS"
            PROTOCOL_VMESS -> "VMess"
            else -> "VLESS"
        }
    }
}
