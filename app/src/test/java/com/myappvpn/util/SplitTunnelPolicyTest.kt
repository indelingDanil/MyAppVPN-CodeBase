package com.myappvpn.util

import com.myappvpn.data.datastore.AppPreferences.Companion.SPLIT_MODE_EXCLUDE
import com.myappvpn.data.datastore.AppPreferences.Companion.SPLIT_MODE_INCLUDE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitTunnelPolicyTest {

    private val ru = setOf("ru.sberbankmobile", "ru.rostel")
    private val user = setOf("org.telegram.messenger", "com.example.game")

    @Test
    fun toggleOff_returnsUserSettingsUnchanged() {
        for (enabled in listOf(true, false)) for (mode in listOf(SPLIT_MODE_EXCLUDE, SPLIT_MODE_INCLUDE)) {
            val r = SplitTunnelPolicy.resolve(enabled, mode, user, ruBypassEnabled = false, installedRuApps = ru)
            assertEquals(SplitTunnelPolicy.Effective(enabled, mode, user), r)
        }
    }

    @Test
    fun toggleOnThenOff_restoresExactlyUserSettings() {
        val on = SplitTunnelPolicy.resolve(true, SPLIT_MODE_EXCLUDE, user, true, ru)
        assertEquals(user + ru, on.apps)
        val off = SplitTunnelPolicy.resolve(true, SPLIT_MODE_EXCLUDE, user, false, ru)
        assertEquals(user, off.apps)
    }

    @Test
    fun excludeMode_unionOfUserAndRussianApps() {
        val r = SplitTunnelPolicy.resolve(true, SPLIT_MODE_EXCLUDE, user, true, ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_EXCLUDE, user + ru), r)
    }

    @Test
    fun splitOff_bypassesOnlyRussianApps_ignoringStoredUserList() {
        val r = SplitTunnelPolicy.resolve(false, SPLIT_MODE_EXCLUDE, user, true, ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_EXCLUDE, ru), r)
        // Stored mode INCLUDE with split off is still a full VPN → just bypass RU apps.
        val r2 = SplitTunnelPolicy.resolve(false, SPLIT_MODE_INCLUDE, user, true, ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_EXCLUDE, ru), r2)
    }

    @Test
    fun includeMode_russianAppsRemovedFromIncludeSet() {
        val r = SplitTunnelPolicy.resolve(true, SPLIT_MODE_INCLUDE, user + "ru.rostel", true, ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_INCLUDE, user, fallbackExcluded = ru), r)
    }

    @Test
    fun includeMode_withoutRussianApps_unchanged() {
        val r = SplitTunnelPolicy.resolve(true, SPLIT_MODE_INCLUDE, user, true, ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_INCLUDE, user, fallbackExcluded = ru), r)
    }

    @Test
    fun includeMode_onlyRussianSelected_keepsUsersIncludeList() {
        // m5: must NOT silently become "everything via VPN except Russian apps".
        val r = SplitTunnelPolicy.resolve(true, SPLIT_MODE_INCLUDE, setOf("ru.rostel"), true, ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_INCLUDE, setOf("ru.rostel")), r)
    }

    @Test
    fun includeMode_emptyList_isFullVpnMinusRussian() {
        val empty = SplitTunnelPolicy.resolve(true, SPLIT_MODE_INCLUDE, emptySet(), true, ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_EXCLUDE, ru), empty)
    }

    @Test
    fun includeMode_fallbackKeepsRussianAppsOutOfTheTunnel() {
        // If the remaining include apps turn out uninstalled, the builder falls back to a full
        // VPN — the bypassed Russian apps must still be excluded there.
        val r = SplitTunnelPolicy.resolve(true, SPLIT_MODE_INCLUDE, setOf("com.gone.app", "ru.rostel"), true, ru)
        assertEquals(setOf("com.gone.app"), r.apps)
        assertEquals(ru, r.fallbackExcluded)
    }

    // ── Per-app choice (owner decision: browsers at the user's discretion) ──

    private val yandexBrowser = "com.yandex.browser"
    private val ruWithBrowsers = ru + setOf(yandexBrowser, "com.yandex.browser.lite", "ru.yandex.searchplugin")

    @Test
    fun browsersStayInVpnByDefault() {
        val r = SplitTunnelPolicy.resolve(false, SPLIT_MODE_EXCLUDE, emptySet(), true, ruWithBrowsers)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_EXCLUDE, ru), r)
    }

    @Test
    fun tickedBrowserBypasses_untickedAppStaysInVpn() {
        val r = SplitTunnelPolicy.resolve(
            true, SPLIT_MODE_EXCLUDE, user, true, ruWithBrowsers,
            ruUserExcluded = setOf("ru.rostel"), ruUserIncluded = setOf(yandexBrowser),
        )
        assertEquals(user + setOf("ru.sberbankmobile", yandexBrowser), r.apps)
    }

    @Test
    fun everythingUnticked_userSettingsUnchanged() {
        val r = SplitTunnelPolicy.resolve(true, SPLIT_MODE_INCLUDE, user + "ru.rostel", true, ru, ruUserExcluded = ru)
        assertEquals(SplitTunnelPolicy.Effective(true, SPLIT_MODE_INCLUDE, user + "ru.rostel"), r)
    }

    @Test
    fun includeMode_untickedRussianAppStaysInIncludeList() {
        val r = SplitTunnelPolicy.resolve(
            true, SPLIT_MODE_INCLUDE, user + "ru.rostel" + "ru.sberbankmobile", true, ru,
            ruUserExcluded = setOf("ru.rostel"),
        )
        assertEquals(user + "ru.rostel", r.apps)
        assertEquals(setOf("ru.sberbankmobile"), r.fallbackExcluded)
    }

    @Test
    fun browserDetection() {
        assertTrue(RussianApps.isBrowser("com.yandex.browser"))
        assertTrue(RussianApps.isBrowser("com.yandex.browser.lite"))
        assertTrue(RussianApps.isBrowser("com.yandex.browser.beta"))
        assertTrue(RussianApps.isBrowser("com.yandex.browser.alpha"))
        assertTrue(RussianApps.isBrowser("ru.yandex.searchplugin"))
        assertFalse(RussianApps.isBrowser("com.yandex.browserx"))
        assertFalse(RussianApps.isBrowser("ru.yandex.taxi"))
        assertTrue(RussianApps.isBypassed("ru.yandex.taxi", emptySet(), emptySet()))
        assertFalse(RussianApps.isBypassed("com.yandex.browser", emptySet(), emptySet()))
        assertTrue(RussianApps.isBypassed("com.yandex.browser", emptySet(), setOf("com.yandex.browser")))
        assertFalse("unticked wins", RussianApps.isBypassed("ru.yandex.taxi", setOf("ru.yandex.taxi"), setOf("ru.yandex.taxi")))
        RussianApps.BROWSERS.forEach { assertTrue(it, RussianApps.matches(it)) }
    }

    @Test
    fun noRussianAppsInstalled_userSettingsUnchanged() {
        val r = SplitTunnelPolicy.resolve(false, SPLIT_MODE_EXCLUDE, user, true, emptySet())
        assertEquals(SplitTunnelPolicy.Effective(false, SPLIT_MODE_EXCLUDE, user), r)
    }

    @Test
    fun russianApps_matching() {
        assertTrue(RussianApps.matches("ru.sberbankmobile"))
        assertTrue(RussianApps.matches("com.idamob.tinkoff.android"))
        assertTrue(RussianApps.matches("ru.yandex.some.newapp"))     // prefix
        assertTrue(RussianApps.matches("com.yandex.browser"))
        assertFalse(RussianApps.matches("com.android.chrome"))
        assertFalse(RussianApps.matches("org.mozilla.firefox"))
        assertFalse(RussianApps.matches("org.telegram.messenger"))
        assertFalse(RussianApps.matches("ru.yandexx.fake"))           // prefix needs the dot
        assertFalse(RussianApps.matches("com.myappvpn"))
    }

    @Test
    fun russianApps_filterSkipsOwnPackageAndForeignApps() {
        val installed = listOf("com.android.chrome", "ru.rostel", "com.wildberries.ru", "com.myappvpn")
        assertEquals(setOf("ru.rostel", "com.wildberries.ru"), RussianApps.filterRussian(installed, "com.myappvpn"))
    }

    @Test
    fun russianApps_listIsSane() {
        assertTrue(RussianApps.PACKAGES.size > 80)
        RussianApps.PACKAGES.forEach { assertTrue(it, Regex("""^[A-Za-z]\w*(\.[A-Za-z_]\w*)+$""").matches(it)) }
    }
}
