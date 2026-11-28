package com.myappvpn.util

import java.util.Base64

/**
 * Shadowsocks method / password validation per Xray v26.11.9 (one bad value = the WHOLE config
 * refused, in Auto mode that kills the balancer):
 *
 *  - infra/conf/shadowsocks.go `cipherFromString`: the AEAD ciphers below (+ their `aead_*` /
 *    `*-ietf-*` aliases), case-insensitive. Anything else (stream ciphers, "none", "plain",
 *    rc4-md5, aes-*-cfb, …) → "unknown cipher method" → refused.
 *  - proxy/shadowsocks_2022 (`GetCipherMethod`, `ParsePSKList`, `NewClient`): 2022-blake3-aes-128-gcm
 *    (16-byte key), 2022-blake3-aes-256-gcm / 2022-blake3-chacha20-poly1305 (32-byte key). The
 *    password is a ':'-separated PSK list (multi-user "iPSK:uPSK"); EACH part must be standard
 *    base64 decoding to exactly the key length (or, as Xray's fallback, a raw string of that many
 *    bytes). chacha20 does not support multiple keys.
 */
object ShadowsocksMethods {

    private val AEAD = setOf(
        "aes-128-gcm", "aead_aes_128_gcm",
        "aes-256-gcm", "aead_aes_256_gcm",
        "chacha20-poly1305", "aead_chacha20_poly1305", "chacha20-ietf-poly1305",
        "xchacha20-poly1305", "aead_xchacha20_poly1305", "xchacha20-ietf-poly1305",
    )

    private val SS2022_KEY_LEN = mapOf(
        "2022-blake3-aes-128-gcm" to 16,
        "2022-blake3-aes-256-gcm" to 32,
        "2022-blake3-chacha20-poly1305" to 32,
    )

    fun is2022(method: String): Boolean = method.lowercase() in SS2022_KEY_LEN

    /** Lowercased [method] if Xray 26.11.9 supports it, else null. */
    fun method(method: String): String? =
        method.trim().lowercase().takeIf { it in AEAD || it in SS2022_KEY_LEN }

    /**
     * The password to put into Xray JSON for [method] (already validated by [method]), or null if
     * Xray would refuse it. Legacy AEAD: any non-empty string. 2022: every PSK normalised to padded
     * standard base64 (URL-safe / unpadded spellings are accepted and re-encoded — same key bytes).
     */
    fun password(method: String, password: String): String? {
        if (password.isEmpty()) return null
        val keyLen = SS2022_KEY_LEN[method.lowercase()] ?: return password
        val parts = password.split(':')
        if (method.contains("chacha20") && parts.size > 1) return null
        val norm = parts.map { normalizeKey(it.trim(), keyLen) ?: return null }
        return norm.joinToString(":")
    }

    private fun normalizeKey(key: String, keyLen: Int): String? {
        if (key.isEmpty()) return null
        // Xray: base64.StdEncoding (strict, padded — Java's decoder would also take it unpadded) first …
        if (key.length % 4 == 0) runCatching { Base64.getDecoder().decode(key) }.getOrNull()?.let { raw ->
            return if (raw.size == keyLen) key else null
        }
        // … lenient spellings of the same base64 (URL-safe alphabet / missing padding) …
        val std = key.replace('-', '+').replace('_', '/').trimEnd('=')
        val padded = std + "=".repeat((4 - std.length % 4) % 4)
        runCatching { Base64.getDecoder().decode(padded) }.getOrNull()?.let { raw ->
            if (raw.size == keyLen) return padded
        }
        // … then Xray's raw-bytes fallback.
        return if (key.toByteArray(Charsets.UTF_8).size == keyLen) key else null
    }
}
