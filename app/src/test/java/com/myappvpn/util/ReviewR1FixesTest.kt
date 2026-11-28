package com.myappvpn.util

import com.myappvpn.data.model.VlessConfig
import com.myappvpn.data.parser.VlessUriParser
import com.myappvpn.util.XrayJsonFixtures.fragmentFreedom
import com.myappvpn.util.XrayJsonFixtures.fullConfig
import com.myappvpn.util.XrayJsonFixtures.hysteriaOutbound
import com.myappvpn.util.XrayJsonFixtures.realityStream
import com.myappvpn.util.XrayJsonFixtures.tlsWsStream
import com.myappvpn.util.XrayJsonFixtures.trojanOutbound
import com.myappvpn.util.XrayJsonFixtures.vlessOutbound
import com.myappvpn.util.XrayJsonFixtures.vmessOutbound
import com.myappvpn.util.XrayTestFixtures.PBK
import com.myappvpn.util.XrayTestFixtures.UUID
import com.myappvpn.util.XrayTestFixtures.enc
import com.myappvpn.util.XrayTestFixtures.fragmentMasks
import com.myappvpn.util.XrayTestFixtures.outbound
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixes for review R1 (config generation & parsing), each checked against Xray 26.11.9. */
class ReviewR1FixesTest {

    private fun p(uri: String) = VlessUriParser.parse(uri)
    private fun import(body: Any) = VlessUriParser.parseSubscription(body.toString())
    private fun stream(o: JSONObject) = o.getJSONObject("streamSettings")

    private val realityBase = "vless://$UUID@203.0.113.7:443?security=reality&sni=www.microsoft.com&pbk=$PBK&sid=ab&type=tcp"

    // ── 1. REALITY spiderX: anything Go's url.Parse rejects → "/" (Xray panics on it) ──

    @Test
    fun spiderX_urlParseFailures_fallBackToSlash() {
        for (bad in listOf("/100%", "/a%zz", "/%", "/%2", "/\u0001", "/a\u007fb", "/a#%zz", "/a#frag",
            "//[x", "//h:abc", "/a b", "/é", "abc", "")) {
            assertEquals("spiderX ${bad.toByteArray().toList()}", "/", XrayParamValidators.realitySpiderX(bad))
        }
        for (good in listOf("/", "/abc", "/?p=1-2&c=3&t=1-5", "/%2F%41", "/a?x=%7E", "/a;b=c")) {
            assertEquals(good, XrayParamValidators.realitySpiderX(good))
        }
    }

    @Test
    fun spiderX_fromLinks_neverReachesXrayUnparseable() {
        // "%2F100%25" decodes to "/100%"; "/100%" stays (stray '%'); "%2F%01" decodes to "/\u0001".
        for (spx in listOf("%2F100%25", "/100%", "%2F%01", "%2Fa%23%25zz")) {
            val c = p("$realityBase&spx=$spx#r") ?: error("dropped $spx")
            assertEquals("/", c.spiderX)
            val o = outbound(JSONObject(XrayConfigBuilder.build(c)), "proxy")
            assertEquals("/", stream(o).getJSONObject("realitySettings").getString("spiderX"))
        }
        val t = p("trojan://pw@198.51.100.30:443?security=reality&sni=www.apple.com&pbk=$PBK&sid=ab&type=tcp&spx=%2F100%25#t")
        assertEquals("/", t!!.spiderX)
        assertEquals("/?p=1-2", p("$realityBase&spx=${enc("/?p=1-2")}#ok")!!.spiderX)
    }

    @Test
    fun spiderX_fromJson_andDownloadSettings_sanitized() {
        val s = realityStream()
        s.getJSONObject("realitySettings").put("spiderX", "/100%")
        val (c, stored) = import(vlessOutbound("203.0.113.7", s)).single()
        assertEquals("/", c.spiderX)
        assertEquals("/", stream(JSONObject(stored)).getJSONObject("realitySettings").getString("spiderX"))

        val dl = JSONObject().put("address", "dl.example.com").put("port", 443).put("network", "xhttp")
            .put("security", "reality").put("realitySettings", JSONObject().put("publicKey", PBK).put("shortId", "ab")
                .put("serverName", "dl.example.com").put("spiderX", "/\u0001"))
        val clean = XrayJsonSanitizer.xhttpExtra(JSONObject().put("downloadSettings", dl), "auto")
        assertEquals("/", clean.getJSONObject("downloadSettings").getJSONObject("realitySettings").getString("spiderX"))
    }

    // ── 2. alpn: only h3 / h2 / http/1.1 (no fromMitm), case-insensitive, deduplicated ──

    @Test
    fun alpn_sharedValidator() {
        assertEquals(listOf("h2", "http/1.1", "h3"),
            XrayParamValidators.alpn(listOf("H2", "fromMitm", "h2", "HTTP/1.1", " h3 ", "spdy/3", null)))
        assertEquals(listOf("h2", "http/1.1"), XrayParamValidators.alpn("h2,FROMMITM,http/1.1"))
        assertEquals(emptyList<String>(), XrayParamValidators.alpn("fromMitm"))
        assertEquals(emptyList<String>(), XrayParamValidators.alpn(null as String?))
    }

    @Test
    fun alpn_appliedToEveryProtocolAndPath() {
        val tls = "vless://$UUID@tls.example.com:443?security=tls&sni=tls.example.com&type=tcp"
        assertEquals(listOf("h2"), p("$tls&alpn=h2,fromMitm#v")!!.alpn)
        val vOut = outbound(JSONObject(XrayConfigBuilder.build(p("$tls&alpn=fromMitm,H2,h2#v")!!)), "proxy")
        assertEquals(JSONArray().put("h2").toString(), stream(vOut).getJSONObject("tlsSettings").getJSONArray("alpn").toString())
        assertEquals(listOf("http/1.1"), p("trojan://pw@t.example.com:443?alpn=fromMitm,http%2F1.1#t")!!.alpn)
        // Hysteria2: nothing valid left → its default h3.
        assertEquals(listOf("h3"), p("hy2://pw@hy.example.com:443?alpn=fromMitm,foo#h")!!.alpn)
        assertEquals(listOf("h3", "h2"), p("hy2://pw@hy.example.com:443?alpn=H3,h2,fromMitm#h")!!.alpn)

        // Xray JSON: tls alpn, hysteria alpn, downloadSettings alpn.
        val ws = tlsWsStream("v.example.com")
        ws.getJSONObject("tlsSettings").put("alpn", JSONArray().put("h2").put("fromMitm"))
        for (o in listOf(vlessOutbound("v.example.com", ws), trojanOutbound("t.example.com", ws), vmessOutbound("m.example.com", ws))) {
            val stored = JSONObject(import(o).single().second)
            assertEquals("[\"h2\"]", stream(stored).getJSONObject("tlsSettings").getJSONArray("alpn").toString())
        }
        val hy = hysteriaOutbound("hy.example.com")
        hy.getJSONObject("streamSettings").getJSONObject("tlsSettings").put("alpn", JSONArray().put("h3").put("fromMitm"))
        assertEquals(listOf("h3"), import(hy).single().first.alpn)
        val dl = JSONObject().put("address", "dl.example.com").put("port", 443).put("security", "tls")
            .put("tlsSettings", JSONObject().put("alpn", JSONArray().put("fromMitm").put("h2")))
        val clean = XrayJsonSanitizer.xhttpExtra(JSONObject().put("downloadSettings", dl), "auto")
        assertEquals("[\"h2\"]", clean.getJSONObject("downloadSettings").getJSONObject("tlsSettings").getJSONArray("alpn").toString())
        val dlOnlyMitm = JSONObject(dl.toString()).put("tlsSettings", JSONObject().put("alpn", JSONArray().put("fromMitm")))
        val clean2 = XrayJsonSanitizer.xhttpExtra(JSONObject().put("downloadSettings", dlOnlyMitm), "auto")
        assertTrue(!clean2.getJSONObject("downloadSettings").getJSONObject("tlsSettings").has("alpn"))
    }

    // ── 3. host validation: no env:, hostname / IPv4 / IPv6 charset, IDN → punycode ──

    @Test
    fun serverAddress_validator() {
        assertEquals("example.com", XrayParamValidators.serverAddress(" example.com "))
        assertEquals("203.0.113.7", XrayParamValidators.serverAddress("203.0.113.7"))
        assertEquals("2001:db8::1", XrayParamValidators.serverAddress("[2001:db8::1]"))
        assertEquals("::ffff:1.2.3.4", XrayParamValidators.serverAddress("::ffff:1.2.3.4"))
        assertEquals("my_host.example.com", XrayParamValidators.serverAddress("my_host.example.com"))
        assertEquals("xn--e1afmkfd.xn--p1ai", XrayParamValidators.serverAddress("пример.рф"))
        for (bad in listOf("env:HOME", "env:ANDROID_DATA", "ex ample.com", "a\"b", "a/b", "a@b", "-a.com", ".a.com",
            "1:2:3", "fe80::1%wlan0", "", "[]", "a".repeat(254))) {
            assertNull(bad, XrayParamValidators.serverAddress(bad))
        }
    }

    @Test
    fun envAndJunkHosts_dropTheServer_everywhere() {
        assertNull(p("vless://$UUID@env:ANDROID_DATA:443?security=tls&sni=a.example.com&type=tcp#e"))
        assertNull(p("trojan://pw@env:HOME:443#e"))
        assertNull(p("hy2://pw@env:HOME:443#e"))
        assertNull(p("ss://${java.util.Base64.getEncoder().encodeToString("aes-256-gcm:pw".toByteArray())}@env:HOME:443#e"))
        assertNull(p("vless://$UUID@bad%20host:443?security=tls&sni=a.example.com&type=tcp#e"))
        val idn = p("vless://$UUID@пример.рф:443?security=tls&sni=a.example.com&type=tcp#idn")
        assertEquals("xn--e1afmkfd.xn--p1ai", idn!!.address)

        assertTrue(import(vlessOutbound("env:HOME", realityStream())).isEmpty())
        assertTrue(import(hysteriaOutbound("env:HOME")).isEmpty())
        val dl = JSONObject().put("address", "env:HOME").put("port", 443).put("security", "tls")
        assertTrue(!XrayJsonSanitizer.xhttpExtra(JSONObject().put("downloadSettings", dl), "auto").has("downloadSettings"))
    }

    // ── 4. Hysteria2 fm udp masks: server-paired / unknown → dropped; gecko packetSize kept ──

    private fun hy2Fm(fm: String) = p("hysteria2://pw@hy.example.com:443/?sni=hy.example.com&fm=${enc(fm)}#h")

    @Test
    fun hy2_fmUdpMasks_mirrorFinalMaskRules() {
        for (t in listOf("realm", "xdns", "xicmp", "sudoku", "header-custom", "mkcp-legacy", "whatever")) {
            assertNull(t, hy2Fm("{\"udp\":[{\"type\":\"$t\",\"settings\":{}}]}"))
        }
        assertNull(hy2Fm("{\"udp\":[{\"type\":\"salamander\",\"settings\":{\"password\":\"a\"}}," +
            "{\"type\":\"salamander\",\"settings\":{\"password\":\"b\"}}]}"))
        assertNull(hy2Fm("{\"udp\":[{\"type\":\"salamander\",\"settings\":{\"password\":\"a\",\"packetSize\":\"100-4096\"}}]}"))
        assertNull(hy2Fm("{\"udp\":[{\"type\":\"salamander\",\"settings\":{}}]}"))
        // client-only masks are dropped, the server stays
        val hop = hy2Fm("{\"udp\":[{\"type\":\"udphop\",\"settings\":{\"ports\":\"20000-30000\"}},{\"type\":\"noise\"}]}")
        assertNotNull(hop)
        assertEquals("", hop!!.hyObfsPassword)

        val gecko = hy2Fm("{\"udp\":[{\"type\":\"salamander\",\"settings\":{\"password\":\"pw2\",\"packetSize\":\"200-100\"}}]}")!!
        assertEquals("pw2", gecko.hyObfsPassword)
        assertEquals("200-100", gecko.hyObfsPacketSize)
        val mask = stream(outbound(JSONObject(XrayConfigBuilder.build(gecko)), "proxy"))
            .getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0).getJSONObject("settings")
        assertEquals("pw2", mask.getString("password"))
        assertEquals("200-100", mask.getString("packetSize"))
        val single = hy2Fm("{\"udp\":[{\"type\":\"salamander\",\"settings\":{\"password\":\"pw2\",\"packetSize\":1200}}]}")!!
        val m2 = stream(outbound(JSONObject(XrayConfigBuilder.build(single)), "proxy"))
            .getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0).getJSONObject("settings")
        assertEquals(1200, m2.getInt("packetSize"))
    }

    @Test
    fun hy2_jsonImport_keepsGeckoPacketSize() {
        val hy = hysteriaOutbound("hy.example.com")
        hy.getJSONObject("streamSettings").getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0)
            .getJSONObject("settings").put("packetSize", "100-1200")
        val (c, stored) = import(hy).single()
        assertEquals("100-1200", c.hyObfsPacketSize)
        val s = stream(JSONObject(stored)).getJSONObject("finalmask").getJSONArray("udp").getJSONObject(0).getJSONObject("settings")
        assertEquals("100-1200", s.getString("packetSize"))
        // and the stored row re-parses to the same thing (connect path)
        assertEquals("100-1200", VlessUriParser.parse(stored)!!.hyObfsPacketSize)

        val realm = hysteriaOutbound("hy.example.com")
        realm.getJSONObject("streamSettings").getJSONObject("finalmask").getJSONArray("udp")
            .put(JSONObject().put("type", "realm").put("settings", JSONObject()))
        assertTrue(import(realm).isEmpty())
    }

    // ── 5. "Обход DPI" strip: a provider mask with our values is never removed ──

    @Test
    fun dpiToggle_keepsProviderMaskWithIdenticalValues() {
        val same = "{\"tcp\":[{\"type\":\"fragment\",\"settings\":{\"packets\":\"tlshello\",\"length\":\"100-200\",\"delay\":\"10-20\"}}]}"
        // also the descending spelling of the same values: sanitized to ascending, so not "ours"
        val desc = "{\"tcp\":[{\"type\":\"fragment\",\"settings\":{\"packets\":\"tlshello\",\"length\":\"200-100\",\"delay\":\"20-10\"}}]}"
        for (fm in listOf(same, desc)) {
            val c = p("vless://$UUID@tls.example.com:443?security=tls&sni=tls.example.com&type=ws&fm=${enc(fm)}#f")!!
            val root = JSONObject(XrayConfigBuilder.build(c))
            for (on in listOf(true, false, true, false, false)) {
                XrayConfigBuilder.applyTlsFragment(root, on)
                val masks = fragmentMasks(outbound(root, "proxy"))
                assertEquals("on=$on", 1, masks.size)   // provider mask kept; ours never stacked on a tlshello mask
                assertEquals("100-200", masks[0].getJSONObject("settings").getString("length"))
            }
        }
        // JSON import: a dialerProxy freedom fragment with our exact values survives DPI off as well.
        val stream = realityStream().put("sockopt", JSONObject().put("dialerProxy", "fragment"))
        val c = import(fullConfig("f", vlessOutbound("203.0.113.7", stream), fragmentFreedom())).single().first
        val root = JSONObject(XrayConfigBuilder.build(c))
        XrayConfigBuilder.applyTlsFragment(root, false)
        assertEquals(1, fragmentMasks(outbound(root, "proxy")).size)
        // our own mask is still added / removed cleanly
        val plain = JSONObject(XrayConfigBuilder.build(p(XrayTestFixtures.TLS_WS)!!))
        XrayConfigBuilder.applyTlsFragment(plain, true)
        assertEquals("200-100", fragmentMasks(outbound(plain, "proxy")).single().getJSONObject("settings").getString("length"))
        XrayConfigBuilder.applyTlsFragment(plain, false)
        assertTrue(fragmentMasks(outbound(plain, "proxy")).isEmpty())
    }

    // ── 6. VLESS:// in any case ──

    @Test
    fun uppercaseVlessScheme_isParsed() {
        val link = XrayTestFixtures.REALITY_VISION.replaceFirst("vless://", "VLESS://")
        assertTrue(VlessUriParser.isSupportedLink(link))
        val c = p(link)
        assertNotNull(c)
        assertEquals(p(XrayTestFixtures.REALITY_VISION), c)
        assertEquals(VlessUriParser.stableId(XrayTestFixtures.REALITY_VISION), VlessUriParser.stableId(link))
        assertEquals(2, VlessUriParser.parseSubscription(link + "\n" + XrayTestFixtures.TLS_WS.replaceFirst("vless", "Vless")).size)
    }

    // ── 7. JSON identity: from validated fields, not the builder's JSON spelling ──

    @Test
    fun jsonIdentity_survivesBuilderSpellingChanges() {
        val ws = tlsWsStream("v.example.com")
        val (_, stored) = import(vlessOutbound("v.example.com", ws)).single()
        val id = VlessUriParser.stableId(stored)
        // What a future builder could change without changing the server: drop a default
        // (fingerprint chrome / spiderX "/"), move the ws Host into headers, add an empty field.
        val respelled = JSONObject(stored)
        val st = stream(respelled)
        val wsSettings = st.getJSONObject("wsSettings")
        val host = wsSettings.optString("host")
        wsSettings.remove("host")
        wsSettings.put("headers", JSONObject().put("Host", host))
        st.put("sockopt", JSONObject())
        respelled.put("mux", JSONObject().put("enabled", false))
        assertEquals(id, VlessUriParser.stableId(respelled.toString()))

        val r = import(vlessOutbound("203.0.113.7", realityStream())).single().second
        val r2 = JSONObject(r)
        stream(r2).getJSONObject("realitySettings").remove("spiderX")   // "" and "/" are the same
        assertEquals(VlessUriParser.stableId(r), VlessUriParser.stableId(r2.toString()))

        // A real server difference still changes the id.
        assertNotEquals(id, VlessUriParser.stableId(import(vlessOutbound("w.example.com", ws)).single().second))
        val vm1 = import(vmessOutbound("m.example.com", ws)).single().second
        val vm2 = import(vmessOutbound("m.example.com", ws, security = "aes-128-gcm")).single().second
        assertNotEquals(VlessUriParser.stableId(vm1), VlessUriParser.stableId(vm2))
    }

    // ── defence in depth: one bad balancer member becomes a same-tag blackhole ──

    @Test
    fun balancer_quarantinesAnOutboundXrayWouldRefuse() {
        val good = p(XrayTestFixtures.REALITY_VISION)!!
        val badRaw = JSONObject(XrayConfigBuilder.buildProxyOutbound(p(XrayTestFixtures.TLS_WS)!!).toString()).apply {
            remove("tag")
            stream(this).getJSONObject("tlsSettings").put("alpn", JSONArray().put("h2").put("fromMitm"))
        }
        val bad = good.copy(rawOutbound = badRaw.toString(), protocol = VlessConfig.PROTOCOL_VLESS, security = "tls")
        val envRaw = JSONObject(XrayConfigBuilder.buildProxyOutbound(good).toString()).apply {
            remove("tag")
            getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).put("address", "env:HOME")
        }
        val spx = JSONObject(XrayConfigBuilder.buildProxyOutbound(good).toString()).apply {
            remove("tag")
            stream(this).getJSONObject("realitySettings").put("spiderX", "/100%")
        }
        assertEquals("alpn", XrayOutboundGuard.problem(badRaw))
        assertEquals("address", XrayOutboundGuard.problem(envRaw))
        assertEquals("spiderX", XrayOutboundGuard.problem(spx))
        assertNull(XrayOutboundGuard.problem(XrayConfigBuilder.buildProxyOutbound(good)))

        val pool = listOf(good, bad, good.copy(rawOutbound = envRaw.toString()), good.copy(rawOutbound = spx.toString()), good)
        val root = JSONObject(XrayConfigBuilder.buildBalancer(pool))
        assertEquals(listOf("vless", "blackhole", "blackhole", "blackhole", "vless"),
            (0 until 5).map { outbound(root, "proxy-$it").getString("protocol") })
    }
}
