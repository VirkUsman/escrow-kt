package escrowkt

import java.util.UUID

/** Test helpers that drive the service through real transactions. */
class Fixtures(val service: EscrowService = EscrowService()) {
    val db get() = TestDb.db

    fun party(name: String): PartyView = db.txBlocking { service.createParty(it, name) }

    fun escrow(
        amounts: List<Long> = listOf(10_000L),
        feeBps: Int = 0,
        withFeeParty: Boolean = feeBps > 0,
    ): EscrowView {
        val buyer = party("buyer"); val seller = party("seller")
        val fee = if (withFeeParty) party("platform") else null
        return db.txBlocking {
            service.createEscrow(
                it,
                CreateEscrow(buyer.id, seller.id, fee?.id, feeBps, "USD", amounts.mapIndexed { i, a -> MilestoneSpec("m${i + 1}", a) }),
            )
        }
    }

    fun escrowId(e: EscrowView): UUID = UUID.fromString(e.id)
}
