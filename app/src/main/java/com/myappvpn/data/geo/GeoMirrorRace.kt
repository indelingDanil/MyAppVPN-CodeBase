package com.myappvpn.data.geo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/** A mirror that answered with a usable checksum, and how long that took. */
data class MirrorChecksum(val url: String, val sha256: String, val elapsedMs: Long)

/**
 * Picks download mirrors the way ConfigRepository.fetchFirstWorking picks subscription mirrors:
 * all mirrors are raced in parallel, but on the tiny `.sha256sum` files only — racing the 10–20 MB
 * databases themselves would burn traffic on every losing mirror. Blocked mirrors (GitHub release
 * downloads are often cut on RU mobile networks) simply time out in the background.
 *
 * The result is an ordered fallback list: the always-current [freshHost] first if it answered
 * within [graceMs] (CDN mirrors may serve a copy that is hours old), then everyone else in
 * arrival order. Each mirror's file is later verified against that mirror's OWN checksum, so a
 * stale-but-consistent CDN copy is still accepted when nothing better is reachable.
 */
object GeoMirrorRace {

    const val CHECKSUM_TIMEOUT_MS = 12_000L
    const val FRESH_GRACE_MS = 5_000L

    suspend fun race(
        file: String,
        mirrors: List<String>,
        fetchText: suspend (String) -> String,
        nowMs: () -> Long,
        timeoutMs: Long = CHECKSUM_TIMEOUT_MS,
        freshHost: String = GeoDataSource.FRESH_HOST,
        graceMs: Long = FRESH_GRACE_MS,
    ): List<MirrorChecksum> = coroutineScope {
        val start = nowMs()
        val answers = mirrors.map { url ->
            async {
                withTimeoutOrNull(timeoutMs) {
                    try {
                        val sha = GeoChecksum.parse(fetchText(GeoDataSource.checksumUrl(url)), file)
                        sha?.let { MirrorChecksum(url, it, nowMs() - start) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull()
        order(answers, freshHost, graceMs)
    }

    /** Fresh host first when it answered within [graceMs]; the rest by response time. */
    fun order(answers: List<MirrorChecksum>, freshHost: String, graceMs: Long): List<MirrorChecksum> {
        val byTime = answers.sortedBy { it.elapsedMs }
        val fresh = byTime.firstOrNull { hostOf(it.url) == freshHost && it.elapsedMs <= graceMs }
            ?: return byTime
        return listOf(fresh) + byTime.filter { it !== fresh }
    }

    fun hostOf(url: String): String? = runCatching { URI(url).host }.getOrNull()
}
