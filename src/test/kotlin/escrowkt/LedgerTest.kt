package escrowkt

import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LedgerTest {
    @BeforeTest fun clean() = TestDb.reset()

    @Test
    fun postingMovesBalances() {
        val party = UUID.randomUUID()
        TestDb.db.txBlocking { c ->
            Ledger.post(c, "in", listOf(Line(Accounts.EXTERNAL, -1000), Line(Accounts.payable(party), 1000)))
            Ledger.post(c, "out", listOf(Line(Accounts.payable(party), -400), Line(Accounts.EXTERNAL, 400)))
        }
        TestDb.db.txBlocking { c ->
            assertEquals(600, Ledger.balance(c, Accounts.payable(party)))
            assertEquals(-600, Ledger.balance(c, Accounts.EXTERNAL))
            assertEquals(0, Ledger.total(c))
        }
    }

    @Test
    fun unbalancedEntryIsRefusedBeforeItReachesTheDatabase() {
        assertFailsWith<LedgerImbalance> {
            TestDb.db.txBlocking { c -> Ledger.post(c, "bad", listOf(Line("a", -10), Line("b", 9))) }
        }
        assertFailsWith<LedgerImbalance> {
            TestDb.db.txBlocking { c -> Ledger.post(c, "single", listOf(Line("a", 0))) }
        }
    }
}
