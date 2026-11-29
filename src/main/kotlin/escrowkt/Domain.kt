package escrowkt

import kotlinx.serialization.Serializable

@Serializable
data class PartyView(val id: String, val name: String)

@Serializable
data class MilestoneView(
    val id: String,
    val seq: Int,
    val title: String,
    val amount: Long,
    val releasedAmount: Long,
    val refundedAmount: Long,
    val remaining: Long,
    val state: String,
)

@Serializable
data class EscrowView(
    val id: String,
    val buyerId: String,
    val sellerId: String,
    val feePartyId: String?,
    val feeBps: Int,
    val currency: String,
    val milestones: List<MilestoneView>,
)

/** A request that is well formed JSON but breaks a business rule. Maps to HTTP 400. */
class InvalidRequest(message: String) : RuntimeException(message)

/** Maps to HTTP 404. */
class NotFound(message: String) : RuntimeException(message)

@Serializable
data class DisputeView(
    val id: String,
    val milestoneId: String,
    val openedBy: String,
    val reason: String,
    val status: String,
    val toSeller: Long?,
    val toBuyer: Long?,
)
