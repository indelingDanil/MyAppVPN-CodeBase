package com.myappvpn.data.geo

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/** SHA-256 helpers for the geo databases (streaming — files are tens of MB). */
object GeoChecksum {

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /**
     * Parses a published checksum file: `sha256sum` output ("<hex>  <name>" / "<hex> *<name>")
     * or a bare hex digest. When a file name is present it must be [expectedName] — a mirror that
     * serves another file's checksum is treated as broken. Returns lowercase hex or null.
     */
    fun parse(text: String, expectedName: String): String? {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val parts = line.split(Regex("\\s+"), limit = 2)
        val hex = parts[0]
        if (!HEX64.matches(hex)) return null
        if (parts.size == 2) {
            val name = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (name.isNotEmpty() && name != expectedName) return null
        }
        return hex.lowercase(Locale.ROOT)
    }

    fun sha256(file: File): String = file.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return toHex(md.digest())
    }

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** True if [file] exists, is within bounds and hashes to [expectedHex] (case-insensitive). */
    fun verify(
        file: File,
        expectedHex: String,
        minBytes: Long = GeoDataSource.MIN_FILE_BYTES,
        maxBytes: Long = GeoDataSource.MAX_FILE_BYTES,
    ): Boolean {
        if (!file.isFile) return false
        val len = file.length()
        if (len < minBytes || len > maxBytes) return false
        return sha256(file).equals(expectedHex, ignoreCase = true)
    }
}
