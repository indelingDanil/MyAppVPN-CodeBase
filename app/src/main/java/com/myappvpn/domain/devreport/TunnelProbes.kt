package com.myappvpn.domain.devreport

import com.myappvpn.domain.validation.AppPathProbe
import com.myappvpn.domain.validation.DnsStage
import com.myappvpn.domain.validation.DnsWire
import com.myappvpn.domain.validation.ProbeErrors
import com.myappvpn.domain.validation.Socks5
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Probes through the session's local Xray SOCKS5 inbound (127.0.0.1:port, user/pass auth).
 * Our own app is excluded from the TUN, so this tests Xray → exit directly; the DNS probe sends
 * to the TUN's placeholder resolver 172.19.0.2:53 over UDP ASSOCIATE, which Xray's port-53 rule
 * hijacks into dns-out — exactly the path apps' DNS takes. All calls are blocking (run on IO).
 * The SOCKS5 / DNS wire code is shared with the app-path check (domain/validation).
 */
object TunnelProbes {

    /** Result of one probe: ok + short status + elapsed ms (+ optional detail). */
    data class Result(val ok: Boolean, val status: String, val ms: Long, val detail: String? = null)

    private fun elapsed(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    /** Authenticated SOCKS5 CONNECT to [host]:[port] (a domain is resolved by the exit). */
    private fun socksConnect(socksPort: Int, creds: Pair<String, String>?, host: String, port: Int, timeoutMs: Int): Socket {
        val s = Socket()
        try {
            s.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            s.soTimeout = timeoutMs
            s.tcpNoDelay = true
            val inp = DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            Socks5.greet(inp, out, creds?.first.orEmpty(), creds?.second.orEmpty())
            out.write(Socks5.connectRequest(host, port))
            out.flush()
            val rep = Socks5.readReply(inp)
            if (rep.rep != 0) throw Socks5.Refused("socks reply ${rep.rep} (${Socks5.replyName(rep.rep)})")
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }

    private fun tlsOver(raw: Socket, host: String, port: Int, timeoutMs: Int): SSLSocket {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
        ssl.soTimeout = timeoutMs
        ssl.startHandshake()
        return ssl
    }

    /**
     * SOCKS CONNECT to [host]:[port] (domain → resolved by the exit) + a TLS handshake.
     * Xray answers CONNECT before dialing, so only the handshake proves the path works.
     */
    fun tcpTls(socksPort: Int, creds: Pair<String, String>?, host: String, port: Int, timeoutMs: Int): Result {
        val t0 = System.nanoTime()
        var raw: Socket? = null
        return try {
            raw = socksConnect(socksPort, creds, host, port, timeoutMs)
            val ssl = tlsOver(raw, host, port, timeoutMs)
            val proto = ssl.session?.protocol.orEmpty()
            runCatching { ssl.close() }
            Result(true, "OK", elapsed(t0), proto.ifEmpty { null })
        } catch (e: Exception) {
            // A certificate complaint still means the server answered → the path works.
            val reason = ProbeErrors.reason(e)
            if (reason == "cert") Result(true, "OK", elapsed(t0), "tls: cert not trusted")
            else Result(false, reason, elapsed(t0))
        } finally {
            runCatching { raw?.close() }
        }
    }

    /** GET https://1.1.1.1/cdn-cgi/trace through SOCKS; detail = "loc=XX colo=YYY" only (never ip=). */
    fun cloudflareTrace(socksPort: Int, creds: Pair<String, String>?, timeoutMs: Int): Result {
        val t0 = System.nanoTime()
        var raw: Socket? = null
        return try {
            raw = socksConnect(socksPort, creds, "1.1.1.1", 443, timeoutMs)
            val ssl = tlsOver(raw, "1.1.1.1", 443, timeoutMs)
            ssl.outputStream.apply {
                write("GET /cdn-cgi/trace HTTP/1.1\r\nHost: 1.1.1.1\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            val buf = ByteArray(8192)
            var n = 0
            val ins = ssl.inputStream
            while (n < buf.size) {
                val r = try { ins.read(buf, n, buf.size - n) } catch (e: IOException) { if (n > 0) -1 else throw e }
                if (r < 0) break
                n += r
                if (String(buf, 0, n).contains("\nwarp=")) break
            }
            runCatching { ssl.close() }
            val text = String(buf, 0, n)
            val status = text.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()
            val fields = text.lines().mapNotNull { l ->
                val k = l.substringBefore('=', ""); if (k == "loc" || k == "colo") "$k=${l.substringAfter('=').trim()}" else null
            }
            if (status == 200) Result(true, "OK", elapsed(t0), fields.joinToString(" ").ifEmpty { null })
            else Result(false, if (status != null) "HTTP $status" else "bad response", elapsed(t0))
        } catch (e: Exception) {
            Result(false, ProbeErrors.reason(e), elapsed(t0))
        } finally {
            runCatching { raw?.close() }
        }
    }

    /**
     * DNS A query for [name] to 172.19.0.2:53 via SOCKS5 UDP ASSOCIATE (the app-path check's DNS
     * stage). [name] = null → a never-asked random name ([AppPathProbe.freshName]): proves the
     * live resolver answers, which a cached name can't (Xray serves stale entries for 24 h).
     * detail = "2 A: 1.2.3.4, …" / "NXDOMAIN (resolver answered)" / failure reason.
     */
    fun dnsViaUdpAssociate(socksPort: Int, creds: Pair<String, String>?, name: String?, budgetMs: Int = 5_000): Result {
        val t0 = System.nanoTime()
        val probe = AppPathProbe(socksPort, creds?.first.orEmpty(), creds?.second.orEmpty())
        return when (val st = if (name != null) probe.resolve(listOf(name), budgetMs) else probe.resolve(emptyList(), budgetMs, freshCheck = true)) {
            is DnsStage.Resolved ->
                if (name != null) Result(true, "OK", elapsed(t0), "${st.ips.size} A: " + st.ips.take(2).joinToString())
                else Result(true, "OK", elapsed(t0), DnsWire.rcodeName(st.rcode) + " (resolver answered)")
            is DnsStage.Failed -> Result(false, if (st.why.startsWith("timeout") || st.why.startsWith("resolver not")) "timeout" else "fail", elapsed(t0), st.why)
            is DnsStage.Unsupported -> Result(false, "unsupported", elapsed(t0), st.why)
        }
    }

    /** Short failure code of [t] (shared with the app-path check). */
    fun classify(t: Throwable): String = ProbeErrors.reason(t)
}
