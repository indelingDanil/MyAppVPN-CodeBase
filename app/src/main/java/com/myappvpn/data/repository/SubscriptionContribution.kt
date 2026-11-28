package com.myappvpn.data.repository

import com.myappvpn.data.model.EmptySubscriptionReason
import com.myappvpn.data.model.ServerProfile
import com.myappvpn.data.model.SubscriptionStatus

/**
 * What each user-added subscription really contributed to a refresh (pure, unit-tested): its
 * servers AFTER the country filter and the de-duplication, and how many of them other enabled
 * sources (built-in lists, other subscriptions) already give — the row must not say "Servers: 12"
 * when all 12 were filtered out or are already in the list.
 */
object SubscriptionContribution {

    /**
     * @param perSource parsed servers per fetched source (null = not fetched / failed); may be
     *   longer than [customIds] (an extra fallback list counts as "another source").
     * @param customIds the subscription id at each index of [perSource], null for built-in sources.
     * @param keep the refresh's own filter (blocked countries).
     */
    fun statuses(
        perSource: List<List<ServerProfile>?>,
        customIds: List<String?>,
        keep: (ServerProfile) -> Boolean,
    ): Map<String, SubscriptionStatus> {
        val kept = perSource.map { list -> list?.filter(keep)?.distinctBy { it.id } }
        val out = LinkedHashMap<String, SubscriptionStatus>()
        customIds.forEachIndexed { i, id ->
            if (id == null) return@forEachIndexed
            val raw = perSource.getOrNull(i) ?: return@forEachIndexed
            val mine = kept[i].orEmpty()
            if (raw.isNotEmpty() && mine.isEmpty()) {
                out[id] = SubscriptionStatus(servers = 0, empty = EmptySubscriptionReason(EmptySubscriptionReason.Kind.ALL_FILTERED))
                return@forEachIndexed
            }
            val elsewhere = HashSet<String>()
            kept.forEachIndexed { j, l -> if (j != i) l?.mapTo(elsewhere) { it.id } }
            out[id] = SubscriptionStatus(servers = mine.size, alreadyListed = mine.count { it.id in elsewhere })
        }
        return out
    }
}
