package com.myappvpn.domain.devreport

import org.json.JSONArray
import org.json.JSONObject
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
        "encryption", "spiderx", "privatekey", "secretkey", "user",
    )

    /** Placeholder values that are no secret (VLESS `encryption=none`…): masking them would hit every "none" in the log. */
    private val NOT_SECRET_VALUES = setOf("none", "auto", "zero", "/")

    /** A secret value + its "."-separated parts (VLESS `mlkem768x25519plus.native.0rtt.<key>…`). */
    private fun addSecret(secrets: MutableSet<String>, v: String) {
        if (v.length < 4 || v.lowercase() in NOT_SECRET_VALUES) return
        secrets += v
        if (v.contains('.')) v.split('.').filter { it.length >= 24 }.forEach { secrets += it }
    }

    fun extract(link: String): Extracted {
        val hosts = LinkedHashSet<String>()
        val secrets = LinkedHashSet<String>()
        val params = LinkedHashMap<String, String>()
        if (link.trimStart().startsWith("{")) return extractJson(link, hosts, secrets, params)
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
            // SIP002 ss://BASE64URL(method:password)@host:port — the password is only in the decoded form.
            if (link.startsWith("ss://", ignoreCase = true) && !decode(userInfo).contains(':')) {
                // Raw / %-unescaped first: URLDecoder would turn a base64 '+' into a space.
                val pct = userInfo.replace("%3D", "=", ignoreCase = true).replace("%2B", "+", ignoreCase = true).replace("%2F", "/", ignoreCase = true)
                listOf(userInfo, pct, decode(userInfo)).firstNotNullOfOrNull { b64 ->
                    legacySsDecode(b64)?.takeIf { it.contains(':') && it.none { c -> c.isISOControl() || c == '�' } }
                }?.let { plain ->
                    secrets += plain
                    secrets += plain.substringAfter(':')
                }
            }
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
                k in SECRET_KEYS -> addSecret(secrets, v)
            }
        }
        return Extracted(hosts, secrets.filter { it.length >= 4 }.toSet(), params)
    }

    // Xray-JSON outbound keys (lowercased): servers imported from Xray-JSON subscriptions store
    // their sanitized outbound JSON in place of a share link.
    private val JSON_HOST_KEYS = HOST_KEYS + setOf("address")
    private val JSON_SECRET_KEYS = SECRET_KEYS + setOf("id", "mldsa65verify", "echconfiglist", "pinnedpeercertsha256")

    /** [extract] for a stored Xray outbound JSON: walks it, collecting hosts / secrets / a few params. */
    private fun extractJson(
        json: String,
        hosts: MutableSet<String>,
        secrets: MutableSet<String>,
        params: MutableMap<String, String>,
    ): Extracted {
        fun walk(v: Any?, key: String) {
            when (v) {
                is JSONObject -> v.keys().forEach { k -> walk(v.opt(k), k.lowercase()) }
                is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i), key)
                is String -> if (v.isNotBlank()) when (key) {
                    in JSON_HOST_KEYS -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { hosts += it }
                    in JSON_SECRET_KEYS -> addSecret(secrets, v)
                    "flow", "alpn" -> params[key] = v
                    "fingerprint" -> params["fp"] = v
                }
            }
        }
        runCatching { walk(JSONObject(json.trim()), "") }
        return Extracted(hosts, secrets.filter { it.length >= 4 }.toSet(), params)
    }

    private fun legacySsDecode(blob: String): String? = runCatching {
        val b = blob.replace('-', '+').replace('_', '/').trimEnd('=')
        String(java.util.Base64.getDecoder().decode(b + "=".repeat((4 - b.length % 4) % 4)), Charsets.UTF_8)
    }.getOrNull()

    private fun decode(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }
}
