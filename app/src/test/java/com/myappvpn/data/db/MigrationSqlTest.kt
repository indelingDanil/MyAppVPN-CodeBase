package com.myappvpn.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import com.myappvpn.data.model.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * No Robolectric / instrumented Room MigrationTestHelper in this project, so: record what the
 * migration executes and check it is additive and matches the entities.
 */
class MigrationSqlTest {

    private fun recordedSql(run: (SupportSQLiteDatabase) -> Unit): List<String> {
        val sql = ArrayList<String>()
        val db = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader, arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, m, args ->
            if (m.name == "execSQL") sql += args!![0] as String else error("unexpected ${m.name}")
            null
        } as SupportSQLiteDatabase
        run(db)
        return sql
    }

    @Test fun `6 to 7 is additive and registered`() {
        val sql = recordedSql { AppDatabase.MIGRATION_6_7.migrate(it) }
        assertEquals(AppDatabase.MIGRATION_6_7_SQL, sql)
        sql.forEach { s ->
            val u = s.uppercase()
            assertTrue(s, u.startsWith("ALTER TABLE SERVERS ADD COLUMN") || u.startsWith("CREATE TABLE IF NOT EXISTS"))
            assertTrue(s, "DROP" !in u && "DELETE" !in u)
        }
        val chain = AppDatabase.ALL_MIGRATIONS.map { it.startVersion to it.endVersion }
        assertEquals(listOf(4 to 5, 5 to 6, 6 to 7), chain)
    }

    @Test fun `subRank column default matches entity default`() {
        assertTrue(AppDatabase.MIGRATION_6_7_SQL[0].endsWith("subRank INTEGER NOT NULL DEFAULT ${ServerProfile.UNRANKED}"))
        assertEquals(ServerProfile.UNRANKED, ServerProfile("i", "n", "", "c", "a", 1, "u").subRank)
    }

    @Test fun `server_health DDL matches the entity columns, NOT NULL and composite key`() {
        val ddl = AppDatabase.MIGRATION_6_7_SQL[1]
        val entityCols = ServerHealthRow::class.java.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) }.map { it.name }
        val cols = Regex("`(\\w+)` (TEXT|INTEGER) NOT NULL").findAll(ddl).map { it.groupValues[1] }.toList()
        assertEquals(entityCols, cols)
        assertTrue(ddl.endsWith("PRIMARY KEY(`netKey`, `serverId`))"))
    }
}
