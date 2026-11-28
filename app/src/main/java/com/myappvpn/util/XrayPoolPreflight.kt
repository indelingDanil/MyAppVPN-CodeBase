package com.myappvpn.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * Balancer (Auto) pre-flight: one outbound Xray refuses — or panics on — kills the WHOLE config,
 * so before the real start the service runs `xray run -test` (no sockets, ~150 ms) and, if the
 * config fails, finds the members to quarantine (same-tag blackholes, [XrayOutboundGuard.quarantined])
 * so the rest of the pool still starts.
 *
 * Pure: the config rewrite, the error-line parsing and the culprit search ([findCulprits], driven
 * by a caller-supplied tester) have no Android / process dependencies.
 */
object XrayPoolPreflight {

    const val MEMBER_PREFIX = "proxy-"
    private val NAMED_TAG_RE = Regex("""outbound config with tag (proxy-\d+)""")

    /** Result of one `-test` run. [namedTag] = the proxy-N outbound Xray's error names, if any. */
    data class Verdict(val ok: Boolean, val namedTag: String? = null)

    enum class Outcome {
        /** The untouched config passed. */
        CLEAN,
        /** The config passes with [Result.culprits] quarantined. */
        FIXED,
        /** It still fails with EVERY member quarantined — the problem is not in the pool. */
        NOT_IN_POOL,
        /** Out of runs / time (or an inconsistent tester) — [Result.culprits] is partial. */
        INCONCLUSIVE,
    }

    data class Result(val outcome: Outcome, val culprits: List<String>, val runs: Int)

    /** The proxy-N tag an Xray config error names ("…outbound config with tag proxy-3 > …"). */
    fun namedTag(output: String?): String? = output?.let { NAMED_TAG_RE.find(it)?.groupValues?.get(1) }

    /**
     * Finds the members whose quarantine makes the config pass.
     *
     * [test] gets the set of members to quarantine and returns the `-test` verdict, or null when
     * it can't test any more (time budget used up). Assumes monotonicity: quarantining more
     * members never makes a passing config fail.
     *
     *  1. untouched config passes → [Outcome.CLEAN];
     *  2. while Xray NAMES a member (refused outbound), quarantine it and re-test (1 run each);
     *  3. otherwise (panic, unnamed error) check that quarantining all members helps at all
     *     ([Outcome.NOT_IN_POOL] if not), then bisect: with quarantined set C and the unresolved
     *     members R (invariant: C ∪ R quarantined passes), binary-search the shortest prefix of R
     *     that, left active, fails — its last element is a culprit; members before it are clean.
     *     ≈ log2(N) runs per culprit.
     *
     * At most [maxRuns] calls to [test].
     */
    fun findCulprits(members: List<String>, maxRuns: Int = 40, test: (Set<String>) -> Verdict?): Result {
        var runs = 0
        val culprits = LinkedHashSet<String>()
        fun run(q: Set<String>): Verdict? {
            if (runs >= maxRuns) return null
            runs++
            return test(q)
        }
        fun result(o: Outcome) = Result(o, culprits.toList(), runs)

        var v = run(emptySet()) ?: return result(Outcome.INCONCLUSIVE)
        if (v.ok) return result(Outcome.CLEAN)

        // Named outbounds: cheapest path, one run per culprit.
        while (!v.ok) {
            val named = v.namedTag?.takeIf { it in members && it !in culprits } ?: break
            culprits += named
            v = run(culprits) ?: return result(Outcome.INCONCLUSIVE)
        }
        if (v.ok) return result(Outcome.FIXED)

        val all = members.toSet()
        if (culprits.size < all.size) {
            val vAll = run(all) ?: return result(Outcome.INCONCLUSIVE)
            if (!vAll.ok) return result(Outcome.NOT_IN_POOL)
        } else {
            return result(Outcome.NOT_IN_POOL)   // everything quarantined and it still fails
        }

        var rest = members.filter { it !in culprits }
        // `v` = verdict for the current `culprits` (known failing here).
        while (true) {
            if (v.ok) return result(Outcome.FIXED)
            if (rest.isEmpty()) return result(Outcome.INCONCLUSIVE)   // contradicts the invariant
            val named = v.namedTag?.takeIf { it in rest }
            if (named != null) {
                culprits += named
                rest = rest - named
            } else {
                // g(k) = test(culprits ∪ rest[k..]) — only rest[0 until k] active.
                // g(0) passes (invariant), g(rest.size) = v fails.
                var lo = 0
                var hi = rest.size
                while (hi - lo > 1) {
                    val mid = (lo + hi) / 2
                    val g = run(culprits + rest.subList(mid, rest.size)) ?: return result(Outcome.INCONCLUSIVE)
                    if (g.ok) lo = mid else hi = mid
                }
                culprits += rest[hi - 1]
                rest = rest.subList(hi, rest.size).toList()
            }
            v = run(culprits) ?: return result(Outcome.INCONCLUSIVE)
        }
    }

    /** proxy-N outbound tags of a balancer config, in config order; empty if it isn't one. */
    fun members(configJson: String): List<String> = try {
        val root = JSONObject(configJson)
        val hasBalancer = (root.optJSONObject("routing")?.optJSONArray("balancers")?.length() ?: 0) > 0
        if (!hasBalancer) emptyList()
        else {
            val outs = root.optJSONArray("outbounds") ?: JSONArray()
            (0 until outs.length()).mapNotNull { outs.optJSONObject(it)?.optString("tag") }
                .filter { it.startsWith(MEMBER_PREFIX) && it.removePrefix(MEMBER_PREFIX).toIntOrNull() != null }
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** Members of [configJson] that already are quarantine blackholes. */
    fun quarantinedMembers(configJson: String): Set<String> = try {
        val outs = JSONObject(configJson).optJSONArray("outbounds") ?: JSONArray()
        (0 until outs.length()).mapNotNull { outs.optJSONObject(it) }
            .filter { it.optString("tag").startsWith(MEMBER_PREFIX) && it.optString("protocol") == "blackhole" }
            .mapTo(HashSet()) { it.optString("tag") }
    } catch (_: Exception) {
        emptySet()
    }

    /**
     * [configJson] with the outbounds tagged [tags] replaced by same-tag blackholes — proxy-N
     * indices (↔ server ids), balancer costs and the observatory selector stay valid. A balancer
     * `fallbackTag` pointing at a quarantined member (new or earlier) moves to the first healthy one.
     * Null on a parse error, or — when [requireHealthy] — if no healthy member would remain.
     */
    fun quarantine(configJson: String, tags: Collection<String>, requireHealthy: Boolean = true): String? = try {
        val root = JSONObject(configJson)
        val outs = root.getJSONArray("outbounds")
        val bad = tags.toSet()
        val blackholed = HashSet<String>()
        var firstHealthy: String? = null
        val rebuilt = JSONArray()
        for (i in 0 until outs.length()) {
            val o = outs.getJSONObject(i)
            val t = o.optString("tag")
            val member = t.startsWith(MEMBER_PREFIX)
            if (member && t in bad) {
                rebuilt.put(XrayOutboundGuard.quarantined(t))
                blackholed += t
            } else {
                if (member && o.optString("protocol") == "blackhole") blackholed += t
                else if (member && firstHealthy == null) firstHealthy = t
                rebuilt.put(o)
            }
        }
        if (requireHealthy && firstHealthy == null) null
        else {
            root.put("outbounds", rebuilt)
            val balancers = root.optJSONObject("routing")?.optJSONArray("balancers")
            for (i in 0 until (balancers?.length() ?: 0)) {
                val b = balancers!!.optJSONObject(i) ?: continue
                if (firstHealthy != null && b.optString("fallbackTag") in blackholed) b.put("fallbackTag", firstHealthy)
            }
            root.toString(2)
        }
    } catch (_: Exception) {
        null
    }

    /** Stable key of a config's outbound set (what `-test` judges besides geo/routing). */
    fun outboundsKey(configJson: String): String? = try {
        JSONObject(configJson).optJSONArray("outbounds")?.toString()?.let { sha256(it) }
    } catch (_: Exception) {
        null
    }

    private fun sha256(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * Picks the config-error line out of Xray's output: "failed to load config" / "failed to
     * build" lines, or a Go panic ("panic: …" + its first stack frame, e.g.
     * "panic: runtime error: invalid memory address … @ github.com/xtls/xray-core/infra/conf.(*REALITYConfig).Build(…)").
     * Feed lines in order; [error] is the summary, [panicked] tells a panic from a refusal.
     */
    class StartErrorScanner {
        @Volatile var error: String? = null
            private set
        @Volatile var panicked = false
            private set
        private var panicLine: String? = null
        private var awaitingFrame = false

        fun feed(line: String) {
            val trimmed = line.trim()
            if (trimmed.startsWith("panic:") && panicLine == null) {
                panicLine = trimmed
                panicked = true
                error = trimmed
                return
            }
            if (panicLine != null) {
                if (trimmed.startsWith("goroutine ") && trimmed.endsWith(":")) { awaitingFrame = true; return }
                if (awaitingFrame && trimmed.isNotEmpty()) {
                    awaitingFrame = false
                    error = "$panicLine @ $trimmed"
                }
                return
            }
            val lower = trimmed.lowercase()
            if (lower.contains("failed to load config") || lower.contains("failed to build")) error = trimmed
        }

        companion object {
            fun scan(output: String): StartErrorScanner = StartErrorScanner().apply { output.lineSequence().forEach(::feed) }
        }
    }
}
