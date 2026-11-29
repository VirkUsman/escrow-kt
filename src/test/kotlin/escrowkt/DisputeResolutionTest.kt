package escrowkt

import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DisputeResolutionTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    private fun payable(party: String): Long = fx.db.txBlocking { Ledger.balance(it, Accounts.payable(UUID.fromString(party))) }

    private fun disputed(feeBps: Int = 1000): Triple<EscrowView, UUID, UUID> {
        val e = fx.escrow(listOf(10_000), feeBps)
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m); fx.service.openDispute(it, id, m, e.buyerId, "half delivered") }
        return Triple(e, id, m)
    }

    @Test
    fun splitPaysEachSideAndTheFeeOnTheSellersShare() {
        val (e, id, m) = disputed()
        val d = fx.db.txBlocking { fx.service.resolveDispute(it, id, m, 6_000, 4_000) }
        assertEquals("RESOLVED", d.status)
        val ms = fx.db.txBlocking { fx.service.milestone(it, m) }
        assertEquals("SETTLED", ms.state)
        assertEquals(6_000, ms.releasedAmount)
        assertEquals(4_000, ms.refundedAmount)
        assertEquals(5_400, payable(e.sellerId))
        assertEquals(600, payable(e.feePartyId!!))
        assertEquals(4_000, payable(e.buyerId))
        fx.db.txBlocking { c -> assertEquals(0, Ledger.balance(c, Accounts.holding(id))); assertEquals(0, Ledger.total(c)) }
    }

    @Test
    fun everythingToOneSideWorks() {
        val (e, id, m) = disputed(feeBps = 0)
        fx.db.txBlocking { fx.service.resolveDispute(it, id, m, 0, 10_000) }
        assertEquals(10_000, payable(e.buyerId))
        assertEquals(0, payable(e.sellerId))
    }

    @Test
    fun splitMustMatchWhatIsLeftExactly() {
        val (_, id, m) = disputed()
        assertFailsWith<InvalidRequest> { fx.db.txBlocking { fx.service.resolveDispute(it, id, m, 5_000, 4_999) } }
        assertFailsWith<InvalidRequest> { fx.db.txBlocking { fx.service.resolveDispute(it, id, m, 10_001, -1) } }
        assertEquals("DISPUTED", fx.db.txBlocking { fx.service.milestone(it, m) }.state)
    }

    @Test
    fun resolvingTwiceOrWithoutADisputeIsRefused() {
        val (_, id, m) = disputed()
        fx.db.txBlocking { fx.service.resolveDispute(it, id, m, 10_000, 0) }
        assertEquals("ALREADY_SETTLED", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.resolveDispute(it, id, m, 10_000, 0) } }.code)
        val e2 = fx.escrow(); val id2 = fx.escrowId(e2); val m2 = UUID.fromString(e2.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id2, m2) }
        assertEquals("NO_OPEN_DISPUTE", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.resolveDispute(it, id2, m2, 10_000, 0) } }.code)
    }

    @Test
    fun resolvedMilestoneIsNoLongerFrozenButIsSettled() {
        val (_, id, m) = disputed()
        fx.db.txBlocking { fx.service.resolveDispute(it, id, m, 5_000, 5_000) }
        assertEquals("ALREADY_SETTLED", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.release(it, id, m, null) } }.code)
    }
}
