package com.myappvpn.data.repository

import java.util.concurrent.ConcurrentHashMap

/**
 * Servers whose outbound the bundled Xray refused or panicked on (found by the balancer
 * pre-flight in MyVpnService). Such a server can never work — no point in probing it again or
 * letting it take an Auto-pool slot — until its share link changes (subscription update), so the
 * entry is keyed by id AND the link it was found broken with. Process lifetime only: the DB
 * failure marks (markFailed / consecutive failures) are what persists.
 */
object BrokenServerRegistry {
    private val broken = ConcurrentHashMap<String, Int>()   // server id → hash of the broken link

    fun add(id: String, link: String) { broken[id] = link.hashCode() }

    fun isBroken(id: String, link: String): Boolean = broken[id] == link.hashCode()

    val size: Int get() = broken.size

    fun clear() = broken.clear()
}
