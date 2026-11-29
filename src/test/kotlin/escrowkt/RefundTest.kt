package escrowkt

import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RefundTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    private fun payable(party: String): Long = fx.db.txBlocking { Ledger.balance(it, Accounts.payable(UUID.fromString(party))) }

    private fun funded(): Triple<EscrowView, UUID, UUID> {
        val e = fx.escrow(listOf(8_000), feeBps = 500)
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m) }
        return Triple(e, id, m)
    }

    @Test
    fun fullRefundGoesToTheBuyerWithNoFee() {
        val (e, id, m) = funded()
        val r = fx.db.txBlocking { fx.service.refund(it, id, m, null) }
        assertEquals("SETTLED", r.state)
        assertEquals(8_000, r.refundedAmount)
        assertEquals(8_000, payable(e.buyerId))
        assertEquals(0, payable(e.feePartyId!!))
    }

    @Test
    fun releaseThenRefundTheRestSettlesTheMilestone() {
        val (e, id, m) = funded()
        fx.db.txBlocking { fx.service.release(it, id, m, 5_000) }
        val r = fx.db.txBlocking { fx.service.refund(it, id, m, null) }
        assertEquals("SETTLED", r.state)
        assertEquals(5_000, r.releasedAmount)
        assertEquals(3_000, r.refundedAmount)
        assertEquals(3_000, payable(e.buyerId))
        assertEquals(4_750, payable(e.sellerId))
        assertEquals(250, payable(e.feePartyId!!))
        fx.db.txBlocking { c -> assertEquals(0, Ledger.balance(c, Accounts.holding(id))); assertEquals(0, Ledger.total(c)) }
    }

    @Test
    fun refundBeyondWhatIsLeftIsRefused() {
        val (_, id, m) = funded()
        fx.db.txBlocking { fx.service.refund(it, id, m, 2_000) }
        assertEquals("EXCEEDS_REMAINING", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.refund(it, id, m, 6_001) } }.code)
    }

    @Test
    fun settledMilestoneCannotBeRefundedAgain() {
        val (_, id, m) = funded()
        fx.db.txBlocking { fx.service.refund(it, id, m, null) }
        assertEquals("ALREADY_SETTLED", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.refund(it, id, m, null) } }.code)
    }
}
