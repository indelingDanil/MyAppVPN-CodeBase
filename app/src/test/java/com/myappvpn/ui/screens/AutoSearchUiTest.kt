package com.myappvpn.ui.screens

import com.myappvpn.service.AppPathHealth
import com.myappvpn.service.VpnState
import com.myappvpn.ui.screens.AutoSearchUi.Banner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class AutoSearchUiTest {

    private val utc = ZoneId.of("UTC")
    private val at1405 = ZonedDateTime.of(2026, 11, 28, 14, 5, 0, 0, utc).toInstant().toEpochMilli()

    @Test
    fun retryClock_24h() {
        assertEquals("14:05", AutoSearchUi.retryClock(at1405, at1405 - 60_000, utc, is24h = true, locale = Locale.US))
    }

    @Test
    fun retryClock_12h() {
        assertEquals("2:05 PM", AutoSearchUi.retryClock(at1405, at1405 - 60_000, utc, is24h = false, locale = Locale.US))
    }

    @Test
    fun retryClock_zone() {
        val msk = ZoneId.of("Europe/Moscow") // UTC+3
        assertEquals("17:05", AutoSearchUi.retryClock(at1405, 0, msk, is24h = true, locale = Locale.US))
    }

    @Test
    fun retryClock_dueOrPast_isNull() {
        assertNull(AutoSearchUi.retryClock(at1405, at1405, utc))
        assertNull(AutoSearchUi.retryClock(at1405, at1405 + 1, utc))
    }

    @Test
    fun progress_clamped() {
        assertEquals(3 to 50, AutoSearchUi.progress(AppPathHealth.SEARCHING(3, 50)))
        assertEquals(50 to 50, AutoSearchUi.progress(AppPathHealth.SEARCHING(70, 50)))
        assertEquals(0 to 10, AutoSearchUi.progress(AppPathHealth.SEARCHING(-1, 10)))
        assertEquals(0 to 0, AutoSearchUi.progress(AppPathHealth.SEARCHING(5, -2)))
    }

    @Test
    fun banner_states() {
        val s = AppPathHealth.SEARCHING(1, 10)
        val e = AppPathHealth.EXHAUSTED(at1405)
        assertEquals(Banner.SEARCHING, AutoSearchUi.banner(VpnState.CONNECTING, s, switching = false))
        assertEquals(Banner.SEARCHING, AutoSearchUi.banner(VpnState.CONNECTED, s, switching = false))
        assertEquals(Banner.EXHAUSTED, AutoSearchUi.banner(VpnState.CONNECTED, e, switching = false))
        assertEquals(Banner.EXHAUSTED, AutoSearchUi.banner(VpnState.BLOCKED, e, switching = false))
        assertEquals(Banner.NO_INTERNET, AutoSearchUi.banner(VpnState.CONNECTED, AppPathHealth.NO_INTERNET, false))
        // NO_INTERNET only means something once the tunnel is up
        assertEquals(Banner.NONE, AutoSearchUi.banner(VpnState.CONNECTING, AppPathHealth.NO_INTERNET, false))
        assertEquals(Banner.NONE, AutoSearchUi.banner(VpnState.CONNECTED, AppPathHealth.OK, false))
        assertEquals(Banner.NONE, AutoSearchUi.banner(VpnState.CONNECTED, s, switching = true))
        assertEquals(Banner.NONE, AutoSearchUi.banner(VpnState.DISCONNECTED, e, switching = false))
        assertEquals(Banner.NONE, AutoSearchUi.banner(VpnState.ERROR, s, switching = false))
    }
}
