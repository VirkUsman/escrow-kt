package escrowkt

import java.sql.SQLException
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DisputeHoldTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    private fun funded(): Triple<EscrowView, UUID, UUID> {
        val e = fx.escrow(listOf(6_000))
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        fx.db.txBlocking { fx.service.fund(it, id, m) }
        return Triple(e, id, m)
    }

    @Test
    fun openingADisputeFreezesTheMilestone() {
        val (e, id, m) = funded()
        val d = fx.db.txBlocking { fx.service.openDispute(it, id, m, e.buyerId, "work not delivered") }
        assertEquals("OPEN", d.status)
        assertEquals("DISPUTED", fx.db.txBlocking { fx.service.milestone(it, m) }.state)
        for (op in listOf<(java.sql.Connection) -> Any>({ fx.service.release(it, id, m, null) }, { fx.service.refund(it, id, m, 100) })) {
            assertEquals("DISPUTE_HOLD", assertFailsWith<IllegalTransition> { fx.db.txBlocking(op) }.code)
        }
        fx.db.txBlocking { assertEquals(6_000, Ledger.balance(it, Accounts.holding(id))) }
    }

    @Test
    fun partiallyReleasedMilestoneCanBeDisputedForTheRest() {
        val (e, id, m) = funded()
        fx.db.txBlocking { fx.service.release(it, id, m, 1_000) }
        fx.db.txBlocking { fx.service.openDispute(it, id, m, e.sellerId, "buyer went quiet") }
        assertEquals(5_000, fx.db.txBlocking { fx.service.milestone(it, m) }.remaining)
    }

    @Test
    fun onlyBuyerOrSellerMayOpenOneAndOnlyOnce() {
        val (e, id, m) = funded()
        assertFailsWith<InvalidRequest> { fx.db.txBlocking { fx.service.openDispute(it, id, m, UUID.randomUUID().toString(), "x") } }
        assertFailsWith<InvalidRequest> { fx.db.txBlocking { fx.service.openDispute(it, id, m, e.buyerId, " ") } }
        fx.db.txBlocking { fx.service.openDispute(it, id, m, e.buyerId, "late") }
        assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.openDispute(it, id, m, e.sellerId, "again") } }
    }

    @Test
    fun cannotDisputeAnUnfundedOrSettledMilestone() {
        val e = fx.escrow()
        val id = fx.escrowId(e); val m = UUID.fromString(e.milestones[0].id)
        assertEquals("NOT_FUNDED", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.openDispute(it, id, m, e.buyerId, "x") } }.code)
        fx.db.txBlocking { fx.service.fund(it, id, m); fx.service.refund(it, id, m, null) }
        assertEquals("ALREADY_SETTLED", assertFailsWith<IllegalTransition> { fx.db.txBlocking { fx.service.openDispute(it, id, m, e.buyerId, "x") } }.code)
    }

    @Test
    fun databaseAllowsOnlyOneOpenDisputePerMilestone() {
        val (e, _, m) = funded()
        fun insert() = fx.db.txBlocking { c ->
            c.prepareStatement("INSERT INTO disputes (id, milestone_id, opened_by, reason) VALUES (?, ?, ?, 'r')").use {
                it.setObject(1, UUID.randomUUID()); it.setObject(2, m); it.setObject(3, UUID.fromString(e.buyerId)); it.executeUpdate()
            }
        }
        insert()
        assertFailsWith<SQLException> { insert() }
    }
}
