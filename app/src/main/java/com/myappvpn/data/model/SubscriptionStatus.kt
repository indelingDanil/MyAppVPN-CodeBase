package com.myappvpn.data.model

/**
 * Result of the last refresh of a user-added subscription (in memory, per process): how many
 * servers it gave, or — when none — why ([empty]). Shown on the Subscriptions screen.
 */
data class SubscriptionStatus(
    val servers: Int,
    /** Of [servers], how many other enabled sources already give (built-in list, other subscriptions). */
    val alreadyListed: Int = 0,
    val empty: EmptySubscriptionReason? = null,
)

/** Why a subscription produced no usable servers. */
data class EmptySubscriptionReason(
    val kind: Kind,
    /** HTTP status of the last refused attempt ([Kind.HTTP_ERROR]). */
    val httpCode: Int = 0,
    /** Rejected share links per reason (link-based kinds). */
    val counts: Map<Rejection, Int> = emptyMap(),
    /** Unsupported link schemes seen ("vmess", "tuic"…), for [Kind.UNSUPPORTED_PROTOCOLS]. */
    val schemes: List<String> = emptyList(),
) {
    enum class Kind {
        /** No answer at all (network error / timeout). */
        UNREACHABLE,
        /** Only non-2xx answers. */
        HTTP_ERROR,
        EMPTY_BODY,
        /** A web page instead of a list (panel login page, block page, wrong URL…). */
        HTML_PAGE,
        /** Xray JSON, but none of its outbounds is usable ([counts]: plaintext / other protocol / invalid). */
        XRAY_JSON_NO_SERVERS,
        /** Servers were found, but all are from countries the app filters out. */
        ALL_FILTERED,
        /** Neither share links nor importable Xray JSON (Clash YAML, sing-box, error JSON…). */
        UNSUPPORTED_FORMAT,
        /** Only links of protocols we don't support (vmess://, tuic://…). */
        UNSUPPORTED_PROTOCOLS,
        /** Every server is plaintext VLESS / Trojan to a public address — Xray 26 refuses those. */
        ALL_PLAINTEXT,
        /** Every server is Shadowsocks with a SIP003 plugin — Xray has none. */
        SS_PLUGINS,
        /** Links were found but none was usable, for mixed reasons ([counts]). */
        ALL_INVALID,
    }

    /** Why one share link was rejected. */
    enum class Rejection { PLAINTEXT, SS_PLUGIN, UNSUPPORTED_PROTOCOL, INVALID }

    val totalLinks: Int get() = counts.values.sum()
}
