package com.myappvpn.service

/**
 * Pure (Android-free, unit-tested) decisions of the tun2socks socket-owner check (issue #8).
 *
 * Background: some Android 10 devices answer [android.net.ConnectivityManager.getConnectionOwnerUid]
 * with INVALID_UID for perfectly legitimate app sockets (e.g. IPv4-mapped IPv6 sockets). Every
 * TCP flow is then dropped while bypassed DNS still works: "connected, counters move, no internet".
 */
object OwnerCheckPolicy {
    /** android.os.Process.INVALID_UID (kept here so this file has no Android dependency). */
    const val INVALID_UID = -1

    /** Build.VERSION_CODES.R (Android 11). */
    const val MIN_SDK_FOR_OWNER_CHECK = 30

    /**
     * Whether to run the owner check at all on a device with [sdkInt]. Off on Android 10 (API 29)
     * — getConnectionOwnerUid is unreliable there — and below (no lookup API); on for API 30+.
     */
    fun isOwnerCheckEnabled(sdkInt: Int): Boolean = sdkInt >= MIN_SDK_FOR_OWNER_CHECK

    // Self-healing rule (see InvalidUidFallback).
    const val DEGRADE_MIN_INVALID = 20
    const val DEGRADE_MIN_RATIO_PERCENT = 80
    const val DEGRADE_WINDOW = 200

    /**
     * Whether this session may conclude from its own traffic that the lookup is broken (M3 of
     * the 2.4 review). INVALID_UID is also the correct answer for an app OUTSIDE the VPN that
     * binds to tun0 — the very traffic the check blocks. So the "mostly INVALID_UID" rule only
     * proves a broken lookup when no installed app other than our own is outside the VPN: no
     * EXCLUDE list, no INCLUDE list (everything else is outside then) and no RU-apps bypass.
     *
     * A sound active self-test does not exist: our own process is excluded from the VPN (so the
     * lookup must answer INVALID_UID for it — a negative, not a positive control), and we have no
     * process under a routed UID (isolated processes have no network access).
     *
     * If a clean session on this very build (fingerprint) already proved the lookup broken, the
     * owner check cannot tell anything apart in any configuration: such sessions start degraded
     * (InvalidUidFallback knownBroken), as before, so the VPN keeps working on those devices.
     */
    fun mayDegradeFromTraffic(
        appsOutsideVpn: Boolean,
        ruBypass: Boolean,
    ): Boolean = !appsOutsideVpn && !ruBypass
}

/**
 * Per-session verdict for a successful owner lookup, with self-healing when the lookup is broken.
 *
 * Rule: among the first [OwnerCheckPolicy.DEGRADE_WINDOW] successful lookups of a session, as soon as
 * at least [OwnerCheckPolicy.DEGRADE_MIN_INVALID] returned INVALID_UID AND they are at least
 * [OwnerCheckPolicy.DEGRADE_MIN_RATIO_PERCENT]% of the lookups so far, the session is "degraded":
 * from then on INVALID_UID is answered allow. Once the window has passed without degrading, the
 * decision is final for the session (a leaking app later on can't switch the check off).
 * Lookup errors and malformed requests are not lookups and don't count. A valid UID that is
 * outside the include list counts as a normal (non-INVALID) lookup — the lookup works — and is
 * still denied, also after degrading.
 *
 * Thread-safe (tun2socks keeps up to 16 query connections).
 */
class InvalidUidFallback(
    private val allowedAppIds: Set<Int>? = null,
    private val degradeFromTraffic: Boolean = true,
    knownBroken: Boolean = false,
) {

    sealed class Verdict {
        /** Allow; [uid] is the owner (or INVALID_UID when allowed because the session is degraded). */
        data class Allow(val uid: Int) : Verdict()
        data class Deny(val reason: String) : Verdict()
    }

    private var lookups = 0
    private var invalid = 0
    @Volatile var degraded = knownBroken
        private set

    /** Number of INVALID_UID results allowed because of [degraded]. */
    @Volatile var invalidAllowed = 0L
        private set

    /**
     * Verdict for one lookup result [uid]. [onDegrade] is invoked exactly once, at the moment the
     * session switches to degraded (for logging).
     */
    fun decide(uid: Int, onDegrade: (lookups: Int, invalid: Int) -> Unit = { _, _ -> }): Verdict {
        var justDegraded = false
        var snapLookups = 0
        var snapInvalid = 0
        val isDegraded: Boolean
        synchronized(this) {
            if (degradeFromTraffic && !degraded && lookups < OwnerCheckPolicy.DEGRADE_WINDOW) {
                lookups++
                if (uid == OwnerCheckPolicy.INVALID_UID) invalid++
                if (shouldDegrade(lookups, invalid)) {
                    degraded = true
                    justDegraded = true
                    snapLookups = lookups
                    snapInvalid = invalid
                }
            }
            isDegraded = degraded
            if (uid == OwnerCheckPolicy.INVALID_UID && isDegraded) invalidAllowed++
        }
        if (justDegraded) onDegrade(snapLookups, snapInvalid)

        if (uid == OwnerCheckPolicy.INVALID_UID) {
            return if (isDegraded) Verdict.Allow(uid) else Verdict.Deny("owner outside VPN")
        }
        val allowed = allowedAppIds
        if (allowed != null && OwnerUidServer.appId(uid) !in allowed) {
            return Verdict.Deny("uid=$uid not in the include list")
        }
        return Verdict.Allow(uid)
    }

    companion object {
        /** The degrade rule on running counts (lookups ≤ window is enforced by the caller). */
        fun shouldDegrade(lookups: Int, invalid: Int): Boolean =
            invalid >= OwnerCheckPolicy.DEGRADE_MIN_INVALID &&
                invalid * 100 >= OwnerCheckPolicy.DEGRADE_MIN_RATIO_PERCENT * lookups
    }
}
