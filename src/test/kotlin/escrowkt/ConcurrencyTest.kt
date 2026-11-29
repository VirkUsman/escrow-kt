package escrowkt

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConcurrencyTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    /** Runs every task at once (a latch lines them up) and returns what each one returned. */
    private fun <T> race(tasks: List<() -> T>): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val start = CountDownLatch(1)
        val futures = tasks.map { t -> pool.submit<Result<T>> { start.await(); runCatching(t) } }
        start.countDown()
        val out = futures.map { it.get() }
        pool.shutdown()
        return out
    }

    private fun funded(amount: Long, feeBps: Int = 0): Triple<EscrowView, UUID, UUID> {
        val e = fx.escrow(listOf(amount), feeBps)
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m) }
        return Triple(e, id, m)
    }

    @Test
    fun manyPartialReleasesAndRefundsNeverOverRelease() {
        val (_, id, m) = funded(10_000, feeBps = 300)
        val rnd = Random(7)
        val taken = AtomicLong()
        val tasks = (1..48).map { i ->
            val amt = rnd.nextLong(200, 900)
            val release = i % 2 == 0
            {
                fx.db.txBlocking { c -> if (release) fx.service.release(c, id, m, amt) else fx.service.refund(c, id, m, amt) }
                taken.addAndGet(amt)
            }
        }
        val results = race(tasks)
        val ok = results.count { it.isSuccess }
        assertTrue(ok in 1..48)
        results.filter { it.isFailure }.forEach { assertTrue(it.exceptionOrNull() is IllegalTransition, "unexpected ${it.exceptionOrNull()}") }
        fx.db.txBlocking { c ->
            val ms = fx.service.milestone(c, m)
            assertEquals(taken.get(), ms.releasedAmount + ms.refundedAmount, "money out must equal the sum of the winners")
            assertTrue(ms.releasedAmount + ms.refundedAmount <= 10_000)
            assertEquals(ms.remaining, Ledger.balance(c, Accounts.holding(id)))
            assertEquals(0, Ledger.total(c))
        }
    }

    @Test
    fun fullReleaseAgainstFullRefundHasExactlyOneWinner() {
        repeat(5) {
            val (e, id, m) = funded(7_777)
            val results = race(listOf(
                { fx.db.txBlocking { fx.service.release(it, id, m, null) } },
                { fx.db.txBlocking { fx.service.refund(it, id, m, null) } },
            ))
            assertEquals(1, results.count { it.isSuccess })
            val ms = fx.db.txBlocking { fx.service.milestone(it, m) }
            assertEquals("SETTLED", ms.state)
            assertEquals(7_777, ms.releasedAmount + ms.refundedAmount)
            fx.db.txBlocking { assertEquals(0, Ledger.balance(it, Accounts.holding(id))) }
            assertTrue(e.id.isNotEmpty())
        }
    }

    @Test
    fun disputeRacingARelease() {
        repeat(8) {
            val (e, id, m) = funded(5_000)
            race(listOf(
                { fx.db.txBlocking { fx.service.release(it, id, m, null) } },
                { fx.db.txBlocking { fx.service.openDispute(it, id, m, e.buyerId, "late") } },
            ))
            val ms = fx.db.txBlocking { fx.service.milestone(it, m) }
            when (ms.state) {
                "SETTLED" -> assertEquals(5_000, ms.releasedAmount)
                "DISPUTED" -> assertEquals(0, ms.releasedAmount)
                else -> error("unexpected state ${ms.state}")
            }
        }
    }

    @Test
    fun manyMilestonesInParallelKeepTheLedgerBalanced() {
        val e = fx.escrow(List(30) { 1_000L + it }, feeBps = 125)
        val id = fx.escrowId(e)
        val tasks = e.milestones.map { m ->
            {
                val mid = UUID.fromString(m.id)
                fx.db.txBlocking { fx.service.fund(it, id, mid) }
                fx.db.txBlocking { fx.service.release(it, id, mid, 400) }
                fx.db.txBlocking { fx.service.refund(it, id, mid, null) }
            }
        }
        assertTrue(race(tasks).all { it.isSuccess })
        fx.db.txBlocking { c ->
            assertEquals(0, Ledger.balance(c, Accounts.holding(id)))
            assertEquals(0, Ledger.total(c))
        }
    }
}
