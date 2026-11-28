package com.myappvpn.data.repository

import com.myappvpn.data.datastore.AppPreferences
import com.myappvpn.data.model.FetchTarget
import com.myappvpn.data.model.SubscriptionSource
import com.myappvpn.data.remote.SubscriptionUrls
import com.myappvpn.data.remote.UserAgents
import com.myappvpn.util.SubscriptionUrlValidator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the list of subscription sources: built-in (MyAppVPN) + custom (user-added).
 * Built-ins can be enabled/disabled but not deleted; custom ones can be added, toggled and deleted.
 *
 * Only ENABLED sources are fetched ([getEnabledChains]); disabled sources' servers are pruned by
 * ConfigRepository's refresh (ServerDao.applyRefresh deletes rows not in any enabled source).
 * The hidden zieng2 fallback is not a source here — ConfigRepository handles it.
 */
@Singleton
class SubscriptionRepository @Inject constructor(
    private val preferences: AppPreferences
) {
    /**
     * Serializes every read-modify-write of the subscription prefs (read via `first()`, write via
     * a setter = two separate DataStore transactions). All writers of these two keys go through
     * this singleton, so the in-process lock prevents lost updates (e.g. add + toggle racing).
     * TODO(AppPreferences owner): add atomic `updateCustomSubscriptionsJson(transform)` /
     *  `updateDisabledBuiltinSources(transform)` doing the RMW inside ONE dataStore.edit (like
     *  updateDnsServersJson) and switch to them; the mutex can then go.
     */
    private val prefsMutex = Mutex()

    sealed interface AddResult {
        data object Added : AddResult
        data object AlreadyAdded : AddResult
        data class Invalid(val reason: String) : AddResult
    }

    /** Reason string on failure, or null on success. */
    suspend fun addCustom(rawUrl: String, userAgent: String? = null): String? =
        when (val r = addCustomNamed(rawUrl, null, userAgent)) {
        AddResult.Added -> null
        AddResult.AlreadyAdded -> "Эта подписка уже добавлена"
        is AddResult.Invalid -> r.reason
    }

    /**
     * Adds an enabled custom subscription. [name] = display name (null/blank → derived from the
     * host). Same validation and URL dedupe as the manual add on the Subscriptions screen.
     * [userAgent] = optional custom User-Agent (blank → automatic).
     */
    suspend fun addCustomNamed(rawUrl: String, name: String?, userAgent: String? = null): AddResult {
        val url = rawUrl.trim()
        when (val v = SubscriptionUrlValidator.validate(url)) {
            is SubscriptionUrlValidator.Result.Invalid -> return AddResult.Invalid(v.reason)
            SubscriptionUrlValidator.Result.Valid -> {}
        }
        return prefsMutex.withLock {
            val current = readCustom()
            if (current.any { it.urls.firstOrNull() == url }) {
                AddResult.AlreadyAdded
            } else {
                writeCustom(
                    current + SubscriptionSource(
                        id = url,
                        name = name?.trim()?.takeIf { it.isNotEmpty() } ?: deriveName(url),
                        urls = listOf(url),
                        enabled = true,
                        isBuiltin = false,
                        userAgent = UserAgents.sanitize(userAgent),
                    )
                )
                AddResult.Added
            }
        }
    }

    suspend fun removeCustom(id: String) = prefsMutex.withLock {
        writeCustom(readCustom().filterNot { it.id == id })
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = prefsMutex.withLock {
        val builtin = SubscriptionUrls.BUILTIN_SOURCES.firstOrNull { it.id == id }
        if (builtin != null) {
            val disabled = preferences.disabledBuiltinSources.first().toMutableSet()
            if (enabled) disabled.remove(id) else disabled.add(id)
            preferences.setDisabledBuiltinSources(disabled)
        } else {
            writeCustom(readCustom().map { if (it.id == id) it.copy(enabled = enabled) else it })
        }
    }

    /** Sets (or clears, when blank) the custom User-Agent of a custom subscription. */
    suspend fun setUserAgent(id: String, userAgent: String?) = prefsMutex.withLock {
        val ua = UserAgents.sanitize(userAgent)
        val current = readCustom()
        if (current.none { it.id == id && it.userAgent != ua }) return@withLock
        writeCustom(current.map { if (it.id == id) it.copy(userAgent = ua) else it })
    }

    /**
     * Remembers the UA that produced servers for a custom subscription (tried first next time).
     * Our own default UA is stored as "nothing" — it is always tried first anyway. No-op if unchanged.
     */
    suspend fun rememberWorkingUserAgent(id: String, userAgent: String) = prefsMutex.withLock {
        val ua = UserAgents.sanitize(userAgent)?.takeUnless { UserAgents.isDefault(it) }
        val current = readCustom()
        if (current.none { it.id == id && it.workingUserAgent != ua }) return@withLock
        writeCustom(current.map { if (it.id == id) it.copy(workingUserAgent = ua) else it })
    }

    /** All sources for the UI: built-ins (with current enabled state) followed by custom ones. */
    val sources: Flow<List<SubscriptionSource>> = combine(
        preferences.customSubscriptionsJson,
        preferences.disabledBuiltinSources,
    ) { customJson, disabledBuiltins ->
        val builtins = SubscriptionUrls.BUILTIN_SOURCES.map {
            it.copy(enabled = it.id !in disabledBuiltins)
        }
        builtins + decodeCustom(customJson)
    }

    /**
     * Fetch targets of only the enabled sources: built-in mirror chains, then custom URLs (with
     * their User-Agent settings). Custom URLs are SSRF-validated (invalid skipped).
     */
    suspend fun getEnabledTargets(): List<FetchTarget> {
        val disabledBuiltins = preferences.disabledBuiltinSources.first()
        val builtins = SubscriptionUrls.BUILTIN_SOURCES
            .filter { it.id !in disabledBuiltins }
            .map { FetchTarget.Builtin(it.urls) }
        val customs = readCustom()
            .filter { it.enabled }
            .mapNotNull { s ->
                val url = s.urls.singleOrNull()?.takeIf { SubscriptionUrlValidator.isValid(it) }
                    ?: return@mapNotNull null
                FetchTarget.Custom(s.id, url, s.userAgent, s.workingUserAgent)
            }
        return builtins + customs
    }

    // ── Custom-subs JSON storage ─────────────────────────────────────────────────

    private suspend fun readCustom(): List<SubscriptionSource> =
        decodeCustom(preferences.customSubscriptionsJson.first())

    private suspend fun writeCustom(list: List<SubscriptionSource>) {
        preferences.setCustomSubscriptionsJson(encodeCustom(list))
    }

    internal companion object CustomJson {
        // Optional keys added in 2.4.0. Absent in older data (→ null = automatic); older app
        // versions simply ignore them, so the stored JSON stays compatible both ways.
        private const val KEY_USER_AGENT = "userAgent"
        private const val KEY_WORKING_UA = "workingUa"

        fun encodeCustom(list: List<SubscriptionSource>): String {
            val arr = JSONArray()
            list.forEach { s ->
                arr.put(JSONObject().apply {
                    put("name", s.name)
                    put("url", s.urls.firstOrNull() ?: "")
                    put("enabled", s.enabled)
                    s.userAgent?.let { put(KEY_USER_AGENT, it) }
                    s.workingUserAgent?.let { put(KEY_WORKING_UA, it) }
                })
            }
            return arr.toString()
        }

        fun decodeCustom(json: String): List<SubscriptionSource> = try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = o.optString("url").ifEmpty { return@mapNotNull null }
                SubscriptionSource(
                    id = url,
                    name = o.optString("name").ifEmpty { deriveName(url) },
                    urls = listOf(url),
                    enabled = o.optBoolean("enabled", true),
                    isBuiltin = false,
                    userAgent = UserAgents.sanitize(o.optString(KEY_USER_AGENT)),
                    workingUserAgent = UserAgents.sanitize(o.optString(KEY_WORKING_UA)),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }

        private fun deriveName(url: String): String =
            runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url
    }
}
