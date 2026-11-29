package escrowkt

import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReconciliationTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    private fun report() = fx.db.txBlocking { Reconciliation.run(it) }

    @Test
    fun emptyLedgerReconciles() {
        val r = report()
        assertTrue(r.ok, r.problems.toString())
        assertEquals(0, r.entries)
    }

    @Test
    fun aBusyHistoryReconcilesAtEveryStep() {
        val e = fx.escrow(listOf(9_000, 4_000, 2_500), feeBps = 275)
        val id = fx.escrowId(e)
        val ms = e.milestones.map { UUID.fromString(it.id) }
        fun step(label: String, f: (java.sql.Connection) -> Unit) {
            fx.db.txBlocking(f)
            val r = report()
            assertTrue(r.ok, "$label: ${r.problems}")
            assertEquals(0, r.ledgerTotal)
        }
        step("fund all") { c -> ms.forEach { fx.service.fund(c, id, it) } }
        step("partial release") { fx.service.release(it, id, ms[0], 3_333) }
        step("partial refund") { fx.service.refund(it, id, ms[0], 1_111) }
        step("dispute") { fx.service.openDispute(it, id, ms[1], e.sellerId, "scope") }
        step("resolve") { fx.service.resolveDispute(it, id, ms[1], 1_001, 2_999) }
        step("full release") { fx.service.release(it, id, ms[2], null) }
        step("first sweep") { SettlementSweeper(fx.db, batchSize = 2).sweep() }
        step("rest of milestone 0") { fx.service.release(it, id, ms[0], null) }
        step("second sweep") { SettlementSweeper(fx.db).sweep() }
    }

    @Test
    fun aTamperedBalanceIsReported() {
        val e = fx.escrow()
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m) }
        // a payout marked paid without a ledger entry cannot happen (CHECK), so tamper with the milestone instead
        fx.db.txBlocking { c -> c.createStatement().use { it.executeUpdate("UPDATE milestones SET state = 'PART_SETTLED', released_amount = 100 WHERE id = '$m'") } }
        val r = report()
        assertTrue(!r.ok)
        assertTrue(r.problems.any { it.contains("holds 10000, expected 9900") }, r.problems.toString())
    }
}
