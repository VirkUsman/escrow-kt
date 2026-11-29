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

    /**
     * Releases money to the seller (less the platform fee), fully by default or partially when
     * [amount] is given. The milestone row is locked with FOR UPDATE, so parallel releases and
     * refunds on one milestone queue up and each sees what the one before it left.
     */
    fun release(c: Connection, escrowId: UUID, milestoneId: UUID, amount: Long?): MilestoneView =
        settle(c, escrowId, milestoneId, Action.RELEASE, amount)

    /** Returns money to the buyer, fully by default or partially when [amount] is given. */
    fun refund(c: Connection, escrowId: UUID, milestoneId: UUID, amount: Long?): MilestoneView =
        settle(c, escrowId, milestoneId, Action.REFUND, amount)

    /**
     * Opens a dispute on a funded milestone. The milestone moves to DISPUTED, which the transition
     * table only lets leave through resolution, so release and refund are refused until then.
     */
    fun openDispute(c: Connection, escrowId: UUID, milestoneId: UUID, openedBy: String, reason: String): DisputeView {
        val opener = parseId(openedBy, "openedBy")
        if (reason.isBlank()) throw InvalidRequest("reason must not be blank")
        val m = lock(c, escrowId, milestoneId)
        val t = m.terms
        if (opener != t.buyer && opener != t.seller) throw InvalidRequest("only the buyer or the seller can open a dispute")
        val to = Transitions.next(m.state, Action.DISPUTE, m.remaining)
        c.prepareStatement("UPDATE milestones SET state = ? WHERE id = ? AND state = ?").use { ps ->
            ps.setString(1, to.name); ps.setObject(2, milestoneId); ps.setString(3, m.state.name)
            check(ps.executeUpdate() == 1) { "milestone $milestoneId moved while locked" }
        }
        val id = UUID.randomUUID()
        c.prepareStatement("INSERT INTO disputes (id, milestone_id, opened_by, reason, opened_at) VALUES (?, ?, ?, ?, ?)").use { ps ->
            ps.setObject(1, id); ps.setObject(2, milestoneId); ps.setObject(3, opener); ps.setString(4, reason.trim())
            ps.setTimestamp(5, java.sql.Timestamp.from(clock.instant())); ps.executeUpdate()
        }
        return DisputeView(id.toString(), milestoneId.toString(), opener.toString(), reason.trim(), "OPEN", null, null)
    }

    /**
     * Resolves the open dispute by splitting everything still in escrow between seller and buyer.
     * The split must add up to exactly what is left. The seller's share carries the platform fee
     * like any release. One ledger entry moves the money, and the milestone ends SETTLED.
     */
    fun resolveDispute(c: Connection, escrowId: UUID, milestoneId: UUID, toSeller: Long, toBuyer: Long): DisputeView {
        val m = lock(c, escrowId, milestoneId)
        Transitions.refuseIfNotAllowed(m.state, Action.RESOLVE)
        if (toSeller < 0 || toBuyer < 0) throw InvalidRequest("split amounts cannot be negative")
        if (toSeller + toBuyer != m.remaining) {
            throw InvalidRequest("split ${toSeller + toBuyer} must equal the ${m.remaining} left in escrow")
        }
        val to = Transitions.next(m.state, Action.RESOLVE)
        c.prepareStatement("UPDATE milestones SET released_amount = released_amount + ?, refunded_amount = refunded_amount + ?, state = ? WHERE id = ? AND state = ?").use { ps ->
            ps.setLong(1, toSeller); ps.setLong(2, toBuyer); ps.setString(3, to.name); ps.setObject(4, milestoneId); ps.setString(5, m.state.name)
            check(ps.executeUpdate() == 1) { "milestone $milestoneId moved while locked" }
        }
        val t = m.terms
        val fee = if (t.feeParty != null) feeOn(toSeller, t.feeBps) else 0L
        val lines = buildList {
            add(Line(Accounts.holding(escrowId), -m.remaining))
            if (toSeller - fee > 0) add(Line(Accounts.payable(t.seller), toSeller - fee))
            if (fee > 0) add(Line(Accounts.payable(t.feeParty!!), fee))
            if (toBuyer > 0) add(Line(Accounts.payable(t.buyer), toBuyer))
        }
        val entry = Ledger.post(c, "RESOLUTION", lines, escrowId, milestoneId)
        queuePayouts(c, escrowId, milestoneId, entry, buildList {
            if (toSeller - fee > 0) add(Payout(t.seller, toSeller - fee, "RESOLUTION"))
            if (fee > 0) add(Payout(t.feeParty!!, fee, "FEE"))
            if (toBuyer > 0) add(Payout(t.buyer, toBuyer, "RESOLUTION"))
        })
        return c.prepareStatement(
            "UPDATE disputes SET status = 'RESOLVED', to_seller = ?, to_buyer = ?, resolved_at = ? WHERE milestone_id = ? AND status = 'OPEN' RETURNING id, opened_by, reason",
        ).use { ps ->
            ps.setLong(1, toSeller); ps.setLong(2, toBuyer); ps.setTimestamp(3, java.sql.Timestamp.from(clock.instant())); ps.setObject(4, milestoneId)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "disputed milestone $milestoneId has no open dispute row" }
                DisputeView(rs.getString(1), milestoneId.toString(), rs.getString(2), rs.getString(3), "RESOLVED", toSeller, toBuyer)
            }
        }
    }

    private data class Locked(
        val state: MilestoneState, val amount: Long, val released: Long, val refunded: Long, val terms: Terms,
    ) {
        val remaining get() = amount - released - refunded
    }

    private fun lock(c: Connection, escrowId: UUID, milestoneId: UUID): Locked =
        c.prepareStatement(
            """
            SELECT m.state, m.amount, m.released_amount, m.refunded_amount, e.buyer_id, e.seller_id, e.fee_party_id, e.fee_bps
              FROM milestones m JOIN escrows e ON e.id = m.escrow_id
             WHERE m.id = ? AND m.escrow_id = ?
               FOR UPDATE OF m
            """.trimIndent(),
        ).use { ps ->
            ps.setObject(1, milestoneId); ps.setObject(2, escrowId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) throw NotFound("milestone $milestoneId does not belong to escrow $escrowId")
                Locked(
                    MilestoneState.valueOf(rs.getString(1)), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                    Terms(rs.getObject(5, UUID::class.java), rs.getObject(6, UUID::class.java), rs.getObject(7, UUID::class.java), rs.getInt(8)),
                )
            }
        }

    private fun settle(c: Connection, escrowId: UUID, milestoneId: UUID, action: Action, requested: Long?): MilestoneView {
        val m = lock(c, escrowId, milestoneId)
        Transitions.refuseIfNotAllowed(m.state, action)
        val x = requested ?: m.remaining
        if (x <= 0) throw InvalidRequest("amount must be a positive number of minor units")
        if (x > m.remaining) throw IllegalTransition("EXCEEDS_REMAINING", "amount $x is more than the ${m.remaining} left in escrow")
        val to = Transitions.next(m.state, action, m.remaining - x)
        val column = if (action == Action.RELEASE) "released_amount" else "refunded_amount"
        val view = c.prepareStatement(
            "UPDATE milestones SET $column = $column + ?, state = ? WHERE id = ? AND state = ? RETURNING $VIEW_COLUMNS",
        ).use { ps ->
            ps.setLong(1, x); ps.setString(2, to.name); ps.setObject(3, milestoneId); ps.setString(4, m.state.name)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "milestone $milestoneId moved while locked" }
                viewOf(rs)
            }
        }
        if (action == Action.RELEASE) payRelease(c, escrowId, milestoneId, m.terms, x)
        else payTo(c, escrowId, milestoneId, "REFUND", m.terms.buyer, x)
        return view
    }

    private data class Terms(val buyer: UUID, val seller: UUID, val feeParty: UUID?, val feeBps: Int)

    /** Platform fee in minor units, rounded down. The seller gets the rest, so no unit is lost. */
    internal fun feeOn(amount: Long, feeBps: Int): Long = amount * feeBps / 10_000

    private data class Payout(val party: UUID, val amount: Long, val reason: String)

    private fun payRelease(c: Connection, escrowId: UUID, milestoneId: UUID, t: Terms, x: Long) {
        val fee = if (t.feeParty != null) feeOn(x, t.feeBps) else 0L
        val lines = buildList {
            add(Line(Accounts.holding(escrowId), -x))
            add(Line(Accounts.payable(t.seller), x - fee))
            if (fee > 0) add(Line(Accounts.payable(t.feeParty!!), fee))
        }
        val entry = Ledger.post(c, "RELEASE", lines, escrowId, milestoneId)
        queuePayouts(c, escrowId, milestoneId, entry, buildList {
            add(Payout(t.seller, x - fee, "RELEASE"))
            if (fee > 0) add(Payout(t.feeParty!!, fee, "FEE"))
        })
    }

    private fun payTo(c: Connection, escrowId: UUID, milestoneId: UUID, reason: String, party: UUID, x: Long) {
        val entry = Ledger.post(c, reason, listOf(Line(Accounts.holding(escrowId), -x), Line(Accounts.payable(party), x)), escrowId, milestoneId)
        queuePayouts(c, escrowId, milestoneId, entry, listOf(Payout(party, x, reason)))
    }

    /** All payout rows for one ledger entry in a single statement. */
    private fun queuePayouts(c: Connection, escrowId: UUID, milestoneId: UUID, entry: Long, payouts: List<Payout>) {
        c.prepareStatement(
            """
            INSERT INTO payout_items (party_id, escrow_id, milestone_id, amount, reason, source_entry_id)
            SELECT t.party, ?, ?, t.amount, t.reason, ? FROM unnest(?::uuid[], ?::bigint[], ?::text[]) AS t(party, amount, reason)
            """.trimIndent(),
        ).use { ps ->
            ps.setObject(1, escrowId); ps.setObject(2, milestoneId); ps.setLong(3, entry)
            ps.setArray(4, c.createArrayOf("uuid", payouts.map { it.party }.toTypedArray()))
            ps.setArray(5, c.createArrayOf("bigint", payouts.map { it.amount }.toTypedArray()))
            ps.setArray(6, c.createArrayOf("text", payouts.map { it.reason }.toTypedArray()))
            ps.executeUpdate()
        }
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
        c.prepareStatement("SELECT $VIEW_COLUMNS FROM milestones WHERE id = ?").use { ps ->
            ps.setObject(1, id)
            ps.executeQuery().use { rs ->
                if (!rs.next()) throw NotFound("milestone $id does not exist")
                viewOf(rs)
            }
        }

    private fun partyExists(c: Connection, id: UUID): Boolean =
        c.prepareStatement("SELECT 1 FROM parties WHERE id = ?").use { ps -> ps.setObject(1, id); ps.executeQuery().use { it.next() } }

    companion object {
        private const val VIEW_COLUMNS = "id, seq, title, amount, released_amount, refunded_amount, state"

        private fun viewOf(rs: java.sql.ResultSet): MilestoneView {
            val amount = rs.getLong(4); val released = rs.getLong(5); val refunded = rs.getLong(6)
            return MilestoneView(rs.getString(1), rs.getInt(2), rs.getString(3), amount, released, refunded, amount - released - refunded, rs.getString(7))
        }

        fun parseId(text: String, field: String): UUID =
            runCatching { UUID.fromString(text) }.getOrElse { throw InvalidRequest("$field is not a valid id") }
    }
}
