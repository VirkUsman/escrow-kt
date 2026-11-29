package escrowkt

import kotlinx.serialization.Serializable
import java.sql.Connection

@Serializable
data class ReconciliationReport(
    val ok: Boolean,
    val ledgerTotal: Long,
    val entries: Long,
    val problems: List<String>,
)

/**
 * Derives balances from the ledger and compares them with what the milestone and payout tables
 * say. Nothing here is trusted from a stored balance: there is none, balances are sums of lines.
 *
 *  1. every journal entry sums to zero, and so does the whole ledger
 *  2. per milestone, the holding lines posted for it equal amount - released - refunded
 *     for a funded milestone, and zero for a pending one
 *  3. per party, the payable account equals their PENDING payout items
 *  4. no PAID payout points at an entry that does not pay it out
 */
object Reconciliation {
    fun run(c: Connection): ReconciliationReport {
        val problems = mutableListOf<String>()
        val total = Ledger.total(c)
        if (total != 0L) problems += "ledger sums to $total, not 0"

        query(c, "SELECT entry_id, sum(amount) FROM ledger_lines GROUP BY entry_id HAVING sum(amount) <> 0") { rs ->
            problems += "entry ${rs.getLong(1)} is off by ${rs.getLong(2)}"
        }
        query(
            c,
            """
            SELECT m.id, m.state, m.amount - m.released_amount - m.refunded_amount AS expected,
                   coalesce((SELECT sum(l.amount) FROM ledger_lines l JOIN journal_entries e ON e.id = l.entry_id
                             WHERE e.milestone_id = m.id AND l.account = 'escrow:' || m.escrow_id || ':holding'), 0) AS actual
              FROM milestones m
            """.trimIndent(),
        ) { rs ->
            val expected = if (rs.getString(2) == "PENDING") 0L else rs.getLong(3)
            if (rs.getLong(4) != expected) problems += "milestone ${rs.getString(1)} holds ${rs.getLong(4)}, expected $expected"
        }
        query(
            c,
            """
            SELECT p.id,
                   coalesce((SELECT sum(amount) FROM ledger_lines WHERE account = 'party:' || p.id || ':payable'), 0) AS ledger,
                   coalesce((SELECT sum(amount) FROM payout_items WHERE party_id = p.id AND status = 'PENDING'), 0) AS pending
              FROM parties p
            """.trimIndent(),
        ) { rs ->
            if (rs.getLong(2) != rs.getLong(3)) problems += "party ${rs.getString(1)} payable ${rs.getLong(2)} but pending payouts ${rs.getLong(3)}"
        }
        query(
            c,
            """
            SELECT p.id FROM payout_items p
              JOIN journal_entries e ON e.id = p.settled_entry_id
             WHERE p.status = 'PAID' AND e.kind <> 'PAYOUT_BATCH'
            """.trimIndent(),
        ) { rs -> problems += "payout ${rs.getLong(1)} is marked paid by a non-payout entry" }

        val entries = c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM journal_entries").use { it.next(); it.getLong(1) } }
        return ReconciliationReport(problems.isEmpty(), total, entries, problems)
    }

    private fun query(c: Connection, sql: String, each: (java.sql.ResultSet) -> Unit) {
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> while (rs.next()) each(rs) } }
    }
}
