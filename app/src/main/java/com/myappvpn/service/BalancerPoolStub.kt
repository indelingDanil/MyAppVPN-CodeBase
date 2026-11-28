// TEMP STUB — replaced by POOL (ConfigRepository gets the member function; delete this file at merge)
package com.myappvpn.service

import com.myappvpn.data.repository.BrokenServerRegistry
import com.myappvpn.data.repository.ConfigRepository
import com.myappvpn.data.repository.NetworkKey

import com.myappvpn.data.model.ServerProfile

/** Stand-in for POOL's `getBalancerPool(excluded, limit, net, tried)`: old order minus [tried]. */
suspend fun ConfigRepository.getBalancerPool(
    excludedCountries: Set<String>,
    limit: Int,
    net: NetworkKey,
    tried: Set<String> = emptySet(),
): List<ServerProfile> {
    @Suppress("UNUSED_VARIABLE") val unused = net
    return getServersExcludingCountries(excludedCountries)
        .filterNot { BrokenServerRegistry.isBroken(it.id, it.vlessUri) || it.id in tried }
        .take(limit)
}
