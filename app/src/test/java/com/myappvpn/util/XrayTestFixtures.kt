package com.myappvpn.util

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Share links / helpers shared by the Xray 26.11.9 config tests. */
object XrayTestFixtures {
    const val UUID = "0b0c4f8a-7d5e-4c2b-9f3a-1e2d3c4b5a69"
    /** A syntactically valid REALITY public key (32 bytes, base64url, no padding). */
    val PBK: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 7 + 3).toByte() })

    val REALITY_VISION = "vless://$UUID@203.0.113.7:443?security=reality&sni=www.microsoft.com&fp=chrome" +
        "&pbk=$PBK&sid=6ba85179e30d4fc2&flow=xtls-rprx-vision&type=tcp#NL%20reality"
    val TLS_WS = "vless://$UUID@example.com:443?security=tls&sni=cdn.example.com&type=ws" +
        "&path=%2Fws%3Fed%3D2048&host=cdn.example.com&fp=firefox#DE%20ws"
    // extra: host header (must go), xPaddingBytes "0-100" (must go), mixed xmux (maxConcurrency must go).
    private val XHTTP_EXTRA = "{\"headers\":{\"Host\":\"evil\",\"X-Test\":\"1\"},\"xPaddingBytes\":\"0-100\"," +
        "\"scMaxEachPostBytes\":\"500000-1000000\",\"noGRPCHeader\":true," +
        "\"xmux\":{\"maxConcurrency\":\"16-32\",\"maxConnections\":4,\"hKeepAlivePeriod\":30}}"
    val XHTTP_EXTRA_LINK = "vless://$UUID@x.example.org:443?security=tls&sni=x.example.org&type=xhttp" +
        "&path=%2Fxh&mode=packet-up&alpn=h2&extra=" + java.net.URLEncoder.encode(XHTTP_EXTRA, "UTF-8") + "#FI%20xhttp"
    val XHTTP_REALITY = "vless://$UUID@198.51.100.20:8443?security=reality&sni=www.apple.com&pbk=$PBK" +
        "&sid=ab&type=xhttp&path=%2F&mode=auto#US%20xhttp-reality"
    val GRPC_TLS = "vless://$UUID@grpc.example.net:443?security=tls&sni=grpc.example.net&type=grpc" +
        "&serviceName=svc#SE%20grpc"
    private val HY2_FM = "{\"quicParams\":{\"congestion\":\"bbr\",\"maxIdleTimeout\":30,\"keepAlivePeriod\":10}}"
    val HY2_SALAMANDER = "hysteria2://s3cret@hy.example.com:8443/?sni=hy.example.com&obfs=salamander" +
        "&obfs-password=obfspw&pinSHA256=" + "ab".repeat(32) + "&fm=" + java.net.URLEncoder.encode(HY2_FM, "UTF-8") + "#JP%20hy2"
    val HY2_PLAIN = "hy2://pw@hy2.example.com:443?sni=hy2.example.com#hy2%20plain"
    val HY2_QUIC_ONLY = "hysteria2://pw@hy3.example.com:443?sni=hy3.example.com&fm=" +
        java.net.URLEncoder.encode("{\"quicParams\":{\"congestion\":\"reno\"}}", "UTF-8") + "#hy3"
    val PLAINTEXT_PUBLIC = "vless://$UUID@8.8.4.4:80?security=none&type=tcp#plain"
    val PLAINTEXT_NO_SECURITY_PARAM = "vless://$UUID@plain.example.com:80?type=ws&path=%2F#plain2"
    val PLAINTEXT_PRIVATE = "vless://$UUID@192.168.1.10:10086?security=none&type=tcp#lan"

    fun outbounds(root: JSONObject): List<JSONObject> {
        val arr = root.getJSONArray("outbounds")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    fun outbound(root: JSONObject, tag: String): JSONObject =
        outbounds(root).first { it.optString("tag") == tag }

    fun fragmentMasks(o: JSONObject): List<JSONObject> {
        val tcp: JSONArray = o.optJSONObject("streamSettings")?.optJSONObject("finalmask")?.optJSONArray("tcp")
            ?: return emptyList()
        return (0 until tcp.length()).map { tcp.getJSONObject(it) }.filter { it.optString("type") == "fragment" }
    }
}
