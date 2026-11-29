package escrowkt

import java.sql.Connection
import java.time.Clock
import java.util.UUID

data class SweepResult(val items: Int, val batches: Int, val amount: Long)

/**
 * Pays out released funds. Each batch claims up to [batchSize] PENDING payout rows with
 * FOR UPDATE SKIP LOCKED, so any number of sweepers, on this instance or others, take disjoint
 * rows and none waits on another. Claiming, the ledger entry that moves the money from each
 * party's payable account to the outside, and the PAID marks are one transaction: a crash
 * mid-batch rolls the lot back and the rows are picked up again.
 */
class SettlementSweeper(private val db: Db, private val clock: Clock = Clock.systemUTC(), private val batchSize: Int = 500) {

    /** Runs batches until nothing is left to claim. Safe to call from several sweepers at once. */
    fun sweep(): SweepResult {
        var items = 0; var batches = 0; var amount = 0L
        while (true) {
            val (n, sum) = db.txBlocking { payBatch(it) }
            if (n == 0) break
            items += n; batches++; amount += sum
        }
        return SweepResult(items, batches, amount)
    }

    private fun payBatch(c: Connection): Pair<Int, Long> {
        val ids = ArrayList<Long>()
        val perParty = LinkedHashMap<UUID, Long>()
        c.prepareStatement(
            "SELECT id, party_id, amount FROM payout_items WHERE status = 'PENDING' ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
        ).use { ps ->
            ps.setInt(1, batchSize)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    ids += rs.getLong(1)
                    perParty.merge(rs.getObject(2, UUID::class.java), rs.getLong(3), Long::plus)
                }
            }
        }
        if (ids.isEmpty()) return 0 to 0L
        val total = perParty.values.sum()
        val lines = perParty.map { (party, sum) -> Line(Accounts.payable(party), -sum) } + Line(Accounts.EXTERNAL, total)
        val entry = Ledger.post(c, "PAYOUT_BATCH", lines, memo = "${ids.size} payouts")
        val updated = c.prepareStatement(
            "UPDATE payout_items SET status = 'PAID', settled_entry_id = ?, paid_at = ? WHERE id = ANY (?) AND status = 'PENDING'",
        ).use { ps ->
            ps.setLong(1, entry)
            ps.setTimestamp(2, java.sql.Timestamp.from(clock.instant()))
            ps.setArray(3, c.createArrayOf("bigint", ids.toTypedArray()))
            ps.executeUpdate()
        }
        check(updated == ids.size) { "claimed ${ids.size} payouts but marked $updated" }
        return ids.size to total
    }
}
