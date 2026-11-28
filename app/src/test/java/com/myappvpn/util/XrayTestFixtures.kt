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
    // T14 parity with the JSON importer: a malformed 36-char id (Xray refuses the whole config) and
    // an unknown xhttp mode (falls back to "auto"), plus a short (≤ 30 bytes) non-UUID id Xray hashes.
    val BAD_UUID = "vless://0000000-zzzz-0000-0000-000000000000@203.0.113.9:443?security=tls&sni=a.example.com&type=ws#bad%20id"
    val ID_31_BYTES = "vless://" + "a".repeat(31) + "@203.0.113.9:443?security=tls&sni=a.example.com&type=ws#31%20bytes"
    val SHORT_TEXT_ID = "vless://my-secret-id@203.0.113.9:443?security=tls&sni=a.example.com&type=ws#short%20id"
    val XHTTP_BAD_MODE = "vless://$UUID@x.example.org:443?security=tls&sni=x.example.org&type=xhttp&path=%2Fxh&mode=multi#bad%20mode"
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

    // ── Share-link params (discussion #716) ──

    fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
    private fun b64u(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    /** 32-byte X25519-style key (any 32 bytes are accepted by Go's ecdh.X25519().NewPublicKey). */
    val X25519_KEY: String = b64u(ByteArray(32) { (it * 11 + 5).toByte() })
    /** A well-formed ML-KEM-768 encapsulation key: 768 12-bit coefficients < 3329, then 32 bytes rho. */
    val MLKEM_KEY: String = b64u(ByteArray(1184).also { b ->
        for (i in 0 until 384) {
            val d1 = (i * 7) % 3329
            val d2 = (i * 13 + 1) % 3329
            b[3 * i] = (d1 and 0xff).toByte()
            b[3 * i + 1] = ((d1 shr 8) or ((d2 and 0x0f) shl 4)).toByte()
            b[3 * i + 2] = (d2 shr 4).toByte()
        }
        for (i in 1152 until 1184) b[i] = i.toByte()
    })
    val ENC_X25519 = "mlkem768x25519plus.native.0rtt.$X25519_KEY"
    val ENC_MLKEM = "mlkem768x25519plus.xorpub.1rtt.100-111-1111.75-0-111.50-0-3333.$MLKEM_KEY"
    /** ML-DSA-65 public key size (Xray only checks the length when building). */
    val PQV: String = b64u(ByteArray(1952) { (it % 251).toByte() })
    val PIN_A = "ab".repeat(32)
    val PIN_B = "CD:".repeat(31) + "CD"

    /** VLESS Encryption without TLS to a PUBLIC address — legal in Xray 26.11.9. */
    val VLESS_ENC_PLAIN = "vless://$UUID@203.0.113.50:8443?security=none&type=tcp&encryption=${enc(ENC_MLKEM)}#enc"
    val VLESS_ENC_REALITY = "vless://$UUID@203.0.113.51:443?security=reality&sni=www.microsoft.com&pbk=$PBK" +
        "&sid=ab&flow=xtls-rprx-vision&type=tcp&encryption=${enc(ENC_X25519)}&pqv=$PQV#enc-reality"
    val TLS_PCS_VCN_ECH = "vless://$UUID@tls.example.com:443?security=tls&sni=front.example.com&type=tcp" +
        "&pcs=$PIN_A,${enc(PIN_B)},bad&vcn=tls.example.com,%20*.example.net" +
        "&ech=${enc("AGL+DQBeAAAgACA6OGdWtHwKDLEDt352vWfeTpLHQgFDECS7X2rJBqteKgAkAAEAAQABAAIAAQADAAIAAQACAAIAAgADAAMAAQADAAIAAwADAA9lY2guZXhhbXBsZS5jb20AAA==")}" +
        "&allowInsecure=1&insecure=1#tls-pcs"
    val GRPC_AUTHORITY_MULTI = "vless://$UUID@grpc2.example.net:443?security=tls&sni=grpc2.example.net&type=grpc" +
        "&serviceName=svc&authority=grpc-auth.example.net&mode=multi#grpc-multi"
    val GRPC_GUNA = "vless://$UUID@grpc3.example.net:443?security=tls&sni=grpc3.example.net&type=grpc" +
        "&serviceName=svc&mode=guna#grpc-guna"
    val KCP_SEED_HEADER = "vless://$UUID@203.0.113.60:4000?security=none&type=kcp&headerType=wechat-video" +
        "&seed=kcpseed&mtu=1350&tti=20&encryption=${enc(ENC_X25519)}#kcp"
    val KCP_PRIVATE_PLAIN = "vless://$UUID@10.0.0.5:4000?security=none&type=kcp#kcp-lan"
    private val FM_FRAGMENTS = "{\"tcp\":[{\"type\":\"fragment\",\"settings\":{\"packets\":\"tlshello\"," +
        "\"lengths\":[\"0\",\"104\",\"1\"],\"delays\":[\"0\"],\"maxSplit\":\"0\"}},{\"type\":\"fragment\"," +
        "\"settings\":{\"packets\":\"1-1\",\"length\":\"1-3\",\"delay\":\"5\",\"junk\":1}},{\"type\":\"noise\"}]," +
        "\"udp\":[{\"type\":\"noise\",\"settings\":{}}],\"quicParams\":{\"congestion\":\"bbr\"}}"
    val TLS_FM = "vless://$UUID@fm.example.com:443?security=tls&sni=fm.example.com&type=ws&path=%2F&fm=${enc(FM_FRAGMENTS)}#fm"
    private val XHTTP_NEW_EXTRA = "{\"xPaddingBytes\":\"100-1000\",\"xPaddingObfsMode\":true,\"xPaddingKey\":\"pad\"," +
        "\"xPaddingHeader\":\"X-Pad\",\"xPaddingPlacement\":\"header\",\"xPaddingMethod\":\"tokenish\"," +
        "\"uplinkHTTPMethod\":\"put\",\"sessionIDPlacement\":\"query\",\"sessionIDKey\":\"sid\"," +
        "\"sessionIDTable\":\"Base62\",\"sessionIDLength\":\"8-12\",\"seqPlacement\":\"header\",\"seqKey\":\"X-Seq\"," +
        "\"uplinkDataPlacement\":\"header\",\"uplinkDataKey\":\"X-Data\",\"bogus\":1," +
        "\"downloadSettings\":{\"address\":\"dl.example.com\",\"port\":443,\"network\":\"xhttp\",\"security\":\"tls\"," +
        "\"tlsSettings\":{\"serverName\":\"dl.example.com\",\"alpn\":[\"h2\"],\"fingerprint\":\"firefox\",\"allowInsecure\":true}," +
        "\"xhttpSettings\":{\"path\":\"/dl\",\"host\":\"dl.example.com\",\"xPaddingBytes\":\"0\",\"downloadSettings\":{}}," +
        "\"sockopt\":{\"dialerProxy\":\"x\"}}}"
    val XHTTP_NEW_FIELDS = "vless://$UUID@xh2.example.org:443?security=tls&sni=xh2.example.org&type=xhttp" +
        "&path=%2Fxh&mode=packet-up&extra=${enc(XHTTP_NEW_EXTRA)}#xhttp-new"

    // ── Trojan / Shadowsocks (T9) ──

    private fun b64(s: String): String = Base64.getEncoder().encodeToString(s.toByteArray())
    private fun b64urlNoPad(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
    val SS2022_KEY16: String = Base64.getEncoder().encodeToString(ByteArray(16) { (it + 1).toByte() })
    val SS2022_KEY32: String = Base64.getEncoder().encodeToString(ByteArray(32) { (it * 3 + 1).toByte() })
    val SS2022_KEY32B: String = Base64.getEncoder().encodeToString(ByteArray(32) { (it * 5 + 2).toByte() })

    /** Trojan, no `security` param (= tls), ws with a capitalised `Host` key (real lists have it). */
    val TROJAN_WS = "trojan://p%40ss@104.19.45.195:443?type=ws&path=%2F%3Fed%3D2560&Host=cdn.example.com" +
        "&fp=ios&alpn=http%2F1.1&allowInsecure=1#DE%20trojan"
    val TROJAN_TCP = "trojan://pw@trojan.example.com:443?security=tls&sni=trojan.example.com#trojan-tcp"
    val TROJAN_GRPC = "trojan://pw@grpc.example.org:443?security=tls&sni=grpc.example.org&type=grpc" +
        "&serviceName=tsvc&mode=multi&authority=auth.example.org&pcs=$PIN_A#trojan-grpc"
    val TROJAN_REALITY = "trojan://pw@198.51.100.30:443?security=reality&sni=www.apple.com&pbk=$PBK&sid=ab" +
        "&type=tcp&flow=xtls-rprx-vision#trojan-reality"
    val TROJAN_XHTTP_FM = "trojan://pw@xh.example.net:443?security=tls&sni=xh.example.net&type=xhttp&path=%2Fx" +
        "&mode=stream-one&fm=${enc(FM_FRAGMENTS)}#trojan-xhttp"
    val TROJAN_PLAIN_PUBLIC = "trojan://pw@8.8.8.8:80?security=none#plain"
    val TROJAN_PLAIN_PRIVATE = "trojan://pw@192.168.1.20:8080?security=none&type=tcp#lan"

    /** SIP002, base64url userinfo without padding. */
    val SS_AEAD = "ss://${b64urlNoPad("chacha20-ietf-poly1305:s3cret")}@ss.example.com:8388#FR%20ss"
    /** Same server, padded standard base64 + trailing "/" (must be ONE identity with [SS_AEAD]). */
    val SS_AEAD_PADDED = "ss://${b64("chacha20-ietf-poly1305:s3cret")}@ss.example.com:8388/#other%20name"
    /** Legacy whole-base64 form of the same server. */
    val SS_LEGACY = "ss://${b64("chacha20-ietf-poly1305:s3cret@ss.example.com:8388")}#legacy"
    val SS_AES = "ss://${b64("aes-256-gcm:pw")}@203.0.113.80:443#ss-aes"
    /** SIP002 plain userinfo, 2022 single key. */
    val SS_2022 = "ss://2022-blake3-aes-128-gcm:${enc(SS2022_KEY16)}@ss22.example.com:443#ss2022"
    /** 2022 multi-user "iPSK:uPSK". */
    val SS_2022_MULTI = "ss://2022-blake3-aes-256-gcm:${enc("$SS2022_KEY32:$SS2022_KEY32B")}@ss22m.example.com:443#ss2022m"
    val SS_2022_CHACHA = "ss://${b64("2022-blake3-chacha20-poly1305:$SS2022_KEY32")}@ss22c.example.com:443#ss2022c"
    val SS_PLUGIN = "ss://${b64("chacha20-ietf-poly1305:pw")}@ss.example.com:443?plugin=" +
        enc("v2ray-plugin;mode=websocket;host=ss.example.com;path=/x;tls") + "#plugin"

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
