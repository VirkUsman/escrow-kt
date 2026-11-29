package escrowkt

import java.sql.Connection
import java.util.UUID

/**
 * Ledger accounts. Lines are signed: a positive amount adds to the account, a negative one takes
 * from it, and every entry sums to zero. Money from outside enters as a negative line on
 * [EXTERNAL], so the whole ledger always sums to zero and the outside balance is the mirror of
 * everything held or owed inside.
 */
object Accounts {
    const val EXTERNAL = "external:bank"
    fun holding(escrowId: UUID) = "escrow:$escrowId:holding"
    fun payable(partyId: UUID) = "party:$partyId:payable"
}

data class Line(val account: String, val amount: Long)

class LedgerImbalance(message: String) : IllegalStateException(message)

object Ledger {
    /**
     * Posts one balanced entry and returns its id. The balance is checked here for a clear error
     * and again by the database trigger, which is the one that cannot be bypassed.
     */
    fun post(
        c: Connection,
        kind: String,
        lines: List<Line>,
        escrowId: UUID? = null,
        milestoneId: UUID? = null,
        memo: String? = null,
    ): Long {
        val total = lines.sumOf { it.amount }
        if (lines.size < 2 || total != 0L) throw LedgerImbalance("entry '$kind' does not balance: sum $total over ${lines.size} lines")
        // One statement, one round trip: the entry and all its lines are inserted together.
        return c.prepareStatement(
            """
            WITH e AS (
                INSERT INTO journal_entries (kind, escrow_id, milestone_id, memo) VALUES (?, ?, ?, ?) RETURNING id
            )
            INSERT INTO ledger_lines (entry_id, account, amount)
            SELECT e.id, t.account, t.amount FROM e, unnest(?::text[], ?::bigint[]) AS t(account, amount)
            RETURNING entry_id
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, kind)
            ps.setObject(2, escrowId)
            ps.setObject(3, milestoneId)
            ps.setString(4, memo)
            ps.setArray(5, c.createArrayOf("text", lines.map { it.account }.toTypedArray()))
            ps.setArray(6, c.createArrayOf("bigint", lines.map { it.amount }.toTypedArray()))
            ps.executeQuery().use { it.next(); it.getLong(1) }
        }
    }

    fun balance(c: Connection, account: String): Long =
        c.prepareStatement("SELECT coalesce(sum(amount), 0) FROM ledger_lines WHERE account = ?").use { ps ->
            ps.setString(1, account)
            ps.executeQuery().use { it.next(); it.getLong(1) }
        }

    /** Sum of every line in the ledger. Zero, always. */
    fun total(c: Connection): Long =
        c.createStatement().use { st -> st.executeQuery("SELECT coalesce(sum(amount), 0) FROM ledger_lines").use { it.next(); it.getLong(1) } }
}
