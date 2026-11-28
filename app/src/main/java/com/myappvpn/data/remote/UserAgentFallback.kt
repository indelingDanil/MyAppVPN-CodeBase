package com.myappvpn.data.remote

import com.myappvpn.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * User-Agent strings for subscription fetches. Panels (Marzban, Remnawave, 3x-ui) pick the
 * response format by UA; some paid providers block unknown UAs outright (502 / HTML).
 * We never send device ID / HWID / model — only these UA strings.
 */
object UserAgents {
    private const val DEFAULT_PREFIX = "MyAppVPN/"

    /** Neutral UA: Marzban / Remnawave / 3x-ui answer it with the default base64 link list. */
    val DEFAULT: String = DEFAULT_PREFIX + BuildConfig.VERSION_NAME

    /** Marzban/Remnawave usually answer links (base64) or, with custom JSON on, an Xray JSON array. */
    const val V2RAYNG = "v2rayNG/1.10.0"

    /** Providers that whitelist Happ often answer an Xray JSON array (not importable yet). */
    const val HAPP = "Happ/3.0.0"

    /** Tried in this order after [DEFAULT] for user-added subscriptions. */
    val FALLBACKS: List<String> = listOf(V2RAYNG, HAPP)

    const val MAX_LENGTH = 200

    /** Our own UA (any app version) — not worth remembering, it is tried first anyway. */
    fun isDefault(ua: String): Boolean = ua.startsWith(DEFAULT_PREFIX)

    /**
     * User-entered UA → a value OkHttp accepts as a header (printable ASCII only, ≤ [MAX_LENGTH]).
     * Blank → null (= automatic).
     */
    fun sanitize(raw: String?): String? =
        raw?.filter { it in ' '..'~' }?.trim()?.take(MAX_LENGTH)?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Fetches ONE user-added subscription URL, retrying with other User-Agents when the server
 * answers but the answer is useless:
 *
 *  - custom UA set by the user → only that UA (the user knows what the provider wants);
 *  - otherwise: the UA that worked last time (if any) → [UserAgents.DEFAULT] → [UserAgents.FALLBACKS].
 *
 * The next UA is tried only after a non-2xx answer ([SubscriptionFetcher.HttpStatusException]) or
 * a body with zero supported servers ([hasServers]). A network error / timeout stops the chain —
 * another UA won't fix an unreachable host. Each attempt ≤ [attemptTimeoutMs], the whole chain
 * ≤ [totalTimeoutMs], so a refresh stays bounded.
 *
 * [hasServers] is the format plug-in point: today it accepts link lists (plain or base64); an
 * Xray JSON importer (Happ answers) only has to make it return true for such bodies.
 */
class UserAgentFallback(
    private val fetch: suspend (url: String, userAgent: String) -> String,
    private val hasServers: suspend (text: String) -> Boolean,
    private val defaultUa: String = UserAgents.DEFAULT,
    private val fallbacks: List<String> = UserAgents.FALLBACKS,
    private val attemptTimeoutMs: Long = 12_000,
    private val totalTimeoutMs: Long = 30_000,
) {
    /** Result of a whole chain: [Success] or [Failed] (with what is known about why). */
    sealed interface Outcome

    /** A usable body and the UA that produced it. */
    data class Success(val text: String, val userAgent: String) : Outcome

    /**
     * No UA produced servers. [bodies] = 2xx answers that had no usable server (for the
     * "why is it empty" diagnosis); [lastHttpCode] = the last non-2xx status; both empty = unreachable.
     */
    data class Failed(val bodies: List<String>, val lastHttpCode: Int?) : Outcome

    private sealed interface Attempt {
        class Body(val text: String) : Attempt
        class Refused(val code: Int) : Attempt  // HTTP non-2xx: the server is up, try another UA
        data object Unreachable : Attempt      // network-level failure: stop
    }

    fun candidates(customUa: String?, rememberedUa: String?): List<String> {
        UserAgents.sanitize(customUa)?.let { return listOf(it) }
        val remembered = UserAgents.sanitize(rememberedUa)?.takeUnless { UserAgents.isDefault(it) }
        return (listOfNotNull(remembered, defaultUa) + fallbacks).distinct()
    }

    suspend fun fetch(url: String, customUa: String?, rememberedUa: String?): Success? =
        fetchOutcome(url, customUa, rememberedUa) as? Success

    suspend fun fetchOutcome(url: String, customUa: String?, rememberedUa: String?): Outcome {
        val bodies = ArrayList<String>(2)
        var lastCode: Int? = null
        val ok = withTimeoutOrNull(totalTimeoutMs) {
            for (ua in candidates(customUa, rememberedUa)) {
                val attempt = withTimeoutOrNull(attemptTimeoutMs) {
                    try {
                        Attempt.Body(fetch(url, ua))
                    } catch (e: SubscriptionFetcher.HttpStatusException) {
                        Attempt.Refused(e.code)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Attempt.Unreachable
                    }
                } ?: return@withTimeoutOrNull null                 // attempt timed out
                when (attempt) {
                    Attempt.Unreachable -> return@withTimeoutOrNull null
                    is Attempt.Refused -> { lastCode = attempt.code; continue }
                    is Attempt.Body -> if (hasServers(attempt.text)) {
                        return@withTimeoutOrNull Success(attempt.text, ua)
                    } else {
                        bodies += attempt.text
                    }
                }
            }
            null
        }
        return ok ?: Failed(bodies, lastCode)
    }
}
