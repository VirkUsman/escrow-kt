package escrowkt

import java.sql.Connection
import java.sql.SQLException
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LedgerSchemaTest {
    @BeforeTest fun clean() = TestDb.reset()

    private fun entry(c: Connection, vararg lines: Pair<String, Long>): Long {
        val id = c.createStatement().use { st ->
            st.executeQuery("INSERT INTO journal_entries (kind) VALUES ('test') RETURNING id").use { it.next(); it.getLong(1) }
        }
        c.prepareStatement("INSERT INTO ledger_lines (entry_id, account, amount) VALUES (?, ?, ?)").use { ps ->
            for ((account, amount) in lines) {
                ps.setLong(1, id); ps.setString(2, account); ps.setLong(3, amount); ps.executeUpdate()
            }
        }
        return id
    }

    private fun lineCount(): Int = TestDb.db.txBlocking { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM ledger_lines").use { it.next(); it.getInt(1) } }
    }

    @Test
    fun balancedEntryCommits() {
        TestDb.db.txBlocking { c -> entry(c, "a" to -500L, "b" to 300L, "c" to 200L) }
        assertEquals(3, lineCount())
    }

    @Test
    fun unbalancedEntryCannotCommit() {
        val e = assertFailsWith<SQLException> { TestDb.db.txBlocking { c -> entry(c, "a" to -500L, "b" to 400L) } }
        assertTrue(e.message!!.contains("unbalanced"), e.message)
        assertEquals(0, lineCount())
    }

    @Test
    fun entryWithoutLinesCannotCommit() {
        assertFailsWith<SQLException> {
            TestDb.db.txBlocking { c -> c.createStatement().use { it.executeUpdate("INSERT INTO journal_entries (kind) VALUES ('empty')") } }
        }
    }

    @Test
    fun ledgerIsAppendOnly() {
        TestDb.db.txBlocking { c -> entry(c, "a" to -5L, "b" to 5L) }
        assertFailsWith<SQLException> {
            TestDb.db.txBlocking { c -> c.createStatement().use { it.executeUpdate("UPDATE ledger_lines SET amount = 9") } }
        }
        assertFailsWith<SQLException> {
            TestDb.db.txBlocking { c -> c.createStatement().use { it.executeUpdate("DELETE FROM ledger_lines") } }
        }
        assertEquals(2, lineCount())
    }
}
