package com.myappvpn.domain.devreport

import java.net.URLDecoder

/**
 * Pulls what must never appear in a report out of a share link (vless://, hysteria2://, …):
 * hostnames (server address, sni, host) and secrets (uuid/password in userinfo, pbk, sid, spx,
 * paths, obfs passwords…). Pure; tolerant of malformed links.
 */
object ShareLinkSecrets {

    data class Extracted(val hosts: Set<String>, val secrets: Set<String>, val params: Map<String, String>)

    private val HOST_KEYS = setOf("sni", "host", "peer", "servername", "server_name")
    private val SECRET_KEYS = setOf(
        "pbk", "sid", "spx", "path", "servicename", "password", "obfs-password", "pass",
        "auth", "key", "publickey", "shortid", "seed", "mport", "pinsha256", "ech", "token",
    )

    fun extract(link: String): Extracted {
        val hosts = LinkedHashSet<String>()
        val secrets = LinkedHashSet<String>()
        val params = LinkedHashMap<String, String>()
        val afterScheme = link.substringAfter("://", "").substringBefore('#')
        if (afterScheme.isEmpty()) return Extracted(hosts, secrets, params)
        val authorityAndPath = afterScheme.substringBefore('?')
        val query = afterScheme.substringAfter('?', "")
        // Legacy ss://BASE64(method:password@host:port): the blob is a secret; its decoded form
        // yields the real host / password.
        if (link.startsWith("ss://", ignoreCase = true) && !authorityAndPath.contains('@')) {
            val blob = authorityAndPath.trimEnd('/')
            val decoded = legacySsDecode(blob)
            if (decoded != null && decoded.contains('@')) {
                val inner = extract("ss://$decoded")
                return Extracted(inner.hosts, inner.secrets + blob + decoded, params)
            }
        }
        val authority = authorityAndPath.substringBefore('/')
        if (authority.contains('@')) {
            val userInfo = authority.substringBeforeLast('@')
            secrets += userInfo
            secrets += decode(userInfo)
            userInfo.split(':').filter { it.isNotEmpty() }.forEach { secrets += it; secrets += decode(it) }
        }
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) hostPort.substringAfter('[').substringBefore(']')
        else hostPort.substringBeforeLast(':').takeIf { hostPort.count { it == ':' } == 1 } ?: hostPort
        if (host.isNotBlank()) hosts += host
        query.split('&').filter { it.contains('=') }.forEach { kv ->
            val k = decode(kv.substringBefore('=')).lowercase()
            val v = decode(kv.substringAfter('='))
            if (v.isEmpty()) return@forEach
            params[k] = v
            when {
                k in HOST_KEYS -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { hosts += it }
                k in SECRET_KEYS -> if (v.length >= 4 && v != "/") secrets += v
            }
        }
        return Extracted(hosts, secrets.filter { it.length >= 4 }.toSet(), params)
    }

    private fun legacySsDecode(blob: String): String? = runCatching {
        val b = blob.replace('-', '+').replace('_', '/').trimEnd('=')
        String(java.util.Base64.getDecoder().decode(b + "=".repeat((4 - b.length % 4) % 4)), Charsets.UTF_8)
    }.getOrNull()

    private fun decode(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }
}
