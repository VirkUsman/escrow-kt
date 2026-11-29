package escrowkt

import java.sql.SQLException
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TransitionsTest {
    @BeforeTest fun clean() = TestDb.reset()

    @Test
    fun codeAndDatabaseAgreeOnTheEdges() {
        val inDb = TestDb.db.txBlocking { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT from_state, to_state FROM milestone_transitions").use { rs ->
                    buildSet { while (rs.next()) add(MilestoneState.valueOf(rs.getString(1)) to MilestoneState.valueOf(rs.getString(2))) }
                }
            }
        }
        assertEquals(Transitions.edges, inDb)
    }

    @Test
    fun everyActionFromEveryStateEitherLandsOnAnEdgeOrIsRefusedWithACode() {
        for (from in MilestoneState.entries) for (action in Action.entries) {
            val result = runCatching { Transitions.next(from, action, remainingAfter = 5) }
            if (from in Transitions.allowedFrom(action)) {
                val to = result.getOrThrow()
                assertTrue((from to to) in Transitions.edges, "$from --$action--> $to")
            } else {
                val e = result.exceptionOrNull() as IllegalTransition
                assertTrue(e.code.isNotBlank() && e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun releaseOfTheLastFundsSettlesAndAPartialLeavesItOpen() {
        assertEquals(MilestoneState.PART_SETTLED, Transitions.next(MilestoneState.FUNDED, Action.RELEASE, 300))
        assertEquals(MilestoneState.SETTLED, Transitions.next(MilestoneState.PART_SETTLED, Action.REFUND, 0))
    }

    @Test
    fun disputeFreezesReleaseAndRefund() {
        for (a in listOf(Action.RELEASE, Action.REFUND)) {
            val e = assertFailsWith<IllegalTransition> { Transitions.next(MilestoneState.DISPUTED, a, 0) }
            assertEquals("DISPUTE_HOLD", e.code)
        }
    }

    @Test
    fun databaseRefusesAnIllegalJumpEvenIfTheCodeIsBypassed() {
        val m = seedMilestone(1000)
        assertFailsWith<SQLException> { rawUpdate("UPDATE milestones SET state = 'SETTLED', released_amount = 1000 WHERE id = '$m'") }
        rawUpdate("UPDATE milestones SET state = 'FUNDED' WHERE id = '$m'")
        rawUpdate("UPDATE milestones SET state = 'DISPUTED' WHERE id = '$m'")
        val ex = assertFailsWith<SQLException> { rawUpdate("UPDATE milestones SET state = 'PART_SETTLED', released_amount = 10 WHERE id = '$m'") }
        assertTrue(ex.message!!.contains("illegal milestone transition"), ex.message)
        rawUpdate("UPDATE milestones SET state = 'SETTLED', refunded_amount = 1000 WHERE id = '$m'")
        assertFailsWith<SQLException> { rawUpdate("UPDATE milestones SET state = 'FUNDED' WHERE id = '$m'") }
    }

    private fun rawUpdate(sql: String) = TestDb.db.txBlocking { c -> c.createStatement().use { it.executeUpdate(sql) } }

    private fun seedMilestone(amount: Long): UUID {
        val b = UUID.randomUUID(); val s = UUID.randomUUID(); val e = UUID.randomUUID(); val m = UUID.randomUUID()
        rawUpdate("INSERT INTO parties (id, name) VALUES ('$b', 'b'), ('$s', 's')")
        rawUpdate("INSERT INTO escrows (id, buyer_id, seller_id, currency) VALUES ('$e', '$b', '$s', 'USD')")
        rawUpdate("INSERT INTO milestones (id, escrow_id, seq, title, amount) VALUES ('$m', '$e', 1, 'm', $amount)")
        return m
    }
}
