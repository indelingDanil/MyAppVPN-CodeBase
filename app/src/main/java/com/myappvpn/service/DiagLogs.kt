package com.myappvpn.service

/**
 * Fixed-size in-memory ring of the last [capacity] output lines of a child process.
 * Never written to disk or logcat — read only by the developer report, which strips secrets
 * (see com.myappvpn.domain.devreport.ReportSanitizer) before showing anything.
 */
class LogRing(private val capacity: Int) {
    private val buf = ArrayDeque<String>(capacity)

    @Synchronized
    fun add(line: String) {
        if (buf.size >= capacity) buf.removeFirst()
        buf.addLast(if (line.length > MAX_LINE) line.take(MAX_LINE) + "…" else line)
    }

    @Synchronized
    fun snapshot(): List<String> = buf.toList()

    @Synchronized
    fun clear() = buf.clear()

    companion object {
        const val MAX_LINE = 400
    }
}

/** Output tails of the tunnel's processes (process-wide; the service owns one Xray + one tun2socks). */
object DiagLogs {
    const val LINES = 100
    val xray = LogRing(LINES)
    val tun2socks = LogRing(LINES)
}

/** Socket-owner check counters of the live TUN (see [OwnerUidServer]). */
data class OwnerCheckSnapshot(
    val queries: Long,
    val denied: Long,
    val errors: Long,
    val lastDenied: String?,
    /** The check switched itself to "allow" (OwnerUidServer.ownerCheckDegraded). */
    val degraded: Boolean = false,
)
