package com.myappvpn.data.geo

/**
 * Where Xray's routing databases (geoip.dat / geosite.dat) come from.
 *
 * The bundled copies in `assets/xray/` are the Loyalsoldier/v2ray-rules-dat build (same tag set:
 * geoip has CLOUDFLARE/TELEGRAM/…/RU/PRIVATE, geosite = v2fly domain-list-community + extras, has CATEGORY-RU, CATEGORY-ADS-ALL…;
 * NOT the 22-tag geoip of the Xray-core release zip, NOT runetfreedom), so the
 * weekly update pulls the same files from the same project. Loyalsoldier rebuilds daily and pushes
 * every build both as a GitHub release ("latest") and to the `release` branch, each file with a
 * `<name>.sha256sum` next to it — so branch-serving CDNs (jsDelivr) work as mirrors too.
 */
object GeoDataSource {
    const val REPO = "Loyalsoldier/v2ray-rules-dat"

    const val GEOIP = "geoip.dat"
    const val GEOSITE = "geosite.dat"
    val FILES = listOf(GEOIP, GEOSITE)

    /** raw.githubusercontent.com serves the branch without CDN lag → preferred when it answers. */
    const val FRESH_HOST = "raw.githubusercontent.com"

    /** Hard cap of a single streamed download (current sizes: geoip ~17 MB, geosite ~12 MB). */
    const val MAX_FILE_BYTES = 40L * 1024 * 1024

    /** Anything smaller is certainly not a full database (error page, truncated push…). */
    const val MIN_FILE_BYTES = 512L * 1024

    /**
     * Tags the validation config references: `xray run -test` fails unless every one of them
     * can be loaded from the staged files. Must cover EVERY tag our routing references — a set
     * lacking one would make Xray refuse to start, so it is rejected and the current set kept.
     * Exactly the tags XrayConfigBuilder emits (geoip:private everywhere, the "RU sites → direct"
     * rules of T12b) — enforced by GeoTagsSyncTest, so the lists can't drift. (geosite:private /
     * category-ads-all were listed before but nothing references them: an update lacking them
     * would have been rejected for no reason.)
     */
    val REQUIRED_GEOIP_TAGS = listOf("private", "ru")
    val REQUIRED_GEOSITE_TAGS = listOf(
        "category-ru", "category-media-ru", "category-gov-ru", "category-ecommerce-ru",
        "category-retail-ru", "category-entertainment-ru",
        "rutracker", "yandex", "vk", "mailru-group", "avito",
    )

    /** Mirror URLs of [file], same order of preference as they're raced (see [GeoMirrorRace]). */
    fun mirrors(file: String): List<String> = listOf(
        "https://raw.githubusercontent.com/$REPO/release/$file",
        "https://github.com/$REPO/releases/latest/download/$file",
        "https://cdn.jsdelivr.net/gh/$REPO@release/$file",
        "https://fastly.jsdelivr.net/gh/$REPO@release/$file",
        "https://testingcf.jsdelivr.net/gh/$REPO@release/$file",
    )

    /** The published checksum file of a mirror URL (`sha256sum` format: "<hex>  <name>"). */
    fun checksumUrl(fileUrl: String): String = "$fileUrl.sha256sum"
}
