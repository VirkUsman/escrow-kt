package escrowkt

import kotlinx.serialization.Serializable
import java.sql.Connection
import java.time.Clock
import java.util.UUID

@Serializable
data class MilestoneSpec(val title: String, val amount: Long)

@Serializable
data class CreateEscrow(
    val buyerId: String,
    val sellerId: String,
    val feePartyId: String? = null,
    val feeBps: Int = 0,
    val currency: String,
    val milestones: List<MilestoneSpec>,
)

/**
 * Business operations. Each method runs inside a transaction opened by the caller, so the HTTP
 * layer can wrap it with the idempotency key insert and commit both together.
 */
class EscrowService(private val clock: Clock = Clock.systemUTC()) {

    fun createParty(c: Connection, name: String): PartyView {
        if (name.isBlank()) throw InvalidRequest("name must not be blank")
        val id = UUID.randomUUID()
        c.prepareStatement("INSERT INTO parties (id, name) VALUES (?, ?)").use { ps ->
            ps.setObject(1, id); ps.setString(2, name.trim()); ps.executeUpdate()
        }
        return PartyView(id.toString(), name.trim())
    }

    fun createEscrow(c: Connection, req: CreateEscrow): EscrowView {
        val buyer = parseId(req.buyerId, "buyerId")
        val seller = parseId(req.sellerId, "sellerId")
        val fee = req.feePartyId?.let { parseId(it, "feePartyId") }
        if (buyer == seller) throw InvalidRequest("buyer and seller must be different parties")
        if (fee != null && (fee == buyer || fee == seller)) throw InvalidRequest("fee party must differ from buyer and seller")
        if (fee == null && req.feeBps != 0) throw InvalidRequest("feeBps needs a fee party")
        if (req.feeBps !in 0..5000) throw InvalidRequest("feeBps must be between 0 and 5000")
        if (!Regex("[A-Z]{3}").matches(req.currency)) throw InvalidRequest("currency must be a 3 letter upper case code")
        if (req.milestones.isEmpty()) throw InvalidRequest("an escrow needs at least one milestone")
        if (req.milestones.size > 50) throw InvalidRequest("at most 50 milestones")
        req.milestones.forEach {
            if (it.amount <= 0) throw InvalidRequest("milestone amount must be a positive number of minor units")
            if (it.title.isBlank()) throw InvalidRequest("milestone title must not be blank")
        }
        for ((label, p) in listOf("buyer" to buyer, "seller" to seller) + listOfNotNull(fee?.let { "fee party" to it })) {
            if (!partyExists(c, p)) throw NotFound("$label $p does not exist")
        }
        val id = UUID.randomUUID()
        c.prepareStatement(
            "INSERT INTO escrows (id, buyer_id, seller_id, fee_party_id, fee_bps, currency, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
        ).use { ps ->
            ps.setObject(1, id); ps.setObject(2, buyer); ps.setObject(3, seller); ps.setObject(4, fee)
            ps.setInt(5, req.feeBps); ps.setString(6, req.currency)
            ps.setTimestamp(7, java.sql.Timestamp.from(clock.instant()))
            ps.executeUpdate()
        }
        c.prepareStatement("INSERT INTO milestones (id, escrow_id, seq, title, amount) VALUES (?, ?, ?, ?, ?)").use { ps ->
            req.milestones.forEachIndexed { i, m ->
                ps.setObject(1, UUID.randomUUID()); ps.setObject(2, id); ps.setInt(3, i + 1)
                ps.setString(4, m.title.trim()); ps.setLong(5, m.amount); ps.addBatch()
            }
            ps.executeBatch()
        }
        return getEscrow(c, id)
    }

    fun getEscrow(c: Connection, id: UUID): EscrowView {
        val head = c.prepareStatement("SELECT buyer_id, seller_id, fee_party_id, fee_bps, currency FROM escrows WHERE id = ?").use { ps ->
            ps.setObject(1, id)
            ps.executeQuery().use { rs ->
                if (!rs.next()) throw NotFound("escrow $id does not exist")
                listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getString(5))
            }
        }
        val milestones = c.prepareStatement(
            "SELECT id, seq, title, amount, released_amount, refunded_amount, state FROM milestones WHERE escrow_id = ? ORDER BY seq",
        ).use { ps ->
            ps.setObject(1, id)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val amount = rs.getLong(4); val released = rs.getLong(5); val refunded = rs.getLong(6)
                        add(MilestoneView(rs.getString(1), rs.getInt(2), rs.getString(3), amount, released, refunded, amount - released - refunded, rs.getString(7)))
                    }
                }
            }
        }
        return EscrowView(id.toString(), head[0] as String, head[1] as String, head[2] as String?, head[3] as Int, head[4] as String, milestones)
    }

    /**
     * Funds a PENDING milestone with its full amount. The state change is one conditional UPDATE,
     * so two concurrent fund calls cannot both win; the loser finds the row already FUNDED and is
     * told so. The ledger entry moves the money from outside into the escrow's holding account.
     */
    fun fund(c: Connection, escrowId: UUID, milestoneId: UUID): MilestoneView {
        val amount = c.prepareStatement(
            "UPDATE milestones SET state = 'FUNDED', funded_at = ? WHERE id = ? AND escrow_id = ? AND state = 'PENDING' RETURNING amount",
        ).use { ps ->
            ps.setTimestamp(1, java.sql.Timestamp.from(clock.instant()))
            ps.setObject(2, milestoneId); ps.setObject(3, escrowId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        } ?: throw whyNotAllowed(c, escrowId, milestoneId, Action.FUND)
        Ledger.post(
            c, "FUND",
            listOf(Line(Accounts.EXTERNAL, -amount), Line(Accounts.holding(escrowId), amount)),
            escrowId, milestoneId,
        )
        return milestone(c, milestoneId)
    }

    /** Why a conditional UPDATE matched no row: the milestone is missing, or it is in the wrong state. */
    internal fun whyNotAllowed(c: Connection, escrowId: UUID, milestoneId: UUID, action: Action): RuntimeException {
        val state = c.prepareStatement("SELECT state FROM milestones WHERE id = ? AND escrow_id = ?").use { ps ->
            ps.setObject(1, milestoneId); ps.setObject(2, escrowId)
            ps.executeQuery().use { rs -> if (rs.next()) MilestoneState.valueOf(rs.getString(1)) else null }
        } ?: return NotFound("milestone $milestoneId does not belong to escrow $escrowId")
        return runCatching { Transitions.refuseIfNotAllowed(state, action) }.exceptionOrNull() as? RuntimeException
            ?: IllegalTransition("CONFLICT", "milestone changed while the request was running")
    }

    fun milestone(c: Connection, id: UUID): MilestoneView =
        c.prepareStatement("SELECT id, seq, title, amount, released_amount, refunded_amount, state FROM milestones WHERE id = ?").use { ps ->
            ps.setObject(1, id)
            ps.executeQuery().use { rs ->
                if (!rs.next()) throw NotFound("milestone $id does not exist")
                val amount = rs.getLong(4); val released = rs.getLong(5); val refunded = rs.getLong(6)
                MilestoneView(rs.getString(1), rs.getInt(2), rs.getString(3), amount, released, refunded, amount - released - refunded, rs.getString(7))
            }
        }

    private fun partyExists(c: Connection, id: UUID): Boolean =
        c.prepareStatement("SELECT 1 FROM parties WHERE id = ?").use { ps -> ps.setObject(1, id); ps.executeQuery().use { it.next() } }

    companion object {
        fun parseId(text: String, field: String): UUID =
            runCatching { UUID.fromString(text) }.getOrElse { throw InvalidRequest("$field is not a valid id") }
    }
}
