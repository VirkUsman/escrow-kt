package escrowkt

import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SettlementSweeperTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    private fun count(sql: String): Int = fx.db.txBlocking { c -> c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getInt(1) } } }

    @Test
    fun sweepPaysEveryPendingItemAndMovesTheMoneyOut() {
        val e = fx.escrow(listOf(10_000, 20_000), feeBps = 100)
        val id = fx.escrowId(e)
        e.milestones.forEach { m -> fx.db.txBlocking { fx.service.fund(it, id, UUID.fromString(m.id)) } }
        fx.db.txBlocking { fx.service.release(it, id, UUID.fromString(e.milestones[0].id), null) }
        fx.db.txBlocking { fx.service.refund(it, id, UUID.fromString(e.milestones[1].id), 5_000) }
        assertEquals(3, count("SELECT count(*) FROM payout_items WHERE status = 'PENDING'"))

        val r = SettlementSweeper(fx.db).sweep()
        assertEquals(3, r.items)
        assertEquals(15_000, r.amount)
        assertEquals(0, count("SELECT count(*) FROM payout_items WHERE status = 'PENDING'"))
        fx.db.txBlocking { c ->
            for (p in listOf(e.buyerId, e.sellerId, e.feePartyId!!)) assertEquals(0, Ledger.balance(c, Accounts.payable(UUID.fromString(p))))
            assertEquals(-15_000, Ledger.balance(c, Accounts.EXTERNAL))
            assertEquals(15_000, Ledger.balance(c, Accounts.holding(id)))
            assertEquals(0, Ledger.total(c))
        }
    }

    @Test
    fun secondSweepFindsNothing() {
        val e = fx.escrow()
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m); fx.service.release(it, id, m, null) }
        val sweeper = SettlementSweeper(fx.db, batchSize = 1)
        assertEquals(1, sweeper.sweep().items)
        assertEquals(SweepResult(0, 0, 0), sweeper.sweep())
    }

    @Test
    fun batchSizeSplitsTheWork() {
        val e = fx.escrow(List(7) { 1_000L })
        val id = fx.escrowId(e)
        e.milestones.forEach { m -> fx.db.txBlocking { fx.service.fund(it, id, UUID.fromString(m.id)); fx.service.release(it, id, UUID.fromString(m.id), null) } }
        val r = SettlementSweeper(fx.db, batchSize = 3).sweep()
        assertEquals(7, r.items)
        assertEquals(3, r.batches)
        assertEquals(7_000, r.amount)
    }
}
