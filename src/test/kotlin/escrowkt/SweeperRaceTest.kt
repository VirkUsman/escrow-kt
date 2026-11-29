package escrowkt

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SweeperRaceTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    /** n funded-and-released milestones, spread over escrows of up to 40 (the API caps an escrow at 50). */
    private fun released(n: Int, each: Long) {
        (0 until n).chunked(40).forEach { chunk ->
            val e = fx.escrow(List(chunk.size) { each }, feeBps = 200)
            val id = fx.escrowId(e)
            e.milestones.forEach { m ->
                val mid = UUID.fromString(m.id)
                fx.db.txBlocking { fx.service.fund(it, id, mid); fx.service.release(it, id, mid, null) }
            }
        }
    }

    @Test
    fun twoSweepersNeverPayTheSameItem() {
        released(120, 1_000)
        val pending = fx.db.txBlocking { c -> c.createStatement().use { st -> st.executeQuery("SELECT count(*), sum(amount) FROM payout_items").use { it.next(); it.getInt(1) to it.getLong(2) } } }
        val results = runSweepers(count = 2, batchSize = 7)

        assertEquals(pending.first, results.sumOf { it.items }, "every item paid exactly once across both sweepers")
        assertEquals(pending.second, results.sumOf { it.amount })
        fx.db.txBlocking { c ->
            assertEquals(0, c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM payout_items WHERE status = 'PENDING'").use { it.next(); it.getInt(1) } })
            assertEquals(-(120 * 1_000L) + pending.second, Ledger.balance(c, Accounts.EXTERNAL))
            // each payout entry is referenced by the items it paid, and every item has exactly one
            assertEquals(pending.first, c.createStatement().use { st -> st.executeQuery("SELECT count(settled_entry_id) FROM payout_items").use { it.next(); it.getInt(1) } })
            val r = Reconciliation.run(c)
            assertTrue(r.ok, r.problems.toString())
        }
    }

    @Test
    fun sixSweepersAgainstOneBacklog() {
        released(200, 500)
        val total = fx.db.txBlocking { c -> c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM payout_items").use { it.next(); it.getInt(1) } } }
        val results = runSweepers(count = 6, batchSize = 5)
        assertEquals(total, results.sumOf { it.items })
        fx.db.txBlocking { c -> assertTrue(Reconciliation.run(c).ok) }
    }

    @Test
    fun sweeperRunningWhileReleasesKeepArriving() {
        val escrows = listOf(fx.escrow(List(30) { 1_000L }), fx.escrow(List(30) { 1_000L }))
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val producers = escrows.flatMap { e -> e.milestones.chunked(15).map { e to it } }.map { (e, chunk) ->
            pool.submit {
                start.await()
                val id = fx.escrowId(e)
                chunk.forEach { m ->
                    val mid = UUID.fromString(m.id)
                    fx.db.txBlocking { fx.service.fund(it, id, mid); fx.service.release(it, id, mid, null) }
                }
            }
        }
        val sweeping = pool.submit<Int> { start.await(); var paid = 0; repeat(30) { paid += SettlementSweeper(fx.db, batchSize = 4).sweep().items; Thread.sleep(5) }; paid }
        start.countDown()
        producers.forEach { it.get() }
        val during = sweeping.get()
        pool.shutdown()
        val after = SettlementSweeper(fx.db).sweep().items
        assertEquals(60, during + after)
        fx.db.txBlocking { c -> assertTrue(Reconciliation.run(c).ok) }
    }

    private fun runSweepers(count: Int, batchSize: Int): List<SweepResult> {
        val pool = Executors.newFixedThreadPool(count)
        val start = CountDownLatch(1)
        val futures = (1..count).map { pool.submit<SweepResult> { start.await(); SettlementSweeper(fx.db, batchSize = batchSize).sweep() } }
        start.countDown()
        val out = futures.map { it.get() }
        pool.shutdown()
        return out
    }
}
