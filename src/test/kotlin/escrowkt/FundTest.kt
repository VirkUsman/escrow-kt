package escrowkt

import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FundTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    @Test
    fun fundingMovesMoneyIntoHolding() {
        val e = fx.escrow(listOf(10_000, 4_000))
        val id = fx.escrowId(e)
        val m = fx.db.txBlocking { fx.service.fund(it, id, UUID.fromString(e.milestones[0].id)) }
        assertEquals("FUNDED", m.state)
        fx.db.txBlocking { c ->
            assertEquals(10_000, Ledger.balance(c, Accounts.holding(id)))
            assertEquals(-10_000, Ledger.balance(c, Accounts.EXTERNAL))
            assertEquals(0, Ledger.total(c))
        }
    }

    @Test
    fun cannotFundTwice() {
        val e = fx.escrow()
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m) }
        val ex = assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.fund(it, id, m) } }
        assertEquals("ALREADY_FUNDED", ex.code)
        fx.db.txBlocking { assertEquals(10_000, Ledger.balance(it, Accounts.holding(id))) }
    }

    @Test
    fun milestoneFromAnotherEscrowIsNotFound() {
        val a = fx.escrow(); val b = fx.escrow()
        assertFailsWith<NotFound> { fx.db.txBlocking { fx.service.fund(it, fx.escrowId(a), UUID.fromString(b.milestones[0].id)) } }
    }

    @Test
    fun racingFundCallsFundExactlyOnce() {
        val e = fx.escrow()
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        val pool = Executors.newFixedThreadPool(16)
        val results = (1..16).map { pool.submit<Boolean> { runCatching { fx.db.txBlocking { c -> fx.service.fund(c, id, m) } }.isSuccess } }.map { it.get() }
        pool.shutdown(); pool.awaitTermination(10, TimeUnit.SECONDS)
        assertEquals(1, results.count { it })
        fx.db.txBlocking { assertEquals(10_000, Ledger.balance(it, Accounts.holding(id))) }
    }
}
