package escrowkt

import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReleaseTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    private fun funded(amounts: List<Long> = listOf(10_000), feeBps: Int = 0): Triple<EscrowView, UUID, UUID> {
        val e = fx.escrow(amounts, feeBps)
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m) }
        return Triple(e, id, m)
    }

    private fun payable(e: EscrowView, party: String): Long =
        fx.db.txBlocking { Ledger.balance(it, Accounts.payable(UUID.fromString(party))) }

    @Test
    fun fullReleasePaysTheSellerAndSettles() {
        val (e, id, m) = funded()
        val r = fx.db.txBlocking { fx.service.release(it, id, m, null) }
        assertEquals("SETTLED", r.state)
        assertEquals(10_000, r.releasedAmount)
        assertEquals(10_000, payable(e, e.sellerId))
        fx.db.txBlocking { assertEquals(0, Ledger.balance(it, Accounts.holding(id))) }
    }

    @Test
    fun partialReleasesSplitTheFeeAndLeaveTheRestInEscrow() {
        val (e, id, m) = funded(feeBps = 250)
        val first = fx.db.txBlocking { fx.service.release(it, id, m, 4_000) }
        assertEquals("PART_SETTLED", first.state)
        assertEquals(6_000, first.remaining)
        assertEquals(3_900, payable(e, e.sellerId))
        assertEquals(100, payable(e, e.feePartyId!!))
        val second = fx.db.txBlocking { fx.service.release(it, id, m, null) }
        assertEquals("SETTLED", second.state)
        assertEquals(10_000 - 250, payable(e, e.sellerId))
        assertEquals(250, payable(e, e.feePartyId!!))
        fx.db.txBlocking { c -> assertEquals(0, Ledger.balance(c, Accounts.holding(id))); assertEquals(0, Ledger.total(c)) }
    }

    @Test
    fun cannotReleaseMoreThanIsLeft() {
        val (_, id, m) = funded()
        fx.db.txBlocking { fx.service.release(it, id, m, 9_000) }
        val ex = assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.release(it, id, m, 1_001) } }
        assertEquals("EXCEEDS_REMAINING", ex.code)
        assertFailsWith<InvalidRequest> { fx.db.txBlocking { fx.service.release(it, id, m, 0) } }
    }

    @Test
    fun cannotReleaseUnfundedOrSettled() {
        val e = fx.escrow()
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        assertEquals("NOT_FUNDED", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.release(it, id, m, null) } }.code)
        fx.db.txBlocking { fx.service.fund(it, id, m) }
        fx.db.txBlocking { fx.service.release(it, id, m, null) }
        assertEquals("ALREADY_SETTLED", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.release(it, id, m, null) } }.code)
    }

    @Test
    fun aFailedReleaseLeavesNoTrace() {
        val (_, id, m) = funded()
        runCatching { fx.db.txBlocking { fx.service.release(it, id, m, 99_999) } }
        fx.db.txBlocking { c ->
            assertEquals(10_000, Ledger.balance(c, Accounts.holding(id)))
            assertEquals(10_000, fx.service.milestone(c, m).remaining)
        }
    }
}
