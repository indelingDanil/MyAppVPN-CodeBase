package com.myappvpn.util

import com.myappvpn.util.XrayTestFixtures.PBK
import com.myappvpn.util.XrayTestFixtures.UUID
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Xray-JSON subscription bodies / outbounds (Remnawave "XRAY_JSON" / Marzban custom JSON shape). */
object XrayJsonFixtures {

    /** A full client config as Remnawave / Marzban serve it: remarks, dns, routing, inbounds, outbounds. */
    fun fullConfig(remarks: String, proxy: JSONObject, vararg extraOutbounds: JSONObject): JSONObject =
        JSONObject()
            .put("remarks", remarks)
            .put("dns", JSONObject().put("servers", JSONArray().put("1.1.1.1").put("8.8.8.8")))
            .put("routing", JSONObject().put("domainStrategy", "AsIs").put("rules", JSONArray().put(
                JSONObject().put("type", "field").put("protocol", JSONArray().put("bittorrent")).put("outboundTag", "block"))))
            .put("inbounds", JSONArray()
                .put(JSONObject().put("tag", "socks").put("port", 10808).put("listen", "127.0.0.1").put("protocol", "socks")
                    .put("settings", JSONObject().put("udp", true)))
                .put(JSONObject().put("tag", "http").put("port", 10809).put("listen", "127.0.0.1").put("protocol", "http")))
            .put("outbounds", JSONArray().apply {
                put(proxy)
                extraOutbounds.forEach { put(it) }
                put(JSONObject().put("tag", "dns-out").put("protocol", "dns"))
                put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
                put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
            })

    fun vlessOutbound(
        address: String,
        stream: JSONObject,
        flow: String = "",
        encryption: String = "none",
        id: String = UUID,
        tag: String = "proxy",
    ): JSONObject = JSONObject()
        .put("tag", tag)
        .put("protocol", "vless")
        .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject()
            .put("address", address).put("port", 443)
            .put("users", JSONArray().put(JSONObject()
                .put("id", id).put("encryption", encryption).put("flow", flow).put("level", 8).put("security", "auto"))))))
        .put("streamSettings", stream)
        .put("mux", JSONObject().put("enabled", false).put("concurrency", -1))

    /** The real provider's shape: VLESS over raw TCP with security "none" to a PUBLIC host. */
    fun plainTcpStream(): JSONObject = JSONObject()
        .put("network", "tcp").put("security", "none")
        .put("tcpSettings", JSONObject().put("header", JSONObject().put("type", "none")))

    fun realityStream(sni: String = "www.microsoft.com", pbk: String = PBK): JSONObject = JSONObject()
        .put("network", "tcp").put("security", "reality")
        .put("realitySettings", JSONObject()
            .put("serverName", sni).put("fingerprint", "chrome").put("publicKey", pbk)
            .put("shortId", "6ba85179e30d4fc2").put("spiderX", "/").put("show", false))
        .put("sockopt", JSONObject().put("tcpFastOpen", true).put("mark", 255))

    fun tlsWsStream(host: String = "cdn.example.com"): JSONObject = JSONObject()
        .put("network", "ws").put("security", "tls")
        .put("tlsSettings", JSONObject().put("serverName", host).put("fingerprint", "firefox")
            .put("alpn", JSONArray().put("http/1.1")).put("allowInsecure", false))
        .put("wsSettings", JSONObject().put("path", "/ws?ed=2048")
            .put("headers", JSONObject().put("Host", host)))

    fun xhttpRealityStream(): JSONObject = JSONObject()
        .put("network", "xhttp").put("security", "reality")
        .put("realitySettings", JSONObject().put("serverName", "www.apple.com").put("publicKey", PBK).put("shortId", "ab"))
        .put("xhttpSettings", JSONObject().put("path", "/xh").put("mode", "packet-up")
            .put("scMaxEachPostBytes", "500000-1000000")
            .put("xPaddingBytes", "0-100")                      // invalid for Xray → must be dropped
            .put("extra", JSONObject().put("noGRPCHeader", true)
                .put("headers", JSONObject().put("Host", "evil").put("X-Test", "1"))))

    fun trojanOutbound(address: String, stream: JSONObject, password: String = "tr-pass-123") = JSONObject()
        .put("tag", "proxy").put("protocol", "trojan")
        .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject()
            .put("address", address).put("port", 443).put("password", password).put("level", 1))))
        .put("streamSettings", stream)

    fun ssOutbound(address: String, method: String, password: String) = JSONObject()
        .put("tag", "proxy").put("protocol", "shadowsocks")
        .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject()
            .put("address", address).put("port", 8388).put("method", method).put("password", password).put("uot", true))))
        .put("streamSettings", JSONObject().put("network", "tcp"))

    fun vmessOutbound(address: String, stream: JSONObject, security: String = "auto") = JSONObject()
        .put("tag", "proxy").put("protocol", "vmess")
        .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject()
            .put("address", address).put("port", 443)
            .put("users", JSONArray().put(JSONObject().put("id", UUID).put("alterId", 0).put("security", security))))))
        .put("streamSettings", stream)

    fun hysteriaOutbound(address: String, version: Int = 2) = JSONObject()
        .put("tag", "proxy").put("protocol", "hysteria")
        .put("settings", JSONObject().put("version", version).put("address", address).put("port", 8443))
        .put("streamSettings", JSONObject()
            .put("network", "hysteria").put("security", "tls")
            .put("tlsSettings", JSONObject().put("serverName", address).put("alpn", JSONArray().put("h3")))
            .put("hysteriaSettings", JSONObject().put("version", 2).put("auth", "hy-auth-secret"))
            .put("finalmask", JSONObject()
                .put("udp", JSONArray().put(JSONObject().put("type", "salamander")
                    .put("settings", JSONObject().put("password", "obfs-pw"))))
                .put("quicParams", JSONObject().put("congestion", "bbr").put("maxIdleTimeout", 30))))

    /** v2rayNG / Happ style TLS fragment: a freedom outbound the proxy dials through. */
    fun fragmentFreedom(tag: String = "fragment", length: String = "100-200") = JSONObject()
        .put("tag", tag).put("protocol", "freedom")
        .put("settings", JSONObject().put("fragment", JSONObject()
            .put("packets", "tlshello").put("length", length).put("interval", "10-20")))
        .put("streamSettings", JSONObject().put("sockopt", JSONObject().put("TcpNoDelay", true).put("mark", 255)))

    val SS2022_KEY: String = Base64.getEncoder().encodeToString(ByteArray(32) { (it * 3 + 1).toByte() })
}
