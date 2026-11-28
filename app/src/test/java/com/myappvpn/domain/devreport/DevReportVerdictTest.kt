package com.myappvpn.domain.devreport

import com.myappvpn.domain.devreport.DevReportVerdict.Finding
import com.myappvpn.domain.devreport.DevReportVerdict.Input
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevReportVerdictTest {

    private val healthy = Input(
        vpnConnected = true,
        tcpByIpOk = 3, tcpByIpTotal = 3,
        tcpByDomainOk = 2, tcpByDomainTotal = 2,
        httpsTraceOk = true,
        tunnelDnsOk = 2, tunnelDnsTotal = 2,
        ownerQueries = 200, ownerDenied = 0,
        directDnsOk = 2, directDnsTotal = 2, directTcpOk = 2, directTcpTotal = 2,
    )

    @Test fun allOk() = assertEquals(listOf(Finding.ALL_OK), DevReportVerdict.verdicts(healthy))

    @Test fun oneResolverIpFilteredIsStillOk() =
        assertEquals(listOf(Finding.ALL_OK), DevReportVerdict.verdicts(healthy.copy(tcpByIpOk = 2)))

    @Test fun tunnelDnsDead() {
        val v = DevReportVerdict.verdicts(healthy.copy(tunnelDnsOk = 0))
        assertEquals(listOf(Finding.TUNNEL_DNS_DEAD), v)
    }

    @Test fun ownerCheckDrops() {
        val v = DevReportVerdict.verdicts(healthy.copy(ownerQueries = 100, ownerDenied = 80))
        assertEquals(listOf(Finding.OWNER_CHECK_DROPS), v)
    }

    @Test fun ownerCheckThresholds() {
        assertFalse(DevReportVerdict.ownerCheckDropsTraffic(100, 4, null))
        assertFalse(DevReportVerdict.ownerCheckDropsTraffic(100, 20, false))
        assertTrue(DevReportVerdict.ownerCheckDropsTraffic(10, 5, null))
        // Degraded = switched to "allow": drops nothing any more, whatever the early counters say.
        assertFalse(DevReportVerdict.ownerCheckDropsTraffic(1000, 0, true))
        assertFalse(DevReportVerdict.ownerCheckDropsTraffic(100, 80, true))
        assertFalse(DevReportVerdict.ownerCheckDropsTraffic(null, null, null))
    }

    @Test fun ownerDegradedParsedExactly() {
        // T3 always appends the flag; a substring match on "degraded" flagged every report.
        assertEquals(false, DevReportVerdict.parseOwnerDegraded("on, queries=120 denied=3 errors=0 ownerCheckDegraded=false, last denied: x"))
        assertEquals(true, DevReportVerdict.parseOwnerDegraded("on, queries=9 denied=6 errors=0 ownerCheckDegraded=true invalidUidAllowed=4"))
        assertEquals(null, DevReportVerdict.parseOwnerDegraded("off (api 29 < 30)"))
        assertEquals(null, DevReportVerdict.parseOwnerDegraded(null))
    }

    @Test fun ownerDegradedIsANoteNotAProblem() {
        assertEquals(listOf(Finding.ALL_OK), DevReportVerdict.verdicts(healthy.copy(ownerDegraded = false)))
        assertEquals(
            listOf(Finding.ALL_OK, Finding.OWNER_CHECK_DEGRADED),
            DevReportVerdict.verdicts(healthy.copy(ownerQueries = 10, ownerDenied = 8, ownerDegraded = true)),
        )
    }

    @Test fun appPathNoInternetIsReportedAsNote() {
        assertEquals(listOf(Finding.ALL_OK, Finding.APP_PATH_NO_INTERNET), DevReportVerdict.verdicts(healthy.copy(appPathNoInternet = true)))
        assertEquals(
            listOf(Finding.TUNNEL_DNS_DEAD, Finding.APP_PATH_NO_INTERNET),
            DevReportVerdict.verdicts(healthy.copy(tunnelDnsOk = 0, appPathNoInternet = true)),
        )
    }

    @Test fun cachedOnlyDnsIsPartial() =
        assertEquals(listOf(Finding.PARTIAL), DevReportVerdict.verdicts(healthy.copy(tunnelDnsOk = 2, tunnelDnsTotal = 3)))

    @Test fun dnsDeadAndOwnerBothReported() {
        val v = DevReportVerdict.verdicts(healthy.copy(tunnelDnsOk = 0, ownerQueries = 50, ownerDenied = 40))
        assertEquals(listOf(Finding.TUNNEL_DNS_DEAD, Finding.OWNER_CHECK_DROPS), v)
    }

    @Test fun privateDnsStrict() {
        val v = DevReportVerdict.verdicts(healthy.copy(privateDnsStrict = true))
        assertEquals(listOf(Finding.PRIVATE_DNS_STRICT), v)
    }

    @Test fun tunnelDeadWinsOverDns() {
        val v = DevReportVerdict.verdicts(
            healthy.copy(tcpByIpOk = 0, tcpByDomainOk = 0, httpsTraceOk = false, tunnelDnsOk = 0)
        )
        assertEquals(listOf(Finding.TUNNEL_DEAD), v)
    }

    @Test fun exitDnsBroken() {
        val v = DevReportVerdict.verdicts(healthy.copy(tcpByDomainOk = 0))
        assertEquals(listOf(Finding.EXIT_DNS_BROKEN), v)
    }

    @Test fun partial() {
        val v = DevReportVerdict.verdicts(healthy.copy(tunnelDnsOk = 1))
        assertEquals(listOf(Finding.PARTIAL), v)
    }

    @Test fun splitIncludeIsSecondary() {
        val v = DevReportVerdict.verdicts(healthy.copy(splitIncludeApps = 3))
        assertEquals(listOf(Finding.ALL_OK, Finding.SPLIT_INCLUDE), v)
    }

    @Test fun vpnOff() {
        assertEquals(
            listOf(Finding.VPN_OFF),
            DevReportVerdict.verdicts(Input(vpnConnected = false, directDnsOk = 2, directDnsTotal = 2))
        )
        assertEquals(
            listOf(Finding.VPN_OFF_NO_INTERNET),
            DevReportVerdict.verdicts(Input(vpnConnected = false, directDnsTotal = 2, directTcpTotal = 2))
        )
        assertEquals(
            listOf(Finding.VPN_OFF, Finding.PRIVATE_DNS_STRICT),
            DevReportVerdict.verdicts(Input(vpnConnected = false, privateDnsStrict = true))
        )
    }

    @Test fun everyFindingHasTextInBothLanguages() {
        Finding.values().forEach {
            assertTrue(DevReportVerdict.text(it, ru = true).isNotBlank())
            assertTrue(DevReportVerdict.text(it, ru = false).isNotBlank())
        }
        assertTrue(DevReportVerdict.text(Finding.TUNNEL_DNS_DEAD, true).startsWith("DNS через туннель не отвечает"))
        assertTrue(DevReportVerdict.text(Finding.OWNER_CHECK_DROPS, true).startsWith("TCP-соединения режутся проверкой владельца"))
        assertTrue(DevReportVerdict.text(Finding.PRIVATE_DNS_STRICT, true).startsWith("Private DNS в строгом режиме обходит VPN"))
        assertTrue(DevReportVerdict.text(Finding.ALL_OK, true).startsWith("Всё работает"))
    }
}
