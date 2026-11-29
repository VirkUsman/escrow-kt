package escrowkt

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EscrowCreationTest {
    private val fx = Fixtures()
    @BeforeTest fun clean() = TestDb.reset()

    @Test
    fun createsEscrowWithOrderedPendingMilestones() {
        val e = fx.escrow(listOf(5_000, 2_500, 1_000), feeBps = 250)
        assertEquals(3, e.milestones.size)
        assertEquals(listOf(1, 2, 3), e.milestones.map { it.seq })
        assertEquals(setOf("PENDING"), e.milestones.map { it.state }.toSet())
        assertEquals(listOf(5_000L, 2_500L, 1_000L), e.milestones.map { it.remaining })
        assertEquals(250, e.feeBps)
    }

    @Test
    fun refusesBadInput() {
        val a = fx.party("a"); val b = fx.party("b")
        fun create(req: CreateEscrow) = fx.db.txBlocking { fx.service.createEscrow(it, req) }
        val ms = listOf(MilestoneSpec("x", 100))
        assertFailsWith<InvalidRequest> { create(CreateEscrow(a.id, a.id, null, 0, "USD", ms)) }
        assertFailsWith<InvalidRequest> { create(CreateEscrow(a.id, b.id, null, 100, "USD", ms)) }
        assertFailsWith<InvalidRequest> { create(CreateEscrow(a.id, b.id, null, 0, "usd", ms)) }
        assertFailsWith<InvalidRequest> { create(CreateEscrow(a.id, b.id, null, 0, "USD", emptyList())) }
        assertFailsWith<InvalidRequest> { create(CreateEscrow(a.id, b.id, null, 0, "USD", listOf(MilestoneSpec("x", 0)))) }
        assertFailsWith<InvalidRequest> { create(CreateEscrow("nope", b.id, null, 0, "USD", ms)) }
        assertFailsWith<NotFound> { create(CreateEscrow(a.id, java.util.UUID.randomUUID().toString(), null, 0, "USD", ms)) }
    }

    @Test
    fun unknownEscrowIsNotFound() {
        assertFailsWith<NotFound> { fx.db.txBlocking { fx.service.getEscrow(it, java.util.UUID.randomUUID()) } }
    }
}
