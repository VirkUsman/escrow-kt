package escrowkt

import java.sql.SQLException
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals

class SchemaTest {
    @BeforeTest fun clean() = TestDb.reset()

    private fun party(name: String): UUID = UUID.randomUUID().also { id ->
        TestDb.db.txBlocking { c ->
            c.prepareStatement("INSERT INTO parties (id, name) VALUES (?, ?)").use { it.setObject(1, id); it.setString(2, name); it.executeUpdate() }
        }
    }

    private fun escrow(buyer: UUID, seller: UUID): UUID = UUID.randomUUID().also { id ->
        TestDb.db.txBlocking { c ->
            c.prepareStatement("INSERT INTO escrows (id, buyer_id, seller_id, currency) VALUES (?, ?, ?, 'USD')").use {
                it.setObject(1, id); it.setObject(2, buyer); it.setObject(3, seller); it.executeUpdate()
            }
        }
    }

    @Test
    fun buyerAndSellerMustDiffer() {
        val a = party("a")
        assertFailsWith<SQLException> { escrow(a, a) }
    }

    @Test
    fun milestoneCannotSettleMoreThanItsAmount() {
        val e = escrow(party("b"), party("s"))
        val m = UUID.randomUUID()
        TestDb.db.txBlocking { c ->
            c.prepareStatement("INSERT INTO milestones (id, escrow_id, seq, title, amount) VALUES (?, ?, 1, 'one', 1000)").use {
                it.setObject(1, m); it.setObject(2, e); it.executeUpdate()
            }
        }
        assertFailsWith<SQLException> {
            TestDb.db.txBlocking { c ->
                c.createStatement().use { it.executeUpdate("UPDATE milestones SET state = 'FUNDED', released_amount = 700, refunded_amount = 400") }
            }
        }
        val count = TestDb.db.txBlocking { c ->
            c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM milestones").use { it.next(); it.getInt(1) } }
        }
        assertEquals(1, count)
    }
}
