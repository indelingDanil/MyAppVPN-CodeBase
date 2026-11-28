package com.myappvpn.data.repository

import com.myappvpn.data.db.ServerHealthDao
import com.myappvpn.data.db.ServerHealthRow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerHealthLedgerTest {

    private val min = 60_000L

    @Test fun `cooldown schedule - 10 min doubling, 2 h cap`() {
        val c = ServerHealthLedger.Cooldown
        assertEquals(0L, c.durationMs(0))
        assertEquals(10 * min, c.durationMs(1))
        assertEquals(20 * min, c.durationMs(2))
        assertEquals(40 * min, c.durationMs(3))
        assertEquals(80 * min, c.durationMs(4))
        assertEquals(120 * min, c.durationMs(5))
        assertEquals(120 * min, c.durationMs(500))
    }

    /** In-memory DAO: exercises the real read-modify-write logic of ServerHealthDao. */
    private class FakeDao : ServerHealthDao() {
        val rows = LinkedHashMap<Pair<String, String>, ServerHealthRow>()
        override suspend fun get(netKey: String, serverId: String) = rows[netKey to serverId]
        override suspend fun forNetwork(netKey: String) = rows.values.filter { it.netKey == netKey }
        override suspend fun recentSuccesses(netKey: String, since: Long) =
            rows.values.filter { it.netKey == netKey && it.lastSuccessAt > since && it.lastSuccessAt >= it.lastFailAt }
                .sortedByDescending { it.lastSuccessAt }.map { it.serverId }
        override suspend fun upsert(row: ServerHealthRow) { rows[row.netKey to row.serverId] = row }
        override suspend fun pruneOlderThan(before: Long) {
            rows.values.removeAll { it.lastFailAt < before && it.lastSuccessAt < before }
        }
    }

    private val wifi = NetworkKey("wifi:abc")
    private val cell = NetworkKey("cell:25099")

    @Test fun `failures are per network, escalate, and success resets`() = runTest {
        val ledger = RoomServerHealthLedger(FakeDao())
        val t0 = 1_000_000_000L
        ledger.recordFailure(cell, "a", t0)
        assertTrue(ledger.isCoolingDown(cell, "a", t0 + 9 * min))
        assertFalse(ledger.isCoolingDown(cell, "a", t0 + 11 * min))
        assertFalse(ledger.isCoolingDown(wifi, "a", t0 + 1))            // other network unaffected

        ledger.recordFailure(cell, "a", t0 + 11 * min)                 // 2nd → 20 min
        assertTrue(ledger.isCoolingDown(cell, "a", t0 + 30 * min))
        assertFalse(ledger.isCoolingDown(cell, "a", t0 + 32 * min))

        ledger.recordSuccess(cell, "a", t0 + 32 * min)
        assertFalse(ledger.isCoolingDown(cell, "a", t0 + 33 * min))
        ledger.recordFailure(cell, "a", t0 + 40 * min)                 // streak restarted → 10 min
        assertTrue(ledger.isCoolingDown(cell, "a", t0 + 49 * min))
        assertFalse(ledger.isCoolingDown(cell, "a", t0 + 51 * min))
    }

    @Test fun `snapshot and recent successes`() = runTest {
        val ledger = RoomServerHealthLedger(FakeDao())
        val now = System.currentTimeMillis()
        ledger.recordSuccess(wifi, "old", now - 2 * min)
        ledger.recordSuccess(wifi, "new", now - 1 * min)
        ledger.recordSuccess(wifi, "broke", now - 3 * min)
        ledger.recordFailure(wifi, "broke", now - 1)
        assertEquals(listOf("new", "old"), ledger.recentSuccesses(wifi, 60 * min))
        val snap = ledger.snapshot(wifi, now)
        assertEquals(setOf("broke"), snap.coolingDown)
        assertEquals(setOf("broke"), snap.failedBefore)
        assertTrue(ledger.recentSuccesses(cell, 60 * min).isEmpty())
    }

    @Test fun `old rows are pruned`() = runTest {
        val dao = FakeDao()
        val ledger = RoomServerHealthLedger(dao)
        val now = 100L * 24 * 60 * min
        dao.upsert(ServerHealthRow(wifi.value, "ancient", 1, lastFailAt = now - 40L * 24 * 60 * min))
        ledger.recordFailure(cell, "x", now)
        assertEquals(setOf("x"), dao.rows.values.map { it.serverId }.toSet())
    }

    @Test fun `network keys never carry raw identifiers`() {
        assertEquals(NetworkKey("cell:25099"), NetworkKey.cell("25099"))
        assertNull(NetworkKey.cell(""))
        assertNull(NetworkKey.cell(null))
        val a = NetworkKey.lan("wifi", listOf("gw=192.168.1.1", "dns=192.168.1.1"))!!
        val b = NetworkKey.lan("wifi", listOf("dns=192.168.1.1", "gw=192.168.1.1"))!!
        assertEquals(a, b)
        assertFalse(a.value.contains("192"))
        assertTrue(a.value.matches(Regex("wifi:[0-9a-f]{12}")))
        assertNull(NetworkKey.lan("wifi", listOf(" ")))
    }
}
