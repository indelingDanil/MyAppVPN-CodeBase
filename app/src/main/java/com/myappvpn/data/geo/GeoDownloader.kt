package com.myappvpn.data.geo

import com.myappvpn.data.remote.SubscriptionFetcher
import com.myappvpn.data.remote.UserAgents
import com.myappvpn.util.SubscriptionUrlValidator
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Streams a geo database straight to a file (never into memory) with its own size cap
 * ([GeoDataSource.MAX_FILE_BYTES]) — SubscriptionFetcher's 8 MB in-memory cap is for subscription
 * bodies. Same safety rules as SubscriptionFetcher: SSRF-safe DNS client, https-only, redirects
 * followed manually and re-validated per hop, real cancellation, SOCKS through the tunnel when
 * [socksPort] > 0 (credentials via the service's global java.net.Authenticator).
 */
@Singleton
class GeoDownloader @Inject constructor(
    @Named(SubscriptionFetcher.SUBSCRIPTION_CLIENT) baseClient: OkHttpClient,
) {
    companion object {
        private const val MAX_REDIRECTS = 5
    }

    // The subscription client has a 15 s callTimeout — far too short for ~20 MB over a slow link.
    private val client: OkHttpClient = baseClient.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()

    /** Downloads [url] into [dest]; returns the SHA-256 (lowercase hex) of what was written. */
    suspend fun download(url: String, dest: File, socksPort: Int, maxBytes: Long = GeoDataSource.MAX_FILE_BYTES): String {
        val effective = if (socksPort > 0) {
            client.newBuilder().proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))).build()
        } else client
        if (!SubscriptionUrlValidator.isValid(url)) throw IOException("Blocked URL")
        var current: HttpUrl = url.toHttpUrlOrNull() ?: throw IOException("Malformed URL")
        repeat(MAX_REDIRECTS + 1) {
            val location = fetchOnce(effective, current, dest, maxBytes)
            if (location == null) return GeoChecksum.sha256(dest)   // from disk: exactly what was stored
            val next = current.resolve(location) ?: throw IOException("Malformed redirect")
            if (!SubscriptionUrlValidator.isValid(next.toString())) throw IOException("Blocked redirect target")
            current = next
        }
        throw IOException("Too many redirects")
    }

    /** null = body written to [dest]; non-null = redirect Location. */
    private suspend fun fetchOnce(client: OkHttpClient, url: HttpUrl, dest: File, maxBytes: Long): String? {
        val request = Request.Builder().url(url).get()
            .header("User-Agent", UserAgents.DEFAULT)
            .header("Accept", "*/*")
            .build()
        return suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    runCatching { response.use { handle(it, dest, maxBytes) } }.fold(
                        onSuccess = { cont.resume(it) },
                        onFailure = { cont.resumeWithException(it) },
                    )
                }
            })
        }
    }

    private fun handle(response: Response, dest: File, maxBytes: Long): String? {
        if (response.isRedirect) {
            return response.header("Location") ?: throw IOException("Redirect without Location")
        }
        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
        val body = response.body ?: throw IOException("Empty body")
        val declared = body.contentLength()
        if (declared > maxBytes) throw IOException("File too large ($declared bytes)")
        var total = 0L
        try {
            body.byteStream().use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw IOException("File exceeds $maxBytes bytes")
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
        if (declared >= 0 && total != declared) {
            dest.delete()
            throw IOException("Truncated download ($total of $declared bytes)")
        }
        return null
    }
}
